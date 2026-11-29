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

    MiniGameCore(WebView web) {
        this.web = web;
        // WebView 默认硬件加速时 draw() 会得到空白；软件层保证能抓到帧（彩蛋帧率够用）
        web.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        captureLoop();
    }

    private void captureLoop() {
        ui.postDelayed(() -> {
            if (closed) return;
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
            captureLoop();
        }, 100); // 10 fps，副屏看彩蛋够用，避免抓帧拖慢游戏
    }

    void close() {
        closed = true;
        frame = null;
    }

    @Override public boolean isReady() { return !closed && frame != null; }
    @Override public int stepFrame() { return frameIdx; }
    @Override public String[] sids() { return new String[]{SID}; }
    @Override public int widthOf(String sid) { return frame == null ? 400 : frame.getWidth(); }
    @Override public int heightOf(String sid) { return frame == null ? 240 : frame.getHeight(); }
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
