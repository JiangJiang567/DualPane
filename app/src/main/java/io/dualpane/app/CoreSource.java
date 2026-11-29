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
