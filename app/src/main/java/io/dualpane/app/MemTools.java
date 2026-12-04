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

    private MemTools() {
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
