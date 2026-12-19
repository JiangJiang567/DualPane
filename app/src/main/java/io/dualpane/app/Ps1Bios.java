package io.dualpane.app;

import android.app.Activity;
import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * PS1 BIOS 的落地与状态（0.1.305）。
 *
 * PCSX-ReARMed 扫 system dir 时是**按内容**认 BIOS 的（bios_probe 看大小 + 头部），
 * 不看文件名，所以用户从哪弄来的 scph1001.bin / scph7502.bin 丢进 files/ps1 就直接生效，
 * 不用改名、也不用建子目录。
 *
 * 没有 BIOS 时内核用内置 HLE 兜底（日志 "HLE BIOS initialized."），引导链路照走，
 * 但依赖 BIOS 字体/时序的那部分游戏会黑屏或卡开头。这里的定位是"让用户看得见、放得进、知道该放"，
 * 不是去补 HLE —— 那条路在别的实现里已经被证明性价比极低。
 */
final class Ps1Bios {

    private static final String PREF = "dp_pref";
    private static final String KEY_HINT = "ps1_bios_hint_once";

    private Ps1Bios() {}

    static File dir() {
        File d = new File(DualPaneApp.context().getFilesDir(), "ps1");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /**
     * 目录里"看起来是 PS1 BIOS"的文件。
     * 真 BIOS 是 512 KB（也有 4 MB 的 7000 系列改版），PCSX 自己还会按内容再筛一遍，
     * 这里只按大小粗筛，避免把记忆卡/存档混进状态显示。
     */
    static List<String> found() {
        List<String> out = new ArrayList<>();
        File[] fs = dir().listFiles();
        if (fs == null) return out;
        for (File f : fs) {
            if (!f.isFile()) continue;
            long n = f.length();
            if (n == 512L * 1024 || n == 4L * 1024 * 1024) out.add(f.getName());
        }
        java.util.Collections.sort(out);
        return out;
    }

    static boolean has() {
        return !found().isEmpty();
    }

    /** 设置页那一行显示什么 */
    static String status() {
        List<String> f = found();
        if (f.isEmpty()) return "未检测到 · 现在用 HLE 引导";
        return f.get(0) + (f.size() > 1 ? "（共 " + f.size() + " 个）" : "");
    }

    /**
     * 从 SAF 的 uri 拷进 files/ps1，保留原文件名。
     * @return null 表示成功，否则是给用户看的原因。
     */
    static String importFrom(ContentResolver cr, Uri uri) {
        String name = displayName(cr, uri);
        if (name == null || name.isEmpty()) name = "scph1001.bin";
        // 只留文件名，别让 uri 里的路径成分带进来
        name = new File(name).getName();
        if (name.startsWith(".")) name = "bios" + name;

        File dst = new File(dir(), name);
        try (InputStream in = cr.openInputStream(uri);
             OutputStream out = new FileOutputStream(dst)) {
            if (in == null) return "打不开所选文件";
            byte[] buf = new byte[1 << 16];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            if (total < 128 * 1024) {
                dst.delete();
                return "这个文件只有 " + total + " 字节，不像 BIOS（正常约 512 KB）";
            }
        } catch (Exception e) {
            return "拷贝失败：" + e.getMessage();
        }
        return null;
    }

    private static String displayName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) return c.getString(i);
            }
        } catch (Throwable ignored) {
        }
        String p = uri.getLastPathSegment();
        return p == null ? null : new File(p).getName();
    }

    /**
     * 第一次进 PS1 游戏且没有 BIOS 时给一条提示，只提示一次。
     * 用 Toast 而不是对话框：载入流程是同步的，弹窗会把"正在载入"的节奏打乱。
     */
    static void hintOnce(Activity act) {
        if (act == null || has()) return;
        android.content.SharedPreferences sp = act.getSharedPreferences(PREF, Activity.MODE_PRIVATE);
        if (sp.getBoolean(KEY_HINT, false)) return;
        sp.edit().putBoolean(KEY_HINT, true).apply();
        android.widget.Toast.makeText(act,
                "PS1 没检测到 BIOS，先用内置 HLE 引导；遇到黑屏/卡开头，去设置 → PS1 BIOS 导入 scph1001.bin",
                android.widget.Toast.LENGTH_LONG).show();
    }
}
