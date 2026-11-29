package io.dualpane.app;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.webkit.WebView;

/**
 * 彩蛋小游戏→副屏的帧源（0.1.76）：把 WebView 画面定时截图，伪装成一块"上屏"喂给 MjpegServer。
 *
 * 注册方式：MiniGameActivity 启动时 EmulatorCoreHolder.set(this) + MjpegServer.attachEmulator(this)；
 * 退出时恢复原 core。这样副屏推流/WebRTC/RemoteProfile 全部走现有链路，零改动。
 */
final class MiniGameCore implements CoreSource {
    private static final String SID = "minigame.top";
    private final WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile Bitmap frame;
    private volatile int frameIdx;
    private volatile boolean closed;
    /** 当前是否已切到软件渲染层（只有软件层能 web.draw() 抓到像素） */
    private volatile boolean softwareMode;

    MiniGameCore(WebView web) {
        this.web = web;
        // 注意：不在这里直接 setLayerType(SOFTWARE)。
        // 软件层会让本机上的小游戏掉帧，所以只在「有副屏在看」时才切，见 captureLoop()。
        captureLoop();
    }

    private void captureLoop() {
        ui.postDelayed(() -> {
            if (closed) return;
            boolean want = false;
            try {
                MjpegServer srv = MjpegServer.current();
                want = srv != null && srv.clientCount() > 0;
            } catch (Throwable ignored) {
            }
            if (want != softwareMode) {
                softwareMode = want;
                web.setLayerType(want ? View.LAYER_TYPE_SOFTWARE : View.LAYER_TYPE_HARDWARE, null);
                if (!want) frame = null;
                captureLoop();   // 层切换生效后再抓，避免抓到空白帧
                return;
            }
            if (want) {
                try {
                    int w = web.getWidth(), h = web.getHeight();
                    if (w > 0 && h > 0) {
                        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
                        android.graphics.Canvas canvas = new android.graphics.Canvas(b);
                        web.draw(canvas);
                        frame = b;
                        frameIdx++;
                    }
                } catch (Throwable ignored) {
                }
            }
            captureLoop();
        }, 120); // 有副屏看时约 8fps，没副屏看时空转，不抓帧
    }

    void close() {
        closed = true;
        frame = null;
    }

    // isReady 只表示「这块帧源可用」。不能拿 frame==null 当未就绪：
    // screensJson() 一旦判定未就绪就返回 {"sid":"test"} 兜底测试图案，
    // 副屏会锁死在 test 上，形成「没人看→不算就绪→只给测试图→更没人看」的死循环。
    @Override public boolean isReady() { return !closed; }
    @Override public int stepFrame() { return frameIdx; }
    @Override public String[] sids() { return new String[]{SID}; }
    @Override public int widthOf(String sid) { return web.getWidth() > 0 ? web.getWidth() : 400; }
    @Override public int heightOf(String sid) { return web.getHeight() > 0 ? web.getHeight() : 240; }
    @Override public boolean touchable(String sid) { return false; }
    @Override public Bitmap frame(String sid) { return frame; }
    @Override public Bitmap top() { return frame; }
    @Override public Bitmap bottom() { return null; }
    @Override public void touch(String sid, float nx, float ny) { /* 小游戏不走触摸回传 */ }
    @Override public void releaseTouch() {}
    @Override public void setKeyMask(int mask) { /* 小游戏输入走 DP 桥，不走 3DS 位掩码 */ }
    @Override public int readAudio(short[] out, int maxFrames) { return 0; }
    @Override public int frameIndex() { return frameIdx; }
    @Override public String primarySid() { return SID; }
    @Override public void release() { close(); }
}
