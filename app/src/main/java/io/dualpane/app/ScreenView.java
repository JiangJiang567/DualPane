package io.dualpane.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 原生画面层：把 MjpegClient 递来的 JPEG 解成 Bitmap 画上去，顺带把触摸换算回归一化坐标。
 *
 * 【只留最新帧】解码速度跟不上网络时，进来的帧直接覆盖掉还没解的那一帧，
 * 而不是排队。这是延迟不累积的根本：宁可掉帧，不能越跑越滞后。
 *
 * 【为什么要自己反算坐标】触摸落在 View 上，但画面是 FIT_CENTER 居中的，
 * 上下或左右有黑边。直接拿 View 宽高归一化会让触摸整体偏移，
 * 必须按画面实际占的矩形换算 —— 网页版 rtc.html 里那套算法就是同一个道理。
 */
public class ScreenView extends View {

    /** 触摸回调：nx/ny 已是画面内的归一化坐标（0~1），action 用 MotionEvent 常量。 */
    public interface TouchSink {
        void onPadTouch(float nx, float ny, int action);
    }

    private static final int BG = Color.BLACK;

    private final AtomicReference<byte[]> pending = new AtomicReference<>();
    private final Object lock = new Object();
    private final RectF dst = new RectF();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);

    private volatile boolean running = true;
    private Thread worker;
    private Bitmap frame;      // 主线程绘制用
    private Bitmap spare;      // 解码复用缓冲
    private TouchSink touch;
    private long shown;        // 已显示帧数，调试用

    public ScreenView(Context c) {
        super(c);
        setBackgroundColor(BG);
    }

    public void setTouchSink(TouchSink s) {
        this.touch = s;
    }

    /** 任意线程调用；只保留最新的那帧待解。 */
    public void submit(byte[] jpeg) {
        if (jpeg == null || jpeg.length == 0) return;
        ensureWorker();
        pending.set(jpeg);
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    public long shownFrames() {
        return shown;
    }

    /** 尺寸突变（切屏/换机种）时清掉旧画面，避免拉伸出一帧糊图。 */
    public void clear() {
        pending.set(null);
        post(() -> {
            synchronized (ScreenView.this) {
                if (frame != null) {
                    if (spare == null) spare = frame;
                    frame = null;
                }
            }
            invalidate();
        });
    }

    public void release() {
        running = false;
        synchronized (lock) {
            lock.notifyAll();
        }
        Thread t = worker;
        if (t != null) t.interrupt();
        worker = null;
        synchronized (this) {
            if (frame != null) {
                frame.recycle();
                frame = null;
            }
            if (spare != null) {
                spare.recycle();
                spare = null;
            }
        }
    }

    private synchronized void ensureWorker() {
        if (worker != null || !running) return;
        worker = new Thread(this::decodeLoop, "dp-decode");
        worker.setDaemon(true);
        worker.start();
    }

    private void decodeLoop() {
        while (running) {
            byte[] b = pending.getAndSet(null);
            if (b == null) {
                synchronized (lock) {
                    if (!running) break;
                    try {
                        lock.wait(500);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                continue;
            }
            Bitmap reuse;
            synchronized (this) {
                reuse = spare;
                spare = null;
            }
            Bitmap nb = decode(b, reuse);
            if (nb == null) {
                synchronized (this) {
                    if (spare == null) spare = reuse;
                }
                continue;
            }
            post(() -> {
                synchronized (ScreenView.this) {
                    Bitmap old = frame;
                    frame = nb;
                    spare = old;
                }
                shown++;
                invalidate();
            });
        }
    }

    /**
     * RGB_565 就够：3DS 下屏本来就是 16 位色，省一半内存和一次色彩转换。
     * inBitmap 复用失败时退普通解码（尺寸或 config 变了就会失败）。
     */
    private Bitmap decode(byte[] jpeg, Bitmap reuse) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        if (reuse != null && !reuse.isRecycled() && reuse.isMutable()) {
            o.inBitmap = reuse;
            try {
                Bitmap b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
                if (b != null) return b;
            } catch (Throwable ignored) {
                // inBitmap 不兼容会抛 IllegalArgumentException，落到下面重解
            }
        }
        o.inBitmap = null;
        try {
            return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
        } catch (Throwable e) {
            return null;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        Bitmap b;
        synchronized (this) {
            b = frame;
        }
        if (b == null || b.isRecycled()) return;
        fitCenter(b.getWidth(), b.getHeight(), getWidth(), getHeight());
        canvas.drawBitmap(b, null, dst, paint);
    }

    private void fitCenter(int iw, int ih, int vw, int vh) {
        if (iw <= 0 || ih <= 0 || vw <= 0 || vh <= 0) {
            dst.setEmpty();
            return;
        }
        float s = Math.min(vw / (float) iw, vh / (float) ih);
        float w = iw * s, h = ih * s;
        float l = (vw - w) / 2f, t = (vh - h) / 2f;
        dst.set(l, t, l + w, t + h);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (touch == null) return false;
        if (dst.isEmpty()) return false;
        float x = e.getX(), y = e.getY();
        if (!dst.contains(x, y)) return false;   // 落在黑边上就交给按键层
        float nx = (x - dst.left) / dst.width();
        float ny = (y - dst.top) / dst.height();
        nx = Math.max(0f, Math.min(1f, nx));
        ny = Math.max(0f, Math.min(1f, ny));
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touch.onPadTouch(nx, ny, MotionEvent.ACTION_DOWN);
                return true;
            case MotionEvent.ACTION_MOVE:
                touch.onPadTouch(nx, ny, MotionEvent.ACTION_MOVE);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                touch.onPadTouch(nx, ny, MotionEvent.ACTION_UP);
                return true;
            default:
                return true;
        }
    }
}
