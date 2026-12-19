package io.dualpane.app;

import android.content.Context;
import android.graphics.Bitmap;

import org.webrtc.CapturerObserver;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.EglBase;
import org.webrtc.HardwareVideoEncoderFactory;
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
import org.webrtc.SoftwareVideoEncoderFactory;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoCodecInfo;
import org.webrtc.VideoEncoder;
import org.webrtc.VideoEncoderFactory;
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
                // 【0.1.270】只报 H264、优先 MediaCodec 硬编。
                // 以前用 DefaultVideoEncoderFactory：浏览器 offer 里 VP8 排在前面，libwebrtc
                // 就选了软件 VP8 —— 768×576 一帧 30ms 起，一路副屏把 NDS 3x 从 60fps
                // 拖到 12fps（实测 帧间隔 47~80ms、内核 13→37ms）。硬编把这笔开销交给 DSP。
                .setVideoEncoderFactory(new H264HardEncoderFactory(eglBase.getEglBaseContext()))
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
                retire(s);
            }
        }
        while (sessions.size() >= MAX_SESSIONS) {
            Session old = sessions.remove(0);
            retire(old);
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
        session.source = source;
        session.capturer = new BitmapCapturer(sid);
        session.capturer.initialize(helper, appContext, source.getCapturerObserver());
        CoreSource current = EmulatorCoreHolder.core();
        int w = current != null ? current.widthOf(sid) : 256;
        int h = current != null ? current.heightOf(sid) : 192;
        session.capturer.startCapture(w, h, captureFps());

        VideoTrack track = factory.createVideoTrack("dp-" + sid, source);
        track.setEnabled(true);
        session.track = track;
        RtpSender sender = session.pc.addTrack(track, new ArrayList<>());
        applyBitrate(sender, w, h);
        ensurePump();   // 会话一建就起推帧线程（空闲时会自己退出）

        // 先挂轨道再应答，避免 answer 触发 renegotiation
        CountDownLatch setRemote = new CountDownLatch(1);
        boolean[] remoteOk = {false};
        session.pc.setRemoteDescription(new SimpleSdpObserver(setRemote, remoteOk),
                new SessionDescription(SessionDescription.Type.OFFER, offerSdp));
        if (!setRemote.await(5, TimeUnit.SECONDS) || !remoteOk[0]) {
            sessions.remove(session);
            retire(session);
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
            sessions.remove(session);
            retire(session);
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
        synchronized (WebRtcBridge.class) {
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
                    int fi = core.frameIndex();
                    for (Session s : sessions) {
                        try {
                            if (s.closed) continue;
                            // 【0.1.270】内核这一拍没出新帧就不重复压：以前按 60Hz 硬推，
                            // 内核只有 45fps 时等于每 3 帧白编 1 帧，编码线程白白抢 CPU。
                            // 静默太久（>1s）才补一帧，免得副屏在静态菜单上被当成断流。
                            if (fi >= 0 && fi == s.lastPushedFrame
                                    && t0 - s.lastPushNs < 1_000_000_000L) continue;
                            Bitmap src = core.frame(s.sid);
                            if (src == null) src = core.top();
                            if (src != null && s.capturer != null) {
                                FlashMark.apply(src);
                                s.capturer.push(src, System.nanoTime());
                                s.lastPushedFrame = fi;
                                s.lastPushNs = t0;
                                pushes++;
                            }
                        } catch (Throwable ignored) {}
                    }
                    pushMs = (System.nanoTime() - t0) / 1_000_000;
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
            // 【0.1.270】退出时的竞态：上一路刚断、新一路刚连上，ensurePump 看到
            // 老线程还活着就返回，老线程随后退出并置空 —— 结果一个推帧线程都没有，
            // 副屏永远停在「协商中…」（真机复现：RTC=1 但 推帧 计数不再增长）。
            synchronized (WebRtcBridge.class) { pump = null; }
            if (!sessions.isEmpty()) ensurePump();
        }, "rtc-pump");
        t.setDaemon(true);
        pump = t;
        t.start();
        }
    }

    /** 最近一批推帧耗时（ms）与次数，perf 里显示用。 */
    static volatile long pushMs;
    static volatile int pushes;

    static String summary() {
        return "RTC=" + sessions.size() + " 推帧=" + pushMs + "ms/" + pushes;
    }

    /**
     * 【0.1.282 / #171】在线 RTC 会话数。
     * 副屏页要靠它判断「自己这条连接在不在」——只看 clients（MJPEG）会把健康的 RTC 会话当成掉线。
     */
    static int count() {
        return sessions.size();
    }

    /** 每编完一帧就喂给所有在线会话；没有会话时直接返回，不浪费转换开销。 */
    static void feed(CoreSource core) {
        if (core == null || sessions.isEmpty()) return;
        if (pump != null && pump.isAlive()) return; // 0.1.136：推帧已交给 rtc-pump
        long ts = System.nanoTime();
        for (Session s : sessions) {
            if (s.closed) continue;
            Bitmap src = core.frame(s.sid);
            if (src == null) src = core.top();
            if (src != null && s.capturer != null) s.capturer.push(src, ts);
        }
    }

    static void closeAll() {
        for (Session s : sessions) retire(s);
        sessions.clear();
    }

    /**
     * 【0.1.270】一路副屏断线：先把会话从表里摘掉，再关编码器。
     *
     * 以前的坑：浏览器关掉/刷新后 ICE 早就是 FAILED，但 observer 是个空实现，
     * sessions 里那一路永远留着 —— perf 行 `RTC=1` 一直卡着，rtc-pump 还在往里塞帧，
     * 主线程被编码线程抢 CPU，帧率从 60 一路掉到 12，只有重载 ROM 才复位。
     */
    private static void killSession(Session s, String why) {
        if (s == null) return;
        if (sessions.remove(s)) {
            try { MjpegServer.diag("副屏: RTC 断开（" + why + "）剩余=" + sessions.size()); } catch (Throwable ignored) {}
        }
        retire(s);
    }

    /**
     * 【0.1.270-fix】退休一路会话：先让推帧线程立刻停止投喂，再延迟 250ms 在单线程上拆。
     *
     * 真机踩到的崩溃：浏览器刷新页（同 cid 重建）时，旧会话在 ICE 回调线程里直接
     * stopCapture + pc.close，而 rtc-pump 正好在 MediaCodec 里编帧 ——
     * MediaCodec 在自己的 output 线程上被释放，进程 SIGSEGV（exit-info status=11）。
     * 现在统一走这条通道：closed 置位 → 等一拍 → 顺序 track/source/capturer/pc 释放。
     */
    private static void retire(Session s) {
        if (s == null || s.closed) return;
        s.closed = true;                    // 推帧线程看到就跳过
        Thread t = new Thread(() -> {
            try { Thread.sleep(250); } catch (InterruptedException ignored) {}
            s.close();
        }, "rtc-retire");
        t.setDaemon(true);
        t.start();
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
                retire(s);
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
                    // 【0.1.307】PS1 两根杆：which=r 走右杆，其余按左杆（3DS 只有左杆）
                    String which = obj.optString("which", "l");
                    stickCore.setStick("r".equals(which) ? 1 : 0, tuned[0], tuned[1]);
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
        /** 0.1.270：最近一次 ICE 状态是不是「活」的，给 DISCONNECTED 的 3s 宽限期用 */
        volatile boolean reconnected;
        /** 0.1.270：最近推出去的内核帧号与时间，用来跳掉重复帧 */
        volatile int lastPushedFrame = -1;
        volatile long lastPushNs;
        /** 0.1.270-fix：已退休的会话，推帧线程看到就跳过，close 只跑一次 */
        volatile boolean closed;
        VideoTrack track;
        VideoSource source;

        Session(String key, String sid) { this.key = key; this.sid = sid; }

        /**
         * 释放顺序有讲究：先停采集（不再有帧进来），再摘轨道、关视频源（在这里
         * 释放 MediaCodec），最后才关 PeerConnection。历史上这把顺序搞反过一次，
         * 编码器在自己 output 线程上被释放，进程直接 SIGSEGV。
         */
        synchronized void close() {
            try { if (capturer != null) { capturer.stopCapture(); capturer.dispose(); } } catch (Throwable ignored) {}
            try { if (track != null) { track.setEnabled(false); track.dispose(); } } catch (Throwable ignored) {}
            try { if (source != null) source.dispose(); } catch (Throwable ignored) {}
            try { if (pc != null) { pc.close(); pc.dispose(); } } catch (Throwable ignored) {}
            track = null;
            source = null;
            capturer = null;
        }
    }

    private static final class PeerObserver implements PeerConnection.Observer {
        private final Session session;
        PeerObserver(Session session) { this.session = session; }

        @Override public void onSignalingChange(PeerConnection.SignalingState newState) {}
        @Override public void onIceConnectionChange(PeerConnection.IceConnectionState newState) {
            // 【0.1.270】断线回收：FAILED/CLOSED 立刻摘；DISCONNECTED 先记一笔，
            // 3 秒后还没回到 CONNECTED 再摘（局域网偶发一次抖动不该直接掐流）。
            if (newState == PeerConnection.IceConnectionState.FAILED
                    || newState == PeerConnection.IceConnectionState.CLOSED) {
                WebRtcBridge.killSession(session, "ice=" + newState);
            } else if (newState == PeerConnection.IceConnectionState.DISCONNECTED) {
                final Session s = session;
                new Thread(() -> {
                    try { Thread.sleep(3000); } catch (InterruptedException ignored) { return; }
                    if (sessions.contains(s) && !s.reconnected) {
                        WebRtcBridge.killSession(s, "ice=DISCONNECTED 超 3s");
                    }
                }, "rtc-dead-check").start();
            } else if (newState == PeerConnection.IceConnectionState.CONNECTED
                    || newState == PeerConnection.IceConnectionState.COMPLETED) {
                session.reconnected = true;
            }
        }
        @Override public void onConnectionChange(PeerConnection.PeerConnectionState newState) {
            if (newState == PeerConnection.PeerConnectionState.FAILED
                    || newState == PeerConnection.PeerConnectionState.CLOSED) {
                WebRtcBridge.killSession(session, "pc=" + newState);
            }
        }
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

    /**
     * 【0.1.270】副屏编码器工厂：SDP 里只报 H264，编码交给 MediaCodec（DSP 硬编）。
     *
     * 为什么只报 H264：libwebrtc 是「浏览器 offer 支持的 + 我们能编的交集」里选，
     * 浏览器 offer 里 VP8 通常排第一，于是历史版本一直在跑软件 VP8。
     * 把能力表收窄成 H264 一项，SDP 谈出来必然是 H264 → HardwareVideoEncoderFactory
     * 调 MediaCodec AVC 编码器，CPU 只负责 I420 一次转换（libyuv，1~3ms）。
     *
     * 硬编不可用（个别机型没有 AVC 编码器）时退回软件工厂，绝不把整条流谈死。
     */
    private static final class H264HardEncoderFactory implements VideoEncoderFactory {
        private final VideoEncoderFactory hw;
        private final VideoEncoderFactory sw = new SoftwareVideoEncoderFactory();
        private final VideoCodecInfo h264;

        H264HardEncoderFactory(EglBase.Context ctx) {
            VideoEncoderFactory hardware;
            VideoCodecInfo found = null;
            try {
                hardware = new HardwareVideoEncoderFactory(ctx, false, true);
                for (VideoCodecInfo c : hardware.getSupportedCodecs()) {
                    if (c != null && "H264".equalsIgnoreCase(c.name)) { found = c; break; }
                }
            } catch (Throwable t) {
                hardware = null;
            }
            this.hw = hardware;
            this.h264 = found;
            try {
                MjpegServer.diag(hw != null && h264 != null
                        ? "副屏: 编码器 = H264 硬编（MediaCodec），SDP 只报 H264"
                        : "副屏: 没有 H264 硬编，退回软件编码");
            } catch (Throwable ignored) {}
        }

        @Override public VideoEncoder createEncoder(VideoCodecInfo info) {
            if (hw != null && h264 != null && info != null && "H264".equalsIgnoreCase(info.name)) {
                try {
                    VideoEncoder e = hw.createEncoder(info);
                    if (e != null) return e;
                } catch (Throwable ignored) {}
            }
            try { return sw.createEncoder(info); } catch (Throwable ignored) { return null; }
        }

        @Override public VideoCodecInfo[] getSupportedCodecs() {
            if (hw != null && h264 != null) return new VideoCodecInfo[]{h264};
            VideoCodecInfo[] all = sw.getSupportedCodecs();
            return all == null ? new VideoCodecInfo[0] : all;
        }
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

            // 【0.1.283 / #172】交出去之后必须自己 release 一次，否则每帧一块 I420 直连缓冲永久泄漏。
            // 依据（google-webrtc 1.0.32006 字节码）：VideoFrame 只是薄包装，构造不动引用计数，
            // retain()/release() 直接转发给 buffer；allocate 给的初始计数 1 归调用方。
            // 下游要留帧会自己 frame.retain()（它在完成时配对 release），所以这里 release 一次
            // 两种情形都平衡：下游留了 → 计数 1→2→1→0；下游没留 → 1→0 当场回收。
            // 真机实测泄漏速率 144KB×30fps≈4.3MB/s，与这条缺失完全吻合。
            try {
                observer.onFrameCaptured(new VideoFrame(buffer, 0, timestampNs));
            } finally {
                buffer.release();
            }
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
