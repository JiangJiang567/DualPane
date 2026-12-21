package io.dualpane.app;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;

import java.io.ByteArrayOutputStream;

/**
 * M0 测试图源：模拟「NDS/3DS 上屏」尺寸的帧，带时间戳与移动方块，便于肉眼判断延迟。
 * 后续 M1 会用 melonDS 的 GetFramebuffers 的两个缓冲替换掉它。
 */
public final class TestPattern {

    public static final int WIDTH = 400;
    public static final int HEIGHT = 240;

    // 【1.0.3】以前这里画的是 System.currentTimeMillis()，副屏上就是「1797823387079 ms」这种
    // 13 位墙钟数字，看着像 bug，也判断不了「画面到底有没有在刷」。改成从第一帧起的秒数。
    private final long t0 = android.os.SystemClock.elapsedRealtime();
    private final Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
    private final Canvas canvas = new Canvas(bitmap);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);

    public TestPattern() {
        textPaint.setColor(Color.WHITE);
        textPaint.setTextSize(22f);
        textPaint.setTypeface(Typeface.MONOSPACE);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2f);
        paint.setColor(Color.parseColor("#3A3A3A"));
    }

    public byte[] nextFrame(long frameIndex, int quality) {
        canvas.drawColor(Color.BLACK);

        // 网格
        for (int x = 0; x < WIDTH; x += 40) canvas.drawLine(x, 0, x, HEIGHT, paint);
        for (int y = 0; y < HEIGHT; y += 40) canvas.drawLine(0, y, WIDTH, y, paint);

        // 移动方块：位置由帧序号决定，副屏上看到的就是「已经过去多少帧」
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.parseColor("#4C8DFF"));
        int x = (int) ((frameIndex * 6) % (WIDTH - 48));
        canvas.drawRect(x, HEIGHT - 60, x + 48, HEIGHT - 12, paint);

        // 帧序号与运行时长：两个都动，才能一眼看出画面在刷新
        textPaint.setColor(Color.WHITE);
        canvas.drawText("TOP 400x240", 12, 34, textPaint);
        textPaint.setColor(Color.parseColor("#FFD24C"));
        canvas.drawText("frame " + frameIndex, 12, 66, textPaint);
        textPaint.setColor(Color.parseColor("#7CFF9B"));
        long el = android.os.SystemClock.elapsedRealtime() - t0;
        canvas.drawText(String.format(java.util.Locale.US, "t=%.1fs", el / 1000f), 12, 98, textPaint);

        out.reset();
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out);
        return out.toByteArray();
    }
}
