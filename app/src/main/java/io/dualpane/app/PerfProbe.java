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
}
