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

    /**
     * 0.1.114：加速倍率（1=原速，2/3=一次 tick 推进多帧）。
     * 内核不支持就忽略；界面只负责调用与显示，不关心实现细节。
     */
    default void setSpeed(int speed) {
    }

    default int speed() {
        return 1;
    }

    /**
     * 0.1.111-fix5：当前内核 so 是否真的带工具符号（加速/金手指/内存/存档）。
     * 回退版 so 没有这些符号，界面据此收起入口，避免点了才 UnsatisfiedLinkError。
     */
    default boolean toolsSupported() {
        return false;
    }

    // ---- 0.1.114 工具：金手指 / 内存 / 即时存档（内核不支持时全部走默认空实现） ----

    /** 这个 ROM 的稳定标识（金手指/存档的文件名用）；未载入返回空串。 */
    default String romKey() {
        return "";
    }

    /** 读回本机保存的金手指列表（没有就是空表）。 */
    default java.util.List<CheatEntry> loadCheats() {
        return new java.util.ArrayList<>();
    }

    /** 落盘 + 立刻下发给内核（只下发启用项）。 */
    default void applyCheats(java.util.List<CheatEntry> list) {
    }

    /**
     * 【0.1.267】扫一遍用户投放目录（<库根>/cheats/…），把新条目并进本机库。
     * 返回本次新增多少条；内核不支持时返回 0。载入 ROM 与打开面板时都会顺手调一次。
     */
    default int importCheats() {
        return 0;
    }

    /** 内存读：width 1/2/4 字节；失败返回 0。 */
    default int readMem(int addr, int width) {
        return 0;
    }

    /** 【0.1.317】可扫描的 RAM 字节数（面板上显示范围用）；0 = 不支持。 */
    default int memSize() {
        return 0;
    }

    /** 内存写：width 1/2/4 字节。 */
    default boolean writeMem(int addr, int width, int value) {
        return false;
    }

    // ---- 0.1.115 内存扫描（CE 风格：首扫 → 再扫 / 变大变小未变已变过滤） ----

    /** 首扫（精确值）：全内存找等于 value 的对齐地址，返回命中数。 */
    default int scanFirstExact(int value, int width) {
        return 0;
    }

    /** 再扫（精确值）：只在现有候选里保留等于 value 的。 */
    default int scanNextExact(int value) {
        return 0;
    }

    /**
     * 首扫（未知初值）：只存一份快照，返回「待过滤的对齐地址总数」。
     * 之后用 scanFilter 按变大/变小/未变逐轮收敛。内存太大时返回 -2（放弃）。
     */
    default int scanFirstUnknown(int width) {
        return 0;
    }

    /** 过滤：op 0=已改变 1=变大 2=变小 3=未变，与「上一轮的值」比。返回剩余候选数。 */
    default int scanFilter(int op) {
        return 0;
    }

    default int scanCount() {
        return 0;
    }

    /** 批量取结果地址（列表要显示几百条，逐条过 JNI 太碎）。 */
    default int[] scanResults(int offset, int limit) {
        return new int[0];
    }

    default void scanReset() {
    }

    /**
     * 冻结列表：每帧回写，用来压住「游戏每帧重算」的派生值（HP/属性）。
     * addrs / values / widths 三个数组等长；传空数组等于全部解冻。
     */
    default void setFrozen(int[] addrs, int[] values, int[] widths) {
    }

    /** 即时存档到指定文件；失败返回 false。 */
    default boolean saveState(String path) {
        return false;
    }

    /**
     * 【0.1.250-e2】帧推进急停：true = 立刻冻结画面推进（不推进帧、不抢内核锁），
     * false = 恢复。退出游戏时先冻结再存档，存档就不会把一帧冻住 800ms，
     * 也不会出现「已经回到主页、游戏还在后台跑」。
     * 内核不支持就忽略（默认空实现）。
     */
    default void holdFrames(boolean on) {
    }

    /** 从指定文件读档；失败返回 false。 */
    default boolean loadState(String path) {
        return false;
    }

    /** 即时存档/读档的目录（不存在会创建）。 */
    default java.io.File statesDir() {
        return null;
    }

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

    /**
     * 0.1.138：多手柄端口。port 0 = P1，1 = P2 ……
     * 只有 libretro 内核（NES 起）真有两把端口，其余内核默认只把端口 0 当输入。
     */
    default void setKeyMaskFor(int port, int mask) {
        if (port == 0) setKeyMask(mask);
    }

    /** 摇杆：x/y 归一化到 -1..1（右/上为正）。NDS 没有摇杆，默认忽略。 */
    default void setCirclePad(float x, float y) {}

    /**
     * 【0.1.307】双摇杆内核的第二根轴：index 0 = 左（等同 setCirclePad），1 = 右。
     * 只有 PS1 这种真有两根模拟杆的内核会用到；其余内核默认把 1 当噪声忽略。
     */
    default void setStick(int index, float x, float y) {
        if (index == 0) setCirclePad(x, y);
    }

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
