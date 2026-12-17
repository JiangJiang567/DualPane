package io.dualpane.app;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 崩溃自留证据。
 *
 * 目的：手机上闪退时没法接 USB 抓 logcat，就把栈写到外部私有目录里，
 * 文件路径固定、文件名带时间戳，用户直接用文件管理器就能取出来发回来。
 *
 * 注意：这里只能抓到「进程起来之后」的异常。如果是 .so 在类初始化阶段就挂
 * （Application.onCreate 之前），那还是得靠 adb logcat。
 *
 * 【0.1.285】把「真崩溃」和「现场记录」拆成两类文件：
 *   - crash-*.txt 只给真异常（UncaughtExceptionHandler、启动阶段失败）
 *   - note-*.txt  给 note() / watch() 这种主动留现场的日志
 * 起因：0.1.284 之前两者共用 crash- 前缀，真机 files/ 里堆了 300 多个「crash-」，
 * 抽开一看全是「音频拉伸 → 关（fps 60.0）」这种例行调整，真崩溃（3ds-fatal）
 * 被埋在里面反而看不见。顺带加保留策略：crash 留 20 份、note 留 40 份，
 * 超出的按文件名（就是时间）从旧删，避免长期使用无限堆积。
 */
public final class CrashLog {

    private static final String TAG = "DualPane";

    /** 真异常。 */
    private static final String KIND_CRASH = "crash";
    /** 主动现场记录。 */
    private static final String KIND_NOTE = "note";

    private static final int KEEP_CRASH = 20;
    private static final int KEEP_NOTE = 40;

    private static Context appContext;
    private static String lastPath = "";

    private CrashLog() {}

    public static void install(Context context) {
        appContext = context.getApplicationContext();
        // 启动先按保留策略收一次：历史遗留的 crash-*（其中大量其实是 note）会被清到上限内
        prune();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            write(KIND_CRASH, "uncaught", thread, error);
            if (previous != null) {
                previous.uncaughtException(thread, error);
            }
        });
    }

    /** 主动记录一条（比如启动阶段某一步失败但还想继续跑）。 */
    public static void note(String stage, Throwable error) {
        write(KIND_NOTE, stage, Thread.currentThread(), error);
    }

    public static String lastPath() {
        return lastPath;
    }

    /** 记录一条「不带异常」的现场快照，可以顺带把某个线程的栈带上（看门狗用）。 */
    public static void watch(String stage, String detail, Thread target) {
        String msg = detail;
        Throwable snapshot = new Throwable(msg);
        if (target != null) {
            snapshot = new Throwable(msg + "\n目标线程 " + target.getName()
                    + " 状态=" + target.getState());
            snapshot.setStackTrace(target.getStackTrace());
        }
        write(KIND_NOTE, stage, Thread.currentThread(), snapshot);
    }

    private static void write(String kind, String stage, Thread thread, Throwable error) {
        if (appContext == null) return;
        Date now = new Date();
        String timestamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now);
        StringBuilder head = new StringBuilder();
        head.append("time    : ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)).append('\n');
        head.append("kind    : ").append(kind).append('\n');
        head.append("stage   : ").append(stage).append('\n');
        head.append("thread  : ").append(thread == null ? "?" : thread.getName()).append('\n');
        head.append("model   : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        head.append("android : ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        head.append("abis    : ").append(String.join(",", Build.SUPPORTED_ABIS)).append('\n');
        try {
            head.append("version : ").append(appContext.getPackageManager()
                    .getPackageInfo(appContext.getPackageName(), 0).versionName).append('\n');
        } catch (Throwable ignored) {
        }
        // 0.1.145+lib27：每条现场都带一行「热状态 / 大核频率 / 温度」，
        // 事后判断是热降频还是负载变重，不用再靠猜
        try {
            head.append("thermal : ").append(Thermo.summary().trim()).append('\n');
        } catch (Throwable ignored) {
        }
        StringWriter stack = new StringWriter();
        if (error != null) error.printStackTrace(new PrintWriter(stack));
        String text = head + "\n" + stack;

        Log.e(TAG, (KIND_CRASH.equals(kind) ? "崩溃记录 " : "现场记录 ") + stage + "\n" + text);

        // 外部私有目录（Android 11+ 文件管理器进不去，所以内部目录也留一份，
        // 应用内「导出崩溃记录」按钮会把最新那份存到「下载」）
        File external = appContext.getExternalFilesDir(null);
        File internal = appContext.getFilesDir();
        for (File dir : new File[]{external, internal}) {
            if (dir == null) continue;
            File out = new File(dir, uniqueName(dir, kind + "-" + timestamp));
            try (FileWriter writer = new FileWriter(out, false)) {
                writer.write(text);
                writer.flush();
                if (dir == external && KIND_CRASH.equals(kind)) lastPath = out.getAbsolutePath();
            } catch (Throwable ignored) {
            }
        }
        // 一次性连着写几条（启动阶段常见）也不会越过上限
        prune();
    }

    /** 同一秒里写第二条时不能覆盖前一条，改加 -2 / -3 后缀。 */
    private static String uniqueName(File dir, String base) {
        String name = base + ".txt";
        if (!new File(dir, name).exists()) return name;
        for (int n = 2; n < 1000; n++) {
            String alt = base + "-" + n + ".txt";
            if (!new File(dir, alt).exists()) return alt;
        }
        return name;
    }

    /** 按类型和份数上限清理旧文件（crash 20 / note 40）。 */
    private static synchronized void prune() {
        if (appContext == null) return;
        File external = appContext.getExternalFilesDir(null);
        File internal = appContext.getFilesDir();
        for (File dir : new File[]{external, internal}) {
            if (dir == null) continue;
            pruneDir(dir, KIND_CRASH, KEEP_CRASH);
            pruneDir(dir, KIND_NOTE, KEEP_NOTE);
        }
    }

    private static void pruneDir(File dir, String kind, int keep) {
        try {
            String[] names = dir.list();
            if (names == null) return;
            List<File> list = new ArrayList<>();
            for (String name : names) {
                if (name.startsWith(kind + "-") && name.endsWith(".txt")) {
                    list.add(new File(dir, name));
                }
            }
            if (list.size() <= keep) return;
            // 文件名形如 crash-20261217-130449.txt，字典序即时间序，新的排前面
            list.sort(Comparator.comparing(File::getName).reversed());
            for (int i = keep; i < list.size(); i++) {
                //noinspection ResultOfMethodCallIgnored
                list.get(i).delete();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 给「导出崩溃记录」用：优先最新一份真崩溃，没有再退到最新一份现场记录。 */
    public static File newestForExport() {
        if (appContext == null) return null;
        File crash = newest(appContext, KIND_CRASH);
        return crash != null ? crash : newest(appContext, KIND_NOTE);
    }

    /** 没装 install()（比如单元测试）时也能定位文件。 */
    public static File newestForExport(Context ctx) {
        if (ctx == null) return null;
        File crash = newest(ctx.getApplicationContext(), KIND_CRASH);
        return crash != null ? crash : newest(ctx.getApplicationContext(), KIND_NOTE);
    }

    private static File newest(Context ctx, String kind) {
        File best = null;
        for (File dir : new File[]{ctx.getExternalFilesDir(null), ctx.getFilesDir()}) {
            if (dir == null) continue;
            String[] names = dir.list();
            if (names == null) continue;
            List<String> hits = new ArrayList<>();
            for (String name : names) {
                if (name.startsWith(kind + "-") && name.endsWith(".txt")) hits.add(name);
            }
            if (hits.isEmpty()) continue;
            hits.sort(Comparator.naturalOrder());
            String last = hits.get(hits.size() - 1);
            if (best == null || last.compareTo(best.getName()) > 0) best = new File(dir, last);
        }
        return best;
    }
}
