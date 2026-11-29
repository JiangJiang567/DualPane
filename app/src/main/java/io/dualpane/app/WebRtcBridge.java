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
import org.webrtc.RtpReceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;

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

    /** 浏览器把 offer SDP 丢过来，这里返回 answer SDP。 */
    static String answer(String sid, String offerSdp) throws InterruptedException {
        init();
        if (factory == null) return null;

        Session session = new Session(sid);
        sessions.add(session);

        PeerConnection.Observer observer = new PeerObserver(session);
        PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(new ArrayList<PeerConnection.IceServer>());
        config.sdpSemantics = PeerConnection.SdpSemantics.PLAN_B;
        config.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE;
        config.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;

        session.pc = factory.createPeerConnection(config, observer);
        if (session.pc == null) return null;

        // 视频源：给每路会话单独一个采集器，帧由 feed() 推
        SurfaceTextureHelper helper = SurfaceTextureHelper.create("rtc-capture", eglBase.getEglBaseContext());
        VideoSource source = factory.createVideoSource(false);
        session.capturer = new BitmapCapturer(sid);
        session.capturer.initialize(helper, appContext, source.getCapturerObserver());
        CoreSource current = EmulatorCoreHolder.core();
        int w = current != null ? current.widthOf(sid) : 256;
        int h = current != null ? current.heightOf(sid) : 192;
        session.capturer.startCapture(w, h, 30);

        VideoTrack track = factory.createVideoTrack("dp-" + sid, source);
        track.setEnabled(true);
        session.pc.addTrack(track, new ArrayList<>());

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

    /** 每编完一帧就喂给所有在线会话；没有会话时直接返回，不浪费转换开销。 */
    static void feed(CoreSource core) {
        if (core == null || sessions.isEmpty()) return;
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
        final String sid;
        PeerConnection pc;
        BitmapCapturer capturer;

        Session(String sid) { this.sid = sid; }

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

    /** 把 Bitmap 转成 I420 推给 WebRTC；软转，256×192 一帧不到 5 万像素，够用。 */
    private static final class BitmapCapturer implements VideoCapturer {
        private final String sid;
        private CapturerObserver observer;

        BitmapCapturer(String sid) { this.sid = sid; }

        void push(Bitmap bmp, long timestampNs) {
            if (observer == null || bmp == null) return;
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int[] argb = new int[w * h];
            bmp.getPixels(argb, 0, w, 0, 0, w, h);

            JavaI420Buffer buffer = JavaI420Buffer.allocate(w, h);
            ByteBuffer yBuf = buffer.getDataY();
            ByteBuffer uBuf = buffer.getDataU();
            ByteBuffer vBuf = buffer.getDataV();
            int yStride = buffer.getStrideY();
            int uStride = buffer.getStrideU();
            int vStride = buffer.getStrideV();

            for (int j = 0; j < h; j++) {
                for (int i = 0; i < w; i++) {
                    int c = argb[j * w + i];
                    int r = (c >> 16) & 0xFF;
                    int g = (c >> 8) & 0xFF;
                    int b = c & 0xFF;
                    int y = (int) (0.299 * r + 0.587 * g + 0.114 * b);
                    yBuf.put(j * yStride + i, (byte) Math.max(0, Math.min(255, y)));
                }
            }
            for (int j = 0; j < h / 2; j++) {
                for (int i = 0; i < w / 2; i++) {
                    int c = argb[(j * 2) * w + (i * 2)];
                    int r = (c >> 16) & 0xFF;
                    int g = (c >> 8) & 0xFF;
                    int b = c & 0xFF;
                    int u = (int) (-0.169 * r - 0.331 * g + 0.500 * b + 128);
                    int v = (int) (0.500 * r - 0.419 * g - 0.081 * b + 128);
                    uBuf.put(j * uStride + i, (byte) Math.max(0, Math.min(255, u)));
                    vBuf.put(j * vStride + i, (byte) Math.max(0, Math.min(255, v)));
                }
            }

            observer.onFrameCaptured(new VideoFrame(buffer, 0, timestampNs));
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
