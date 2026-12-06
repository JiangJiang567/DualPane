package io.dualpane.app;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 崩溃自留证据。
 *
 * 目的：手机上闪退时没法接 USB 抓 logcat，就把栈写到外部私有目录里，
 * 文件路径固定、文件名带时间戳，用户直接用文件管理器就能取出来发回来。
 *
 * 注意：这里只能抓到「进程起来之后」的异常。如果是 .so 在类初始化阶段就挂
 * （Application.onCreate 之前），那还是得靠 adb logcat。
 */
public final class CrashLog {

    private static final String TAG = "DualPane";

    private static Context appContext;
    private static String lastPath = "";

    private CrashLog() {}

    public static void install(Context context) {
        appContext = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            write("uncaught", thread, error);
            if (previous != null) {
                previous.uncaughtException(thread, error);
            }
        });
    }

    /** 主动记录一条（比如启动阶段某一步失败但还想继续跑）。 */
    public static void note(String stage, Throwable error) {
        write(stage, Thread.currentThread(), error);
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
        write(stage, Thread.currentThread(), snapshot);
    }

    private static void write(String stage, Thread thread, Throwable error) {
        String timestamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        StringBuilder head = new StringBuilder();
        head.append("time    : ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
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
        error.printStackTrace(new PrintWriter(stack));
        String text = head + "\n" + stack;

        Log.e(TAG, "崩溃记录 " + stage + "\n" + text);

        // 外部私有目录（Android 11+ 文件管理器进不去，所以内部目录也留一份，
        // 应用内「导出崩溃记录」按钮会把最新那份存到「下载」）
        File external = appContext.getExternalFilesDir(null);
        File internal = appContext.getFilesDir();
        for (File dir : new File[]{external, internal}) {
            if (dir == null) continue;
            File out = new File(dir, "crash-" + timestamp + ".txt");
            try (FileWriter writer = new FileWriter(out, false)) {
                writer.write(text);
                writer.flush();
                if (dir == external) lastPath = out.getAbsolutePath();
            } catch (Throwable ignored) {
            }
        }
    }
}
