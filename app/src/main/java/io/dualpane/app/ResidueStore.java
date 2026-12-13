package io.dualpane.app;

import android.content.Context;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 【0.1.250-e11】残留副本清理：
 * 同一个 ROM 在「库根目录（/sdcard/DualPane/roms/…）」和「应用专属 files/roms」里各躺一份，
 * 玩的时候只用私有目录那份，根目录那份白占空间（NDS/3DS 一款动辄几百 MB~1GB）。
 *
 * 判定保守：只有「同名 + 同大小」的孪生文件才算副本，只删应用私有目录里的那份，
 * 库根目录里用户自己放的原件一律不动。
 */
final class ResidueStore {

    /** 一份可删的副本：file 是要删的那份，keptPath 是保留的那份。 */
    static final class Item {
        final File file;
        final long bytes;
        final String name;
        final String keptPath;

        Item(File file, long bytes, String name, String keptPath) {
            this.file = file;
            this.bytes = bytes;
            this.name = name;
            this.keptPath = keptPath;
        }
    }

    private ResidueStore() {}

    /** 扫出所有「私有目录里有、库根目录里也有同名同大小」的副本。 */
    static List<Item> scan(Context ctx) {
        List<Item> out = new ArrayList<>();
        Map<String, String> keep = new LinkedHashMap<>();   // 名字|大小 → 保留的路径

        // 1) 库根目录 = 用户自己放 ROM 的地方，只建索引，不删
        for (File root : libraryRoots(ctx)) {
            if (root == null || !root.isDirectory()) continue;
            index(root, keep, 0);
        }
        if (keep.isEmpty()) return out;

        // 2) 应用私有目录 = 历史拷贝 / 缓存，和根目录撞了的才算副本
        for (File dir : privateRoots(ctx)) {
            if (dir == null || !dir.isDirectory()) continue;
            collect(dir, keep, out, 0);
        }
        return out;
    }

    static long total(List<Item> items) {
        long n = 0;
        for (Item i : items) n += i.bytes;
        return n;
    }

    /** 删副本；返回实际释放的字节数，并清掉因此变空的目录。 */
    static long deleteAll(List<Item> items) {
        long freed = 0;
        Set<File> touched = new HashSet<>();
        for (Item i : items) {
            if (i.file == null) continue;
            long before = i.file.length();
            touched.add(i.file.getParentFile());
            if (i.file.delete()) freed += before;
        }
        for (File dir : touched) pruneEmptyDirs(dir, 0);
        return freed;
    }

    // ---------------- 内部 ----------------

    private static List<File> libraryRoots(Context ctx) {
        List<File> list = new ArrayList<>();
        String configured = ctx.getSharedPreferences("dualpane_library", Context.MODE_PRIVATE)
                .getString("root_path", null);
        if (configured != null && !configured.isEmpty()) list.add(new File(configured));
        File ext = android.os.Environment.getExternalStorageDirectory();
        if (ext != null) list.add(new File(ext, Library.DIR_NAME));
        return list;
    }

    private static List<File> privateRoots(Context ctx) {
        List<File> list = new ArrayList<>();
        list.add(ctx.getExternalFilesDir("roms"));        // 老的拷贝位置
        list.add(ctx.getExternalFilesDir(Library.DIR_NAME)); // 没全盘权限时的退路
        return list;
    }

    private static String key(File f) {
        return f.getName().toLowerCase(Locale.ROOT) + "|" + f.length();
    }

    private static void index(File dir, Map<String, String> keep, int depth) {
        if (depth > 4) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) index(f, keep, depth + 1);
            else if (f.length() > 0) keep.putIfAbsent(key(f), f.getAbsolutePath());
        }
    }

    private static void collect(File dir, Map<String, String> keep, List<Item> out, int depth) {
        if (depth > 4) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) {
                collect(f, keep, out, depth + 1);
                continue;
            }
            if (f.length() <= 0) continue;
            String kept = keep.get(key(f));
            if (kept == null) continue;
            if (kept.equals(f.getAbsolutePath())) continue;
            out.add(new Item(f, f.length(), f.getName(), kept));
        }
    }

    private static void pruneEmptyDirs(File dir, int depth) {
        if (dir == null || depth > 4) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) if (f.isDirectory()) pruneEmptyDirs(f, depth + 1);
        File[] now = dir.listFiles();
        if (now != null && now.length == 0 && dir.getParentFile() != null) dir.delete();
    }
}
