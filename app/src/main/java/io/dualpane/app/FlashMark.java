package io.dualpane.app;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;

/**
 * 延迟标尺的「闪光标记」（0.1.138）。
 *
 * 客户端点「测延迟」→ POST /api/flash 并记下自己的发送时刻 → 主机在下一帧的
 * 左上角画一块白方块 → 客户端逐帧采样这个位置，看到白色就说明「这一帧带标记」，
 * 用客户端的时钟算现在-发送时刻，就是一次端到端（含编码、网络、解码、上屏）的实测值。
 *
 * 为什么画在画面里而不是另发控制包：只有画进画面，测到的才是真正的「光子」延迟，
 * 而不是某一段的耗时。标记只闪 2 帧（约 33ms），肉眼几乎看不见。
 *
 * 直接画在出帧用的 Bitmap 上：内核每帧都会重写这张图，所以不会污染后续画面。
 */
final class FlashMark {

    private static volatile int pending;

    private FlashMark() {}

    /** 请求闪 2 帧：客户端采样若刚好卡在两次 rAF 之间，也不至于错过。 */
    static void request() {
        pending = 2;
    }

    static void apply(Bitmap bmp) {
        int p = pending;
        if (p <= 0 || bmp == null) return;
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int side = Math.max(8, Math.min(w, h) / 8);
            Canvas cv = new Canvas(bmp);
            Paint pt = new Paint();
            pt.setColor(0xFFFFFFFF);
            cv.drawRect(0, 0, side, side, pt);
        } catch (Throwable ignored) {
        }
        pending = p - 1;
    }
}
