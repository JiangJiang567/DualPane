package io.dualpane.app;

import java.util.ArrayList;
import java.util.List;

/**
 * 0.1.115：内存修改的跨面板状态。
 *
 * 有两样东西必须活过对话框本身：
 *  - 冻结列表（关掉面板还要继续压住 HP，否则回到游戏就失效）；
 *  - 扫描会话（候选表在内核里，面板只是视图，重开面板要还能接着再扫）。
 *
 * 冻结的回写由内核每帧做（NDS 在 RunFrame 后、3DS 在 RunLoop 后），Java 侧只负责
 * 维护「哪些地址、什么宽度、目标值」，变更后一次性下发。
 */
final class MemTools {

    /** 冻结条目上限：每帧回写一次，条数太多会在慢机上吃掉帧时间。 */
    private static final int MAX_FROZEN = 64;

    static final class Frozen {
        final int addr;
        final int width;
        int value;

        Frozen(int addr, int width, int value) {
            this.addr = addr;
            this.width = width;
            this.value = value;
        }
    }

    private static final List<Frozen> FROZEN = new ArrayList<>();

    // ---- 扫描会话（0.1.321）----
    //
    // 候选表本身在内核里（首扫建立、再扫收窄），面板只是视图。但「做过首扫没有」
    // 「首扫用的是几字节宽度」过去只存在 showMemory 里的局部变量，一关面板就丢：
    // 重开点「再扫」会被拦下「请先做一次首扫」，或者拿默认宽度去比造成结果错乱。
    // 会话必须活到内核实例换掉为止，所以状态挪到这里。
    //
    // 作废时机：载入新 ROM（MainActivity.attach 调 clearSession）、面板打开时发现
    // 内核实例变了（bind）、用户点重置、切宽度。

    /** 会话所属内核实例的 identityHashCode；0 = 还没有会话。 */
    private static int SESSION_OWNER = 0;
    private static boolean SESSION_STARTED = false;
    /** 首扫时的读取宽度（1/2/4 字节）；0 = 未定。 */
    private static int SESSION_WIDTH = 0;

    private MemTools() {
    }

    /** 面板打开时调一次：内核换了实例（重载 ROM / 退出再进）就作废旧会话。 */
    static synchronized void bind(CoreSource core) {
        int id = core == null ? 0 : System.identityHashCode(core);
        if (id != SESSION_OWNER) {
            SESSION_OWNER = id;
            SESSION_STARTED = false;
            SESSION_WIDTH = 0;
        }
    }

    static synchronized boolean sessionStarted() {
        return SESSION_STARTED;
    }

    /** 首扫时用的宽度；没有会话时返回 fallback（3DS 默认 4，其余 2）。 */
    static synchronized int sessionWidth(int fallback) {
        return SESSION_WIDTH == 1 || SESSION_WIDTH == 2 || SESSION_WIDTH == 4
                ? SESSION_WIDTH : fallback;
    }

    /** 首扫成功（含未知初值）才调；失败的首扫不建会话。 */
    static synchronized void startSession(int width) {
        SESSION_STARTED = true;
        SESSION_WIDTH = width;
    }

    /** 会话作废，但保留宽度选择（宽度是工具设置，不是会话内容）。 */
    static synchronized void clearSession() {
        SESSION_STARTED = false;
    }

    static synchronized List<Frozen> frozenList() {
        return new ArrayList<>(FROZEN);
    }

    static synchronized boolean isFrozen(int addr) {
        for (Frozen f : FROZEN) {
            if (f.addr == addr) return true;
        }
        return false;
    }

    static synchronized int frozenCount() {
        return FROZEN.size();
    }

    /** 冻结（已存在则只更新目标值）。返回 false 表示已达上限。 */
    static synchronized boolean freeze(int addr, int width, int value) {
        for (Frozen f : FROZEN) {
            if (f.addr == addr && f.width == width) {
                f.value = value;
                return true;
            }
        }
        if (FROZEN.size() >= MAX_FROZEN) return false;
        FROZEN.add(new Frozen(addr, width, value));
        return true;
    }

    static synchronized void unfreeze(int addr) {
        FROZEN.removeIf(f -> f.addr == addr);
    }

    static synchronized void clearFrozen() {
        FROZEN.clear();
    }

    /** 把冻结列表下发到内核；空列表等于全部解冻。 */
    static synchronized void sync(CoreSource core) {
        if (core == null) return;
        // 老内核 so（回退版）没有 setFrozen 符号，不进这个闸门就是 UI 线程 UnsatisfiedLinkError
        if (!core.toolsSupported()) return;
        final int n = FROZEN.size();
        int[] addrs = new int[n];
        int[] values = new int[n];
        int[] widths = new int[n];
        for (int i = 0; i < n; i++) {
            Frozen f = FROZEN.get(i);
            addrs[i] = f.addr;
            values[i] = f.value;
            widths[i] = f.width;
        }
        core.setFrozen(addrs, values, widths);
    }
}
