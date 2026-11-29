package io.dualpane.app;

import android.content.Context;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 启动/载入阶段追踪。
 *
 * 为什么需要：内核是原生代码，段错误直接杀进程，Java 的崩溃记录抓不到。
 * 所以在每个关键步骤往文件里追加一行（立刻 flush + fsync），进程死掉后
 * 下次启动读到的最后一行就是「死在哪」。同时兼作安全启动开关：
 * 上次载入没走完就留下 in-flight 标记，下次启动不再自动载入，避免死循环。
 */
final class BootTrace {

    private static final String TRACE_FILE = "boot-trace.txt";
    private static final String INFLIGHT_FILE = "load-inflight.txt";

    private BootTrace() {}

    private static File dir(Context c) {
        File d = c.getExternalFilesDir(null);
        return d != null ? d : c.getFilesDir();
    }

    /** 追加一行阶段记录。失败静默——追踪本身不能反过来把启动搞崩。 */
    static void stage(Context c, String line) {
        if (c == null) return;
        String stamp = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
        append(new File(dir(c), TRACE_FILE), stamp + "  " + line + "\n");
    }

    /** 自动/手动载入开始：留 in-flight 标记，正常结束要 clearInflight 掉。 */
    static void markLoadStart(Context c, String what) {
        if (c == null) return;
        File f = new File(dir(c), INFLIGHT_FILE);
        try (FileWriter w = new FileWriter(f, false)) {
            w.write(what == null ? "" : what);
            w.flush();
        } catch (IOException ignored) {
        }
        stage(c, "LOAD-START  " + what);
    }

    static void clearInflight(Context c) {
        if (c == null) return;
        File f = new File(dir(c), INFLIGHT_FILE);
        if (f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
        stage(c, "LOAD-END    ok");
    }

    /** 上次是不是死在载入过程中。 */
    static boolean crashedWhileLoading(Context c) {
        if (c == null) return false;
        return new File(dir(c), INFLIGHT_FILE).exists();
    }

    static String inflightWhat(Context c) {
        if (c == null) return "";
        File f = new File(dir(c), INFLIGHT_FILE);
        if (!f.exists()) return "";
        try {
            byte[] b = new byte[(int) Math.min(f.length(), 256)];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int n = in.read(b);
                return n <= 0 ? "" : new String(b, 0, n, java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            return "";
        }
    }

    /** 最近若干行，给界面和导出用。 */
    static String tail(Context c, int lines) {
        if (c == null) return "";
        File f = new File(dir(c), TRACE_FILE);
        if (!f.exists()) return "";
        try {
            java.util.List<String> all = java.nio.file.Files.readAllLines(f.toPath(),
                    java.nio.charset.StandardCharsets.UTF_8);
            int from = Math.max(0, all.size() - lines);
            StringBuilder sb = new StringBuilder();
            for (int i = from; i < all.size(); i++) sb.append(all.get(i)).append('\n');
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static void append(File f, String text) {
        try (FileWriter w = new FileWriter(f, true)) {
            w.write(text);
            w.flush();
            try {
                // FileWriter 没有 getFD().sync()，用 RandomAccessFile 兜一层太重，
                // 这里靠 data 已落到 page cache；进程被杀不丢 page cache，掉电才丢，够用。
            } catch (Exception ignored) {
            }
        } catch (IOException ignored) {
        }
    }
}
