package io.dualpane.app;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/**
 * 游戏库（任务 T0-1 / T0-2）。
 *
 * 三件事：
 *  1. 受管根目录 /内部存储/DualPane/ 的建立与切换；
 *  2. 扫描：受管根 + 老的 files/roms + SAF 目录，三路合并；
 *  3. 索引持久化到 files/library.json（放在应用私有目录，换根不丢库）。
 *
 * 设计原则：**库只是索引，文件躺着不动**。归位（移动）是用户显式动作，见 T6-2。
 */
final class Library {

    static final String DIR_NAME = "DualPane";
    private static final String PREFS = "dualpane_library";
    private static final String KEY_ROOT = "root_path";
    private static final String JSON_NAME = "library.json";
    private static final int SCAN_MAX_DEPTH = 4;
    /** 超过这个大小不算 CRC（NDS/3DS 动辄几百 MB~几 GB，逐字节扫会卡死） */
    private static final long CRC_LIMIT = 16L * 1024 * 1024;

    private final Context app;
    private final LinkedHashMap<String, RomEntry> map = new LinkedHashMap<>();
    private String rootPath;
    private boolean lastScanHadAllFiles;
    private long lastScanAt;
    private int lastScanFiles;
    /**
     * 扫描取消标志。NDS 是 CPU 软渲染 + 60Hz 时钟推进，任何后台 CPU/IO 都会先伤到它，
     * 所以进游戏前必须能把扫描立刻掐掉，别让哈希和遍历跟帧节拍抢核。
     */
    private volatile boolean cancelRequested;

    void requestCancel() {
        cancelRequested = true;
    }

    Library(Context context) {
        this.app = context.getApplicationContext();
        this.rootPath = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_ROOT, null);
    }

    // ---------------- 受管根 ----------------

    /** 全盘权限拿到了没有（Android 11+ 需要 MANAGE_EXTERNAL_STORAGE）。 */
    static boolean hasAllFiles() {
        if (Build.VERSION.SDK_INT < 30) return true;
        try {
            return Environment.isExternalStorageManager();
        } catch (Throwable t) {
            return false;
        }
    }

    File root() {
        if (rootPath != null && !rootPath.isEmpty()) return new File(rootPath);
        return defaultRoot();
    }

    private File defaultRoot() {
        if (hasAllFiles()) {
            File ext = Environment.getExternalStorageDirectory();
            if (ext != null) return new File(ext, DIR_NAME);
        }
        // 没授权时退回应用专属目录：虽然用户不方便往里放东西，但库不至于空着
        File base = app.getExternalFilesDir(null);
        return new File(base != null ? base : app.getFilesDir(), DIR_NAME);
    }

    String rootPathText() {
        return root().getAbsolutePath();
    }

    void setRoot(String path) {
        rootPath = path;
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_ROOT, path).apply();
    }

    /** 建目录：roms/<机种> / saves / states / trash。返回是否成功。 */
    boolean ensureDirs() {
        File root = root();
        boolean ok = root.isDirectory() || root.mkdirs();
        ok &= mk(new File(root, "roms"));
        for (SystemDef d : SystemDef.ALL) {
            if (d.available || SystemDef.MODE_WEB.equals(d.mode)) {
                mk(new File(new File(root, "roms"), d.id));
            }
        }
        mk(new File(root, "saves"));
        mk(new File(root, "states"));
        mk(new File(root, "trash"));
        return ok;
    }

    private static boolean mk(File dir) {
        return dir.isDirectory() || dir.mkdirs();
    }

    // ---------------- 扫描 ----------------

    /**
     * 全量扫描。必须放后台线程调用（会读文件算 CRC）。
     * 返回扫描到的条目数。
     */
    int scan(Context context) {
        // 先把自己的优先级压到后台，别跟 60Hz 帧时钟抢核
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        } catch (Throwable ignored) {
        }
        cancelRequested = false;
        LinkedHashMap<String, RomEntry> next = new LinkedHashMap<>();
        lastScanHadAllFiles = hasAllFiles();

        // 1) 受管根 roms/（可递归到 4 层，用户自己分文件夹也认）
        File roms = new File(root(), "roms");
        if (roms.isDirectory()) walk(roms, next, 0);

        // 2) 老位置：应用专属 files/roms（历史上就放这儿，不能丢）
        File legacy = context.getExternalFilesDir("roms");
        if (legacy != null && legacy.isDirectory()) walk(legacy, next, 0);

        // 3) SAF 选过的目录（没全盘权限时的主通路）
        Uri tree = RomStore.tree(context);
        if (tree != null) {
            for (RomStore.Entry e : RomStore.listRoms(context, tree)) {
                RomEntry r = new RomEntry();
                r.uri = e.uri == null ? null : e.uri.toString();
                if (r.uri == null) continue;
                r.name = e.name;
                r.size = e.size;
                SystemDef d = SystemDef.detect(e.name);
                if (d == null) continue;
                r.system = d.id;
                r.romId = fallbackId(r.name, r.size);
                next.put(r.key(), r);
            }
        }

        // 合并上次的游玩记录 / 收藏 / CRC 缓存
        for (RomEntry e : next.values()) {
            if (cancelRequested) return -1;
            RomEntry old = map.get(e.key());
            if (old != null) {
                e.lastPlayed = old.lastPlayed;
                e.favorite = old.favorite;
                if (old.romId != null && old.size == e.size && old.mtime == e.mtime) {
                    e.romId = old.romId;
                }
            }
            if (e.romId == null) e.romId = computeId(e);
        }

        if (cancelRequested) return -1;

        // 上次有、这次没有 → 标 missing，不直接删（文件可能只是暂时拔了卡）
        for (RomEntry old : map.values()) {
            if (next.containsKey(old.key())) continue;
            if (isUnderScannedRoot(old)) {
                old.missing = true;
                next.put(old.key(), old);
            }
        }

        map.clear();
        map.putAll(next);
        lastScanAt = System.currentTimeMillis();
        lastScanFiles = map.size();
        return map.size();
    }

    private boolean isUnderScannedRoot(RomEntry e) {
        if (e.path == null) return e.uri != null && RomStore.tree(app) != null;
        String r = root().getAbsolutePath();
        String legacy = app.getExternalFilesDir("roms") == null
                ? "" : app.getExternalFilesDir("roms").getAbsolutePath();
        return e.path.startsWith(r) || (!legacy.isEmpty() && e.path.startsWith(legacy));
    }

    private void walk(File dir, LinkedHashMap<String, RomEntry> out, int depth) {
        if (depth > SCAN_MAX_DEPTH || dir == null || cancelRequested) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (cancelRequested) return;
            if (f == null) continue;
            if (f.isDirectory()) {
                String n = f.getName();
                if (n.startsWith(".")) continue;
                walk(f, out, depth + 1);
                continue;
            }
            if (!f.isFile() || f.length() <= 0) continue;
            SystemDef d = SystemDef.detect(f.getName());
            if (d == null) continue;
            RomEntry e = new RomEntry();
            e.path = f.getAbsolutePath();
            e.name = f.getName();
            e.size = f.length();
            e.mtime = f.lastModified();
            e.system = d.id;
            RomEntry old = map.get(e.key());
            if (old != null && old.size == e.size && old.mtime == e.mtime && old.romId != null) {
                e.romId = old.romId;
                e.lastPlayed = old.lastPlayed;
                e.favorite = old.favorite;
            } else {
                e.romId = computeId(e);
            }
            out.put(e.key(), e);
        }
    }

    /** CRC32 会在 <16MB 的文件上算；更大的用「大小 + 名哈希」，保证扫描快。 */
    private String computeId(RomEntry e) {
        if (cancelRequested) return fallbackId(e.name, e.size);
        if (e.path != null && e.size > 0 && e.size <= CRC_LIMIT) {
            String crc = crc32Hex(new File(e.path));
            if (crc != null) return "c" + crc;
        }
        return fallbackId(e.name, e.size);
    }

    static String fallbackId(String name, long size) {
        int h = name == null ? 0 : name.toLowerCase(Locale.ROOT).hashCode();
        return String.format(Locale.ROOT, "n%x-%08x", size, h);
    }

    private static String crc32Hex(File f) {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) crc.update(buf, 0, n);
            return String.format(Locale.ROOT, "%08x", crc.getValue());
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------- 查询 ----------------

    List<RomEntry> all() {
        List<RomEntry> out = new ArrayList<>(map.values());
        out.sort((a, b) -> {
            if (a.missing != b.missing) return a.missing ? 1 : -1;
            if (a.lastPlayed != b.lastPlayed) return Long.compare(b.lastPlayed, a.lastPlayed);
            return String.CASE_INSENSITIVE_ORDER.compare(a.name == null ? "" : a.name,
                    b.name == null ? "" : b.name);
        });
        return out;
    }

    /** 按机种分组，顺序跟 SystemDef.ALL 一致，空组不返回。 */
    LinkedHashMap<SystemDef, List<RomEntry>> grouped() {
        LinkedHashMap<SystemDef, List<RomEntry>> out = new LinkedHashMap<>();
        for (SystemDef d : SystemDef.ALL) {
            List<RomEntry> list = new ArrayList<>();
            for (RomEntry e : map.values()) if (d.id.equals(e.system)) list.add(e);
            if (list.isEmpty()) continue;
            list.sort((a, b) -> {
                if (a.missing != b.missing) return a.missing ? 1 : -1;
                if (a.lastPlayed != b.lastPlayed) return Long.compare(b.lastPlayed, a.lastPlayed);
                return String.CASE_INSENSITIVE_ORDER.compare(a.name == null ? "" : a.name,
                        b.name == null ? "" : b.name);
            });
            out.put(d, list);
        }
        return out;
    }

    int total() {
        return map.size();
    }

    /**
     * 同内容（romId 相同）的条目数（T6-1 去重标记）。
     *
     * 只打标不删：同一份 ROM 的三个副本在库里是三行、各自能玩，旁边标「重复 ×3」，
     * 让用户自己决定删哪个 —— 自动删文件属于「自动整理」，明确不做。
     */
    int sameContent(String romId) {
        if (romId == null || romId.isEmpty()) return 1;
        int n = 0;
        for (RomEntry e : map.values()) if (romId.equals(e.romId)) n++;
        return Math.max(1, n);
    }

    int runnableCount() {
        int n = 0;
        for (RomEntry e : map.values()) {
            SystemDef d = e.def();
            if (d != null && d.runnable() && !e.missing) n++;
        }
        return n;
    }

    long lastScanAt() {
        return lastScanAt;
    }

    boolean lastScanHadAllFiles() {
        return lastScanHadAllFiles;
    }

    void markPlayed(RomEntry e) {
        if (e == null) return;
        e.lastPlayed = System.currentTimeMillis();
    }

    /** 按 romId 找条目（/rom/<id> 用）。找不到返回 null，调用方给 404。 */
    RomEntry byRomId(String id) {
        if (id == null) return null;
        for (RomEntry e : map.values()) if (id.equals(e.romId)) return e;
        return null;
    }

    /** 打开条目内容：本地路径走 File，SAF 走 ContentResolver。 */
    java.io.InputStream openStream(RomEntry e) throws java.io.IOException {
        if (e == null) throw new java.io.IOException("null entry");
        if (e.path != null) return new FileInputStream(e.path);
        if (e.uri != null) {
            java.io.InputStream in = app.getContentResolver().openInputStream(Uri.parse(e.uri));
            if (in == null) throw new java.io.IOException("uri 打不开: " + e.uri);
            return in;
        }
        throw new java.io.IOException("条目没有位置");
    }

    // ---------------- 持久化 ----------------

    File jsonFile() {
        return new File(app.getFilesDir(), JSON_NAME);
    }

    void load() {
        File f = jsonFile();
        if (!f.isFile()) return;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 8 * 1024 * 1024)];
            int off = 0, n;
            while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            JSONObject root = new JSONObject(new String(buf, 0, off, StandardCharsets.UTF_8));
            JSONArray arr = root.optJSONArray("items");
            if (arr == null) return;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                RomEntry e = new RomEntry();
                e.romId = o.optString("id", null);
                e.system = o.optString("sys", null);
                e.name = o.optString("name", null);
                e.size = o.optLong("size", 0);
                e.path = o.has("path") ? o.optString("path") : null;
                e.uri = o.has("uri") ? o.optString("uri") : null;
                e.mtime = o.optLong("mtime", 0);
                e.lastPlayed = o.optLong("played", 0);
                e.favorite = o.optBoolean("fav", false);
                e.missing = o.optBoolean("missing", false);
                if (e.name == null || e.key().length() < 3) continue;
                map.put(e.key(), e);
            }
            rootPath = root.optString("root", rootPath);
        } catch (Throwable t) {
            android.util.Log.w("DPLib", "读库失败，按空库处理", t);
        }
    }

    void save() {
        try {
            JSONObject root = new JSONObject();
            root.put("v", 1);
            root.put("root", rootPathText());
            JSONArray arr = new JSONArray();
            for (RomEntry e : map.values()) {
                JSONObject o = new JSONObject();
                o.put("id", e.romId);
                o.put("sys", e.system);
                o.put("name", e.name);
                o.put("size", e.size);
                if (e.path != null) o.put("path", e.path);
                if (e.uri != null) o.put("uri", e.uri);
                o.put("mtime", e.mtime);
                o.put("played", e.lastPlayed);
                o.put("fav", e.favorite);
                o.put("missing", e.missing);
                arr.put(o);
            }
            root.put("items", arr);
            File tmp = new File(app.getFilesDir(), JSON_NAME + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(root.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            File target = jsonFile();
            if (!tmp.renameTo(target)) {
                // 某些文件系统上 rename 覆盖会失败，退一步直写
                try (FileOutputStream out = new FileOutputStream(target)) {
                    out.write(root.toString().getBytes(StandardCharsets.UTF_8));
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Throwable t) {
            android.util.Log.w("DPLib", "写库失败", t);
        }
    }
}
