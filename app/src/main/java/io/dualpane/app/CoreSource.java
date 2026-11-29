package io.dualpane.app;

import android.graphics.Bitmap;

/**
 * 「屏幕源」抽象：一个内核（melonDS / Azahar）对外只暴露 N 块可编号的屏。
 * MjpegServer / WebRtcBridge / MainActivity 都只跟这个接口打交道，
 * 这样 3DS 接进来时不用再复制一遍推流、配对、输入仲裁的代码。
 *
 * 约定：
 *  - sid 全局唯一，形如 nds.top / nds.bottom / 3ds.top / 3ds.bottom；
 *  - 一次 stepFrame() 会把该内核所有屏都更新到最新，frame(sid) 只是取快照；
 *  - touch 用归一化坐标 0~1，只有 touchable(sid) 为 true 的屏接受输入。
 */
public interface CoreSource {

    boolean isReady();

    /** 推进一帧，返回帧序号；失败返回 -1。成功后所有 sid 的 frame() 都应是最新。 */
    int stepFrame();

    String[] sids();

    int widthOf(String sid);

    int heightOf(String sid);

    boolean touchable(String sid);

    Bitmap frame(String sid);

    /**
     * 给界面用的一份独立快照（可以放心持有，不会被内核下一帧改写）。
     * 默认退回 frame()；原地改像素的实现必须覆盖它，否则界面会一直停在第一帧。
     */
    default Bitmap snapshot(String sid) {
        return frame(sid);
    }

    /**
     * 0.1.91 「活图」：直接复用内核手里那张 Bitmap，**不新建**。
     *
     * 为什么要有它：snapshot() 每帧新建一张（NDS 256×192=196KB、3DS 2x 双屏约 3.5MB），
     * 60fps 下每秒几十上百 MB 的堆分配，GC 抖动会直接吃掉帧时间。
     *
     * 前提是能把「这张图变了」告诉硬件加速 Canvas（见 {@link #notifyPixelsChanged}），
     * 否则 Canvas 会一直用它缓存的旧纹理 —— 这就是历史上「复用 Bitmap 双屏全黑」的根因。
     * 拿不到通知渠道时退回 snapshot()，宁可多拷一张也不能卡画面。
     */
    default Bitmap snapshotLive(String sid) {
        Bitmap f = frame(sid);
        if (f == null || !notifyPixelsChanged(f)) return snapshot(sid);
        return f;
    }

    /**
     * 让硬件加速 Canvas 丢掉这张图的纹理缓存（内部是 Bitmap.generationId++）。
     * 该方法是 @UnsupportedAppUsage 的公开方法，不在 SDK 桩里，只能反射；
     * 被拦（灰名单变更/厂商阉割）时返回 false，调用方自动退回拷贝路径。
     */
    static boolean notifyPixelsChanged(Bitmap b) {
        if (b == null) return false;
        try {
            java.lang.reflect.Method m = NotifyHolder.M;
            if (m == null) return false;
            m.invoke(b);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 反射结果只解析一次；null 表示这台机器上拿不到（调用方会退回拷贝路径）。 */
    final class NotifyHolder {
        static final java.lang.reflect.Method M = find();

        private static java.lang.reflect.Method find() {
            try {
                java.lang.reflect.Method m = Bitmap.class.getDeclaredMethod("notifyPixelsChanged");
                m.setAccessible(true);
                return m;
            } catch (Throwable t) {
                return null;
            }
        }
    }

    Bitmap top();

    Bitmap bottom();

    /** 归一化坐标打点；sid 用于区分触的是哪块屏。 */
    void touch(String sid, float nx, float ny);

    void releaseTouch();

    /** 按键位掩码。位序是内核相关的（NDS 与 3DS 不同），
     *  第二步会换成与内核无关的「动作集合」，这里先保持现有行为。 */
    void setKeyMask(int mask);

    /** 摇杆：x/y 归一化到 -1..1（右/上为正）。NDS 没有摇杆，默认忽略。 */
    default void setCirclePad(float x, float y) {}

    /** 读音频（交错立体声），返回帧数；没有音频的内核返回 0。 */
    int readAudio(short[] out, int maxFrames);

    /** 该内核 PCM 的采样率（melonDS 48000 / 3DS DSP 32728）。 */
    default int audioSampleRate() {
        return 48000;
    }

    /** 已经跑过的帧数；界面用它判断「到底有没有在推进帧」。没实现返回 -1。 */
    default int frameIndex() {
        return -1;
    }

    void release();

    /** 主屏 id（没有内核时给个默认值，方便日志/兜底）。 */
    default String primarySid() {
        String[] s = sids();
        return s.length > 0 ? s[0] : "test";
    }

    /** 可触摸的那块屏（NDS/3DS 都是下屏）；没有则退回主屏。 */
    default String touchSid() {
        for (String s : sids()) {
            if (touchable(s)) return s;
        }
        return primarySid();
    }
}
