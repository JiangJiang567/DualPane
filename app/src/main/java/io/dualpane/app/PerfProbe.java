package io.dualpane.app;

import android.util.Log;

/**
 * 【0.1.98】性能剖探针：把一帧拆成三段独立计时，定位到底是内核、回读拷贝、还是前端绘制在吃时间。
 *
 * 为什么要拆三段：之前只有「帧率」一个数字，帧率掉了根本分不清是 GPU 渲染慢、CPU 拷贝慢、
 * 还是 AGSL 滤镜慢。这三段各有各的解法，混在一起只能靠猜。
 *
 * 开销：每次 System.nanoTime() 约 20~40ns，一帧最多 6 次，占比可忽略（60fps 下 &lt;0.01%）。
 * 输出走 logcat（tag=DPPERF），不写文件、不占 IO。
 */
final class PerfProbe {
    /** 内核跑一帧（nativeRunFrame，含 GL 渲染与合成） */
    static final int CH_CORE = 0;
    /** 回读 + 拷进 Bitmap（nativeFrameCopy×2 + copyPixelsFromBuffer×2） */
    static final int CH_COPY = 1;
    /** 前端 ScreenView.onDraw（含 AGSL 滤镜） */
    static final int CH_DRAW = 2;
    /** 两次出帧之间的间隔（反映实际呈现 fps） */
    static final int CH_TICK = 3;

    private static final int CH_N = 4;
    private static final int CAP = 240;
    private static final long[][] buf = new long[CH_N][CAP];
    private static final int[] fill = new int[CH_N];
    private static final int[] pos = new int[CH_N];
    private static final long[] worst = new long[CH_N];

    private static long lastReportMs;
    private static long lastTickNs;
    private static String tag = "";

    private PerfProbe() {
    }

    /** 设置报告前缀（档位/倍率等），随每次报告输出 */
    static void setTag(String t) {
        tag = t == null ? "" : t;
    }

    static void add(int ch, long us) {
        if (us < 0 || ch < 0 || ch >= CH_N) return;
        synchronized (PerfProbe.class) {
            buf[ch][pos[ch]] = us;
            pos[ch] = (pos[ch] + 1) % CAP;
            if (fill[ch] < CAP) fill[ch]++;
            if (us > worst[ch]) worst[ch] = us;
        }
    }

    /** 每帧开头调一次，自动算帧间隔 */
    static void tick() {
        long now = System.nanoTime();
        if (lastTickNs != 0) {
            add(CH_TICK, (now - lastTickNs) / 1000L);
        }
        lastTickNs = now;
    }

    /** 每 2 秒最多打一条；调用点放在每帧刷新的地方即可，不必额外定时 */
    static void maybeReport() {
        long now = System.currentTimeMillis();
        final String line;
        synchronized (PerfProbe.class) {
            if (now - lastReportMs < 2000) return;
            if (fill[CH_CORE] < 20 && fill[CH_DRAW] < 20) return;
            lastReportMs = now;
            StringBuilder sb = new StringBuilder(160);
            if (!tag.isEmpty()) sb.append('[').append(tag).append("] ");
            appendStat(sb, "内核", CH_CORE);
            appendStat(sb, "回拷", CH_COPY);
            appendStat(sb, "绘制", CH_DRAW);
            appendStat(sb, "间隔", CH_TICK);
            long tickAvg = avg(CH_TICK);
            if (tickAvg > 0) {
                sb.append(" fps=").append(String.format(java.util.Locale.US, "%.1f", 1000000.0 / tickAvg));
            }
            line = sb.toString();
            // 报告完清掉最坏值，避免历史尖峰永远挂在上面
            for (int i = 0; i < CH_N; ++i) worst[i] = 0;
        }
        Log.i("DPPERF", line);
    }

    private static void appendStat(StringBuilder sb, String name, int ch) {
        if (fill[ch] == 0) return;
        long[] copy;
        int n;
        synchronized (PerfProbe.class) {
            n = fill[ch];
            copy = new long[n];
            for (int i = 0; i < n; ++i) copy[i] = buf[ch][i];
        }
        java.util.Arrays.sort(copy);
        long p50 = copy[n / 2];
        long p95 = copy[Math.min(n - 1, (int) (n * 0.95))];
        sb.append(name).append(' ')
                .append(fmt(p50)).append('/').append(fmt(p95)).append('/').append(fmt(copy[n - 1]))
                .append("ms  ");
    }

    private static long avg(int ch) {
        synchronized (PerfProbe.class) {
            if (fill[ch] == 0) return 0;
            long s = 0;
            for (int i = 0; i < fill[ch]; ++i) s += buf[ch][i];
            return s / fill[ch];
        }
    }

    private static String fmt(long us) {
        return String.format(java.util.Locale.US, "%.1f", us / 1000.0);
    }

    // ---- 0.1.113：画面角标用的轻量快照 ----
    // 角标每 0.5s 取一次数，不能每帧都去排序算中位数；这里缓存「最近一次快照」，
    // 内容与 logcat 的 DPPERF 报告同源（同一个环形缓冲），只是取数频率更高。
    private static volatile long snapAt;
    /** fps × 10（整数存，省得 volatile double 跨线程看到撕裂值） */
    private static volatile long snapFps10;
    private static volatile long snapCoreP50Us;
    private static volatile long snapCopyP50Us;

    static void refreshSnapshot() {
        long now = System.currentTimeMillis();
        if (now - snapAt < 500) return;
        synchronized (PerfProbe.class) {
            if (now - snapAt < 500) return;
            snapAt = now;
            final long tick = avg(CH_TICK);
            snapFps10 = tick > 0 ? 10_000_000L / tick : 0;
            snapCoreP50Us = p50(CH_CORE);
            snapCopyP50Us = p50(CH_COPY);
        }
    }

    /** 角标文字；还没采到样本时返回空串（调用方据此先不显示） */
    static String overlayText() {
        final long fps10 = snapFps10;
        if (fps10 <= 0) return "";
        return String.format(java.util.Locale.US, "%.1f fps · 内核 %.1fms · 回拷 %.1fms",
                             fps10 / 10.0, snapCoreP50Us / 1000.0, snapCopyP50Us / 1000.0);
    }

    /**
     * 0.1.144+lib26：画质守卫用的两个读数（先 refreshSnapshot() 再取）。
     * 直接用快照值，不额外排序；调用频率 1 秒一次，开销可以忽略。
     */
    static long coreP50Us() {
        return snapCoreP50Us;
    }

    /** fps × 10（整数，省得浮点跨线程看到撕裂值），0 = 还没样本 */
    static long fps10() {
        return snapFps10;
    }

    private static long p50(int ch) {
        final int n = fill[ch];
        if (n == 0) return 0;
        final long[] copy = new long[n];
        System.arraycopy(buf[ch], 0, copy, 0, n);
        java.util.Arrays.sort(copy);
        return copy[n / 2];
    }

    /** 重置统计（换档位/换游戏时调，避免旧样本混进新档位） */
    static void reset() {
        synchronized (PerfProbe.class) {
            for (int i = 0; i < CH_N; ++i) {
                fill[i] = 0;
                pos[i] = 0;
                worst[i] = 0;
            }
            lastReportMs = 0;
        }
    }

    /**
     * 【0.1.134+lib4】一行汇总，写进阶段日志用。
     *
     * 为什么不用 logcat：崩溃包里根本没有 logcat（只有 boot-trace / 内核阶段日志 / 内核日志），
     * 所以 DPPERF 那些「内核 / 回拷 / 绘制」的分段数据一直没被采集到。现在每 5 秒落一行到
     * boot-trace.txt，卡顿现场就能直接看出是内核慢、回拷慢、还是前端绘制慢。
     */
    static String dump() {
        synchronized (PerfProbe.class) {
            final long tick = avg(CH_TICK);
            final StringBuilder sb = new StringBuilder(140);
            sb.append("fps=")
                    .append(tick > 0 ? String.format(java.util.Locale.US, "%.1f", 1_000_000.0 / tick)
                            : "?");
            sb.append(" 内核=").append(fmt(p50(CH_CORE))).append("ms");
            sb.append(" 回拷=").append(fmt(p50(CH_COPY))).append("ms");
            if (fill[CH_DRAW] > 0) sb.append(" 绘制=").append(fmt(p50(CH_DRAW))).append("ms");
            sb.append(" 帧间隔=").append(fmt(tick)).append("ms");
            return sb.toString();
        }
    }
}