package io.dualpane.app;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 存档真源（任务 T4-1）。
 *
 * 目录：`saves/&lt;system&gt;/&lt;romId&gt;/`
 *  - `battery.srm` —— 内核当前生效的那一份（每个 ROM 只有一份，内核只认一个 save ram 区）
 *  - `meta.json`   —— 大小 / seq / 时间 / 来源设备 / save type
 *  - `auto/`       —— 每次覆盖前的保护性备份，只留最近 5 份
 *  - `slots/1..8`  —— 用户可见的存档位（T4-5，本轮先建目录不做 UI）
 *  - `state0..7`   —— 即时存档（T4-5）
 *
 * 两条硬规则：
 *  1. **身份只认 romId**，不认文件名，副屏传上来什么名字都不影响落点。
 *  2. **seq 只增不减**：旧 seq 的写入一律拒绝（返回 latestSeq），避免慢设备把新进度盖掉。
 *
 * 所有方法都是同步块保护的：WS/HTTP 两个线程可能同时写同一个存档。
 */
final class SaveStore {

    static final int MAX_STATES = 8;
    static final int MAX_SLOTS = 8;
    private static final int AUTO_KEEP = 5;

    private final Library lib;

    SaveStore(Library lib) {
        this.lib = lib;
    }

    // ---------------- 路径 ----------------

    /** 只允许 [A-Za-z0-9._-]：system / romId 直接参与拼路径，不能放 `..` 进来。 */
    private static boolean safe(String s) {
        if (s == null || s.isEmpty() || s.length() > 96) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
            if (!ok) return false;
        }
        return !s.contains("..");
    }

    File dir(String system, String romId) {
        if (lib == null || !safe(system) || !safe(romId)) return null;
        return new File(new File(new File(lib.root(), "saves"), system), romId);
    }

    File battery(String system, String romId) {
        File d = dir(system, romId);
        return d == null ? null : new File(d, "battery.srm");
    }

    File state(String system, String romId, int idx) {
        if (idx < 0 || idx >= MAX_STATES) return null;
        File d = dir(system, romId);
        return d == null ? null : new File(d, "state" + idx);
    }

    File slot(String system, String romId, int idx) {
        if (idx < 1 || idx > MAX_SLOTS) return null;
        File d = dir(system, romId);
        return d == null ? null : new File(new File(d, "slots"), String.valueOf(idx));
    }

    private File meta(String system, String romId) {
        File d = dir(system, romId);
        return d == null ? null : new File(d, "meta.json");
    }

    // ---------------- 读 ----------------

    /** 读 battery.srm；没有或读失败返回 null（调用方按「新档」处理，不要当成 0 字节档写回）。 */
    byte[] read(String system, String romId) {
        File f = battery(system, romId);
        if (f == null || !f.isFile()) return null;
        synchronized (this) {
            long len = f.length();
            if (len <= 0 || len > 16L * 1024 * 1024) return null;   // GBA 128KB 量级，16MB 已是上限
            try (InputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[(int) len];
                int off = 0;
                while (off < buf.length) {
                    int n = in.read(buf, off, buf.length - off);
                    if (n <= 0) break;
                    off += n;
                }
                return off == buf.length ? buf : null;
            } catch (IOException e) {
                return null;
            }
        }
    }

    // ---------------- 写 ----------------

    /**
     * 写一份存档。seq 语义：
     *  - seq &lt;= 0：不参与判旧（主机本地写、首次上传）；
     *  - 否则必须严格大于已存 seq，否则拒绝并回 latestSeq。
     *
     * @return 写入后的 seq；0 表示被拒（调用方用 {@link #seq} 取最新值告诉对端）
     */
    synchronized long write(String system, String romId, byte[] data, long seq, String source) {
        File f = battery(system, romId);
        if (f == null || data == null || data.length == 0) return 0;
        if (data.length > 16L * 1024 * 1024) return 0;
        File d = f.getParentFile();
        if (d == null || (!d.isDirectory() && !d.mkdirs())) return 0;

        long cur = seqOf(system, romId);
        if (seq > 0 && cur > 0 && seq <= cur) return 0;            // 旧 seq 一律拒绝
        long next = Math.max(cur, seq > 0 ? seq : cur) + 1;

        // 覆盖前先留一份保护备份，回头能找回（对应 T4-5 的 auto/）
        if (f.isFile() && f.length() > 0) backup(f, system, romId);

        File tmp = new File(d, "battery.srm.tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            out.flush();
            out.getFD().sync();
        } catch (IOException e) {
            tmp.delete();
            return 0;
        }
        // 同卷 rename 是原子的：要么旧的还在，要么新的已在，不会留半截文件
        if (!tmp.renameTo(f)) {
            f.delete();
            if (!tmp.renameTo(f)) {
                tmp.delete();
                return 0;
            }
        }
        writeMeta(system, romId, next, data.length, source);
        return next;
    }

    private void backup(File src, String system, String romId) {
        File d = dir(system, romId);
        if (d == null) return;
        File auto = new File(d, "auto");
        if (!auto.isDirectory() && !auto.mkdirs()) return;
        File dst = new File(auto, "auto-" + System.currentTimeMillis() + ".srm");
        try (InputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (IOException e) {
            dst.delete();
            return;
        }
        // 只留最近 5 份
        File[] all = auto.listFiles();
        if (all == null || all.length <= AUTO_KEEP) return;
        List<File> sorted = new ArrayList<>();
        Collections.addAll(sorted, all);
        sorted.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (int i = 0; i < sorted.size() - AUTO_KEEP; i++) sorted.get(i).delete();
    }

    // ---------------- meta ----------------

    long seq(String system, String romId) {
        return seqOf(system, romId);
    }

    private long seqOf(String system, String romId) {
        String json = readText(meta(system, romId));
        if (json == null) return 0;
        return num(json, "seq", 0);
    }

    private void writeMeta(String system, String romId, long seq, int size, String source) {
        File m = meta(system, romId);
        if (m == null) return;
        File dir = m.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return;
        String src = source == null ? "" : source.replace("\\", "").replace("\"", "");
        if (src.length() > 32) src = src.substring(0, 32);
        String json = "{\"seq\":" + seq
                + ",\"size\":" + size
                + ",\"at\":" + System.currentTimeMillis()
                + ",\"source\":\"" + src + "\"}";
        File tmp = new File(m.getAbsolutePath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(m)) {
            m.delete();
            tmp.renameTo(m);
        }
    }

    /** 给前端/界面的那一份：seq / 大小 / 时间 / 来源 / ETag。 */
    String metaJson(String system, String romId) {
        File f = battery(system, romId);
        long size = f != null && f.isFile() ? f.length() : 0;
        String m = readText(meta(system, romId));
        long seq = m == null ? 0 : num(m, "seq", 0);
        long at = m == null ? 0 : num(m, "at", 0);
        String src = m == null ? "" : str(m, "source");
        return "{\"ok\":true"
                + ",\"seq\":" + seq
                + ",\"size\":" + size
                + ",\"at\":" + at
                + ",\"source\":\"" + src + "\""
                + ",\"etag\":\"" + etag(seq, size) + "\""
                + ",\"slots\":" + MAX_SLOTS
                + ",\"states\":" + MAX_STATES
                + "}";
    }

    static String etag(long seq, long size) {
        return "s" + seq + "-" + size;
    }

    // ---------------- 小工具 ----------------

    private static String readText(File f) {
        if (f == null || !f.isFile()) return null;
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 64 * 1024)];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) break;
                off += n;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** 这个项目的 JSON 都是自己写的扁平对象，取数字不值当引 org.json。 */
    private static long num(String json, String key, long def) {
        int i = json.indexOf("\"" + key + "\":");
        if (i < 0) return def;
        i += key.length() + 3;
        int j = i;
        while (j < json.length() && (Character.isDigit(json.charAt(j)) || json.charAt(j) == '-')) j++;
        try {
            return Long.parseLong(json.substring(i, j));
        } catch (RuntimeException e) {
            return def;
        }
    }

    private static String str(String json, String key) {
        int i = json.indexOf("\"" + key + "\":\"");
        if (i < 0) return "";
        i += key.length() + 4;
        int j = json.indexOf('"', i);
        return j < 0 ? "" : json.substring(i, j);
    }
}
