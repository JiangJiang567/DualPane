package io.dualpane.app;

import android.content.Context;
import android.graphics.Bitmap;

import org.webrtc.CapturerObserver;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.JavaI420Buffer;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpParameters;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpSender;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;
import org.webrtc.YuvHelper;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * M1 的 WebRTC 出流：主机把「某块屏」当作一路视频源，副屏用 RTCPeerConnection 收。
 * 信令不走 trickle：浏览器给 offer，主机等 ICE 收完再回 answer，省掉额外通道。
 * 输入（触摸/按键）复用浏览器建好的 DataChannel，不占额外连接。
 */
final class WebRtcBridge {

    private static PeerConnectionFactory factory;
    private static EglBase eglBase;
    private static Context appContext;

    private static final List<Session> sessions = new CopyOnWriteArrayList<>();
    /** 0.1.138：最多同时挂几块副屏（每路一个编码器，多了主机会扛不住） */
    private static final int MAX_SESSIONS = 4;
    private static volatile SurfaceTextureHelper captureHelper;
    /** 0.1.136：独立推帧线程（60fps），不再受 MJPEG 30fps 产帧节拍限制 */
    private static volatile Thread pump;

    private WebRtcBridge() {}

    /** 延迟初始化：WebRTC 要建 EGL 上下文和 PeerConnectionFactory，
     *  放在启动路径上会拖慢首屏、个别机型还会直接崩。改成第一次有人要 RTC 时再建。 */
    static void init() {
        android.content.Context c = DualPaneApp.context();
        if (c != null) init(c);
    }

    static void init(Context context) {
        if (factory != null) return;
        appContext = context.getApplicationContext();
        PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appContext)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions());
        eglBase = EglBase.create();
        factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(eglBase.getEglBaseContext(), true, true))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(eglBase.getEglBaseContext()))
                .createPeerConnectionFactory();
    }

    static boolean ready() {
        return factory != null;
    }

    /** 浏览器把 offer SDP 丢过来，这里返回 answer SDP。
     *  cid 标识「同一个副屏页」：同一页换屏只顶掉自己，不同页各占一路。 */
    static String answer(String cid, String sid, String offerSdp) throws InterruptedException {
        init();
        if (factory == null) return null;
        final String key = (cid == null || cid.isEmpty()) ? sid : cid;

        // 0.1.138：多块副屏可同时在线。同一个副屏页重连（刷新/切屏）只顶掉自己那一路，
        // 别的副屏保持不动；超过 4 路才淘汰最老的，避免编码器无限堆。
        for (Session s : sessions) {
            if (s.key.equals(key)) {
                sessions.remove(s);
                s.close();
            }
        }
        while (sessions.size() >= MAX_SESSIONS) {
            Session old = sessions.remove(0);
            old.close();
        }

        Session session = new Session(key, sid);
        sessions.add(session);

        PeerConnection.Observer observer = new PeerObserver(session);
        PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(new ArrayList<PeerConnection.IceServer>());
        config.sdpSemantics = PeerConnection.SdpSemantics.PLAN_B;
        config.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE;
        config.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;

        session.pc = factory.createPeerConnection(config, observer);
        if (session.pc == null) return null;

        // 视频源：给每路会话单独一个采集器，帧由 feed() 推
        SurfaceTextureHelper helper = captureHelper;
        if (helper == null) {
            helper = SurfaceTextureHelper.create("rtc-capture", eglBase.getEglBaseContext());
            captureHelper = helper;   // 多路会话共用一条采集线程
        }
        VideoSource source = factory.createVideoSource(false);
        session.capturer = new BitmapCapturer(sid);
        session.capturer.initialize(helper, appContext, source.getCapturerObserver());
        CoreSource current = EmulatorCoreHolder.core();
        int w = current != null ? current.widthOf(sid) : 256;
        int h = current != null ? current.heightOf(sid) : 192;
        session.capturer.startCapture(w, h, captureFps());

        VideoTrack track = factory.createVideoTrack("dp-" + sid, source);
        track.setEnabled(true);
        RtpSender sender = session.pc.addTrack(track, new ArrayList<>());
        applyBitrate(sender, w, h);
        ensurePump();   // 会话一建就起推帧线程（空闲时会自己退出）

        // 先挂轨道再应答，避免 answer 触发 renegotiation
        CountDownLatch setRemote = new CountDownLatch(1);
        boolean[] remoteOk = {false};
        session.pc.setRemoteDescription(new SimpleSdpObserver(setRemote, remoteOk),
                new SessionDescription(SessionDescription.Type.OFFER, offerSdp));
        if (!setRemote.await(5, TimeUnit.SECONDS) || !remoteOk[0]) {
            session.close();
            return null;
        }

        CountDownLatch answerLatch = new CountDownLatch(1);
        boolean[] answerOk = {false};
        String[] answerSdp = {null};
        session.pc.createAnswer(new SdpObserver() {
            @Override public void onCreateSuccess(SessionDescription sdp) {
                answerSdp[0] = sdp.description;
                CountDownLatch localLatch = new CountDownLatch(1);
                boolean[] localOk = {false};
                session.pc.setLocalDescription(new SimpleSdpObserver(localLatch, localOk), sdp);
                new Thread(() -> {
                    try { localLatch.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    answerOk[0] = localOk[0];
                    answerLatch.countDown();
                }, "rtc-answer-wait").start();
            }
            @Override public void onSetSuccess() {}
            @Override public void onCreateFailure(String error) { answerLatch.countDown(); }
            @Override public void onSetFailure(String error) { answerLatch.countDown(); }
        }, new MediaConstraints());

        answerLatch.await(5, TimeUnit.SECONDS);
        if (!answerOk[0]) {
            session.close();
            return null;
        }

        // 等 ICE 收完，把带 candidate 的完整 SDP 交回浏览器
        for (int i = 0; i < 40; i++) {
            SessionDescription local = session.pc.getLocalDescription();
            if (local != null && local.description != null && local.description.contains("candidate")) {
                return local.description;
            }
            Thread.sleep(100);
        }
        SessionDescription local = session.pc.getLocalDescription();
        return local == null ? answerSdp[0] : local.description;
    }

    /** 采集帧率：默认 60（动作游戏看手感），dp_pref 里 rtcFps 可改。 */
    private static int captureFps() {
        int fps = 60;
        try {
            if (appContext != null) {
                fps = appContext.getSharedPreferences("dp_pref", Context.MODE_PRIVATE)
                        .getInt("rtcFps", 60);
            }
        } catch (Throwable ignored) {}
        return fps < 15 ? 15 : (fps > 60 ? 60 : fps);
    }

    /**
     * 码率上限：WebRTC 默认按带宽慢慢试探，试探期画面很糊。
     * 这里直接给一个够清晰的起点：约 0.3 bit/像素/帧，钳在 1~8 Mbps；
     * dp_pref 的 rtcMbps > 0 时按用户值来。
     */
    private static void applyBitrate(RtpSender sender, int w, int h) {
        if (sender == null) return;
        try {
            int mbps = 0;
            if (appContext != null) {
                mbps = appContext.getSharedPreferences("dp_pref", Context.MODE_PRIVATE)
                        .getInt("rtcMbps", 0);
            }
            int bps = mbps > 0 ? mbps * 1000 * 1000
                    // 0.1.134+lib14：0.3 系数对 400×240 只剩 864kbps，细线/文字直接被压掉；
                    // 提到 0.6（≈1.7Mbps）局域网完全吃得下，副屏锐度肉眼可辨。
                    : (int) (w * (long) h * captureFps() * 0.6);
            if (bps < 1_500_000) bps = 1_500_000;
            if (bps > 8_000_000) bps = 8_000_000;

            RtpParameters params = sender.getParameters();
            if (params == null) return;
            if (params.encodings == null || params.encodings.isEmpty()) {
                // encodings 是 final 列表，只能往里加，不能整体替换
                params.encodings.add(new RtpParameters.Encoding("dp0", true, 1.0));
            }
            RtpParameters.Encoding enc = params.encodings.get(0);
            enc.maxBitrateBps = bps;
            enc.minBitrateBps = Math.max(300_000, bps / 3);
            enc.maxFramerate = captureFps();
            // 0.1.134+lib14：原来 MAINTAIN_FRAMERATE 会在带宽紧时先降清晰度（越玩越糊）；
            // 改 BALANCED，帧率可让一点，画质别掉档。
            params.degradationPreference = RtpParameters.DegradationPreference.BALANCED;
            sender.setParameters(params);
        } catch (Throwable ignored) {}
    }

    /** 推帧线程：独立于 MJPEG 的 30fps 产帧节拍，按采集帧率从内核取最新一帧。 */
    private static void ensurePump() {
        Thread t = pump;
        if (t != null && t.isAlive()) return;
        t = new Thread(() -> {
            long next = System.nanoTime();
            while (!sessions.isEmpty()) {
                CoreSource core = EmulatorCoreHolder.core();
                int fps = captureFps();
                // 【0.1.218】3DS 默认 30：内核每帧只出 1/60 秒的模拟量，推 60 帧等于白转一半；
                // NDS/小游戏仍是 60，dp_pref 里 rtcFps3ds 可以改回 60。
                if (core instanceof Emulator3DS) {
                    int f3 = 30;
                    try {
                        if (appContext != null) f3 = appContext.getSharedPreferences("dp_pref", Context.MODE_PRIVATE)
                                .getInt("rtcFps3ds", 30);
                    } catch (Throwable ignored) {}
                    fps = Math.max(15, Math.min(60, f3));
                }
                long frameNs = 1_000_000_000L / Math.max(fps, 1);
                if (core != null && core.isReady()) {
                    long t0 = System.nanoTime();
                    for (Session s : sessions) {
                        try {
                            Bitmap src = core.frame(s.sid);
                            if (src == null) src = core.top();
                            if (src != null && s.capturer != null) {
                                FlashMark.apply(src);
                                s.capturer.push(src, System.nanoTime());
                            }
                        } catch (Throwable ignored) {}
                    }
                    pushMs = (System.nanoTime() - t0) / 1_000_000;
                    pushes++;
                }
                next += frameNs;
                long sleepNs = next - System.nanoTime();
                if (sleepNs < 0) { next = System.nanoTime(); sleepNs = 1_000_000L; }
                try {
                    Thread.sleep(Math.max(1, sleepNs / 1_000_000L));
                } catch (InterruptedException e) {
                    return;
                }
            }
            pump = null;
        }, "rtc-pump");
        t.setDaemon(true);
        pump = t;
        t.start();
    }

    /** 最近一批推帧耗时（ms）与次数，perf 里显示用。 */
    static volatile long pushMs;
    static volatile int pushes;

    static String summary() {
        return "RTC=" + sessions.size() + " 推帧=" + pushMs + "ms/" + pushes;
    }

    /** 每编完一帧就喂给所有在线会话；没有会话时直接返回，不浪费转换开销。 */
    static void feed(CoreSource core) {
        if (core == null || sessions.isEmpty()) return;
        if (pump != null && pump.isAlive()) return; // 0.1.136：推帧已交给 rtc-pump
        long ts = System.nanoTime();
        for (Session s : sessions) {
            Bitmap src = core.frame(s.sid);
            if (src == null) src = core.top();
            if (src != null && s.capturer != null) s.capturer.push(src, ts);
        }
    }

    static void closeAll() {
        for (Session s : sessions) s.close();
        sessions.clear();
    }

    /** 当前在线副屏路数（主机设备页用来显示「画面正在被谁看」）。 */
    static int sessionCount() {
        return sessions.size();
    }

    /** 踢掉某一路（按 cid）。设备页断开设备时调用。 */
    static void closeKey(String key) {
        if (key == null) return;
        for (Session s : sessions) {
            if (s.key.equals(key)) {
                sessions.remove(s);
                s.close();
            }
        }
    }

    static void onInputMessage(String json) {
        float x = -1f, y = -1f;
        String action = "move";
        int mask = -1;
        try {
            org.json.JSONObject obj = new org.json.JSONObject(json);
            String type = obj.optString("t", "touch");
            if ("stick".equals(type)) {
                CoreSource stickCore = EmulatorCoreHolder.core();
                if (stickCore != null && stickCore.isReady()) {
                    float[] tuned = StickTuning.apply((float) obj.optDouble("x", 0),
                            (float) obj.optDouble("y", 0));
                    stickCore.setCirclePad(tuned[0], tuned[1]);
                }
                return;
            }
            if ("pad".equals(type)) {
                // 虚拟手柄：slot 1~4，主机按席位存掩码（多端口核心到位后逐路下发）
                MjpegServer.setPadMask(obj.optInt("slot", 1), obj.optInt("m", 0));
                return;
            }
            if ("key".equals(type)) {
                mask = obj.optInt("m", -1);
                if (mask >= 0) MjpegServer.setRtcMask(mask);
                return;
            }
            x = (float) obj.optDouble("x", -1);
            y = (float) obj.optDouble("y", -1);
            action = obj.optString("a", "move");
        } catch (Exception e) {
            return;
        }
        CoreSource core = EmulatorCoreHolder.core();
        if (core == null || !core.isReady()) return;
        final String touchSid = core.touchSid();
        if ("up".equals(action)) {
            core.releaseTouch();
        } else if (x >= 0 && y >= 0) {
            core.touch(touchSid, x, y);
        }
    }

    static final class Session {
        final String key;
        final String sid;
        PeerConnection pc;
        BitmapCapturer capturer;

        Session(String key, String sid) { this.key = key; this.sid = sid; }

        void close() {
            try {
                if (capturer != null) { capturer.stopCapture(); capturer.dispose(); }
            } catch (Throwable ignored) {}
            try {
                if (pc != null) pc.close();
            } catch (Throwable ignored) {}
        }
    }

    private static final class PeerObserver implements PeerConnection.Observer {
        private final Session session;
        PeerObserver(Session session) { this.session = session; }

        @Override public void onSignalingChange(PeerConnection.SignalingState newState) {}
        @Override public void onIceConnectionChange(PeerConnection.IceConnectionState newState) {}
        @Override public void onIceConnectionReceivingChange(boolean receiving) {}
        @Override public void onIceGatheringChange(PeerConnection.IceGatheringState newState) {}
        @Override public void onIceCandidate(IceCandidate candidate) {}
        @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
        @Override public void onAddStream(MediaStream stream) {}
        @Override public void onRemoveStream(MediaStream stream) {}
        @Override public void onDataChannel(DataChannel dataChannel) {
            dataChannel.registerObserver(new DataChannel.Observer() {
                @Override public void onBufferedAmountChange(long previousAmount) {}
                @Override public void onStateChange() {}
                @Override public void onMessage(DataChannel.Buffer buffer) {
                    ByteBuffer data = buffer.data;
                    byte[] bytes = new byte[data.remaining()];
                    data.get(bytes);
                    WebRtcBridge.onInputMessage(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
                }
            });
        }
        @Override public void onRenegotiationNeeded() {}
        @Override public void onAddTrack(RtpReceiver receiver, MediaStream[] mediaStreams) {}
    }

    private static final class SimpleSdpObserver implements SdpObserver {
        private final CountDownLatch latch;
        private final boolean[] ok;
        SimpleSdpObserver(CountDownLatch latch, boolean[] ok) { this.latch = latch; this.ok = ok; }

        @Override public void onCreateSuccess(SessionDescription sdp) {}
        @Override public void onSetSuccess() { ok[0] = true; latch.countDown(); }
        @Override public void onCreateFailure(String error) { latch.countDown(); }
        @Override public void onSetFailure(String error) { latch.countDown(); }
    }

    /** 把 Bitmap 转成 I420 推给 WebRTC。
     *  【0.1.218】原来是每帧 new int[w*h] + JavaI420Buffer.allocate 再逐个像素写，
     *  3DS 2x 超采样时一帧就是 1.2MB 的临时大对象：双屏 60fps 下每秒两百多 MB 垃圾，
     *  GC 和页分配一路追着跑，最后把内核线程饿到 stepFrame 921ms。
     *  【0.1.237】转换交给 libyuv（YuvHelper.ABGRToI420，SIMD），只做一次 copyPixelsToBuffer，
     *  省掉每帧 w*h 的 Java 循环与色度平均；直连缓冲按尺寸复用。
     *  抽稀规则也改了：只有宽度 ≥1280 才减半，800×480 的 2x 抓帧原样推——
     *  以前 w≥512 无条件减半，把大屏副屏的清晰度又砍回 400×240。
     */
    private static final class BitmapCapturer implements VideoCapturer {
        private static final int HALF_ABOVE = 1280;  // 只有比这更宽才抽稀（3x/4x 抓帧才会到这里）
        private final String sid;
        private CapturerObserver observer;
        // 复用缓冲（width/height 变了才重开）
        private ByteBuffer rgba;     // 直连：Bitmap 内存字节序 R,G,B,A 正是 libyuv 的 ABGR
        private int bw, bh;

        BitmapCapturer(String sid) { this.sid = sid; }

        void push(Bitmap bmp, long timestampNs) {
            if (observer == null || bmp == null) return;
            Bitmap src = bmp;
            if (src.getConfig() != Bitmap.Config.ARGB_8888) {
                src = src.copy(Bitmap.Config.ARGB_8888, false);
                if (src == null) return;
            }
            int w = src.getWidth();
            int h = src.getHeight();
            if (w <= 0 || h <= 0) return;
            if (w > HALF_ABOVE) {
                w = (w / 2) & ~1;               // 色度 2×2 取样，宽高都保持偶数
                h = (h / 2) & ~1;
                if (w < 2 || h < 2) return;
                src = Bitmap.createScaledBitmap(src, w, h, false);
            }

            int stride = w * 4;
            if (rgba == null || bw != w || bh != h) {
                rgba = ByteBuffer.allocateDirect(stride * h);
                bw = w;
                bh = h;
            }
            rgba.clear();
            src.copyPixelsToBuffer(rgba);
            rgba.rewind();

            JavaI420Buffer buffer = JavaI420Buffer.allocate(w, h);
            ByteBuffer yBuf = buffer.getDataY();
            ByteBuffer uBuf = buffer.getDataU();
            ByteBuffer vBuf = buffer.getDataV();
            try {
                YuvHelper.ABGRToI420(rgba, stride,
                        yBuf, buffer.getStrideY(),
                        uBuf, buffer.getStrideU(),
                        vBuf, buffer.getStrideV(),
                        w, h);
            } catch (Throwable t) {
                // libyuv 不可用（库没打进包 / ABI 不匹配）时退回纯 Java 路径，别整条流一起哑
                fallbackToI420(rgba, stride, w, h, yBuf, uBuf, vBuf,
                        buffer.getStrideY(), buffer.getStrideU(), buffer.getStrideV());
            }

            observer.onFrameCaptured(new VideoFrame(buffer, 0, timestampNs));
        }

        /** 兜底：逐像素写 I420（只在 libyuv 调用失败时走，正常路径不会到这里）。 */
        private static void fallbackToI420(ByteBuffer src, int stride, int w, int h,
                                           ByteBuffer yBuf, ByteBuffer uBuf, ByteBuffer vBuf,
                                           int yStride, int uStride, int vStride) {
            for (int j = 0; j < h; j++) {
                int row = j * stride;
                for (int i = 0; i < w; i++) {
                    int p = row + i * 4;
                    int r = src.get(p) & 0xFF, g = src.get(p + 1) & 0xFF, b = src.get(p + 2) & 0xFF;
                    yBuf.put(j * yStride + i, (byte) ((299 * r + 587 * g + 114 * b) / 1000));
                }
            }
            for (int j = 0; j < h / 2; j++) {
                for (int i = 0; i < w / 2; i++) {
                    int p0 = (j * 2) * stride + (i * 2) * 4;
                    int p1 = p0 + 4;
                    int p2 = p0 + stride;
                    int p3 = p2 + 4;
                    int r = ((src.get(p0) & 0xFF) + (src.get(p1) & 0xFF)
                            + (src.get(p2) & 0xFF) + (src.get(p3) & 0xFF) + 2) >> 2;
                    int g = ((src.get(p0 + 1) & 0xFF) + (src.get(p1 + 1) & 0xFF)
                            + (src.get(p2 + 1) & 0xFF) + (src.get(p3 + 1) & 0xFF) + 2) >> 2;
                    int b = ((src.get(p0 + 2) & 0xFF) + (src.get(p1 + 2) & 0xFF)
                            + (src.get(p2 + 2) & 0xFF) + (src.get(p3 + 2) & 0xFF) + 2) >> 2;
                    uBuf.put(j * uStride + i, (byte) ((-169 * r - 331 * g + 500 * b + 128000) / 1000));
                    vBuf.put(j * vStride + i, (byte) ((500 * r - 419 * g - 81 * b + 128000) / 1000));
                }
            }
        }

        @Override public void initialize(SurfaceTextureHelper helper, Context context, CapturerObserver capturerObserver) {
            this.observer = capturerObserver;
            capturerObserver.onCapturerStarted(true);
        }
        @Override public void startCapture(int width, int height, int framerate) {}
        @Override public void stopCapture() { if (observer != null) observer.onCapturerStopped(); }
        @Override public void changeCaptureFormat(int width, int height, int framerate) {}
        @Override public void dispose() { observer = null; }
        @Override public boolean isScreencast() { return false; }
    }
}

/** 让 WebRtcBridge 拿到当前唯一的内核实例，避免把 core 到处传。 */
final class EmulatorCoreHolder {
    private static CoreSource core;
    private EmulatorCoreHolder() {}
    static void set(CoreSource c) { core = c; }
    static CoreSource core() { return core; }
}
