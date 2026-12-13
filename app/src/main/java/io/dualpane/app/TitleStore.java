package io.dualpane.app;

import android.content.Context;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【0.1.250-e11】虚拟 SD 卡上已安装的 3DS 标题：扫描、统计、分组、删除。
 *
 * 存储布局（与真机一致）：
 *   saves/sdmc/Nintendo 3DS/&lt;SYSTEM_ID&gt;/&lt;SDCARD_ID&gt;/title/&lt;hi8&gt;/&lt;lo8&gt;/
 *       content/   安装内容（00000000.app / 00000001.app / 00000000.tmd）
 *       data/      本体存档
 *   extdata/&lt;hi8&gt;/&lt;lo8&gt;/user/   扩展存档
 *
 * 类别按 title id 高位分：00040000 本体、0004000E 更新、0004008C DLC，其余（00048000 等）当系统标题，不列不可删。
 */
final class TitleStore {

    static final int KIND_BASE = 0;
    static final int KIND_UPDATE = 1;
    static final int KIND_DLC = 2;

    static final class Item {
        String titleId;       // 16 位小写十六进制
        int kind;
        long contentBytes;
        long saveBytes;       // title/<..>/data 里的存档
        long extBytes;        // extdata 里的存档
        long when;            // 安装时间（content 目录 mtime）
        File dir;             // title/<hi8>/<lo8>
        File extDir;          // extdata/<hi8>/<lo8>，可能为 null

        long total() { return contentBytes + saveBytes + extBytes; }
        String kindLabel() {
            switch (kind) {
                case KIND_BASE: return "本体";
                case KIND_UPDATE: return "更新";
                case KIND_DLC: return "DLC";
                default: return "系统";
            }
        }
    }

    static final class Group {
        String key;           // 低位 8 位十六进制（本体 / 更新 / DLC 共用）
        String name;          // 显示名
        List<Item> items = new ArrayList<>();

        Item base() {
            for (Item i : items) if (i.kind == KIND_BASE) return i;
            return null;
        }

        Item update() {
            for (Item i : items) if (i.kind == KIND_UPDATE) return i;
            return null;
        }

        Item dlc() {
            for (Item i : items) if (i.kind == KIND_DLC) return i;
            return null;
        }

        long total() {
            long n = 0;
            for (Item i : items) n += i.total();
            return n;
        }
    }

    private TitleStore() {
    }

    private static File titleRoot(Context ctx) {
        File files = ctx.getExternalFilesDir(null);
        File base = files != null ? files : ctx.getFilesDir();
        return new File(base, "saves/sdmc/Nintendo 3DS");
    }

    private static File extRoot(Context ctx) {
        File files = ctx.getExternalFilesDir(null);
        File base = files != null ? files : ctx.getFilesDir();
        return new File(base, "saves/sdmc/Nintendo 3DS");
    }

    /** 递归统计目录字节数（文件不存在返回 0）。 */
    static long dirBytes(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        File[] kids = f.listFiles();
        if (kids == null) return 0;
        long n = 0;
        for (File k : kids) n += dirBytes(k);
        return n;
    }

    private static int kindOf(String hi8) {
        String h = hi8.toLowerCase();
        if (h.equals("00040000")) return KIND_BASE;
        if (h.equals("0004000e")) return KIND_UPDATE;
        if (h.equals("0004008c")) return KIND_DLC;
        return -1;
    }

    /** 扫一遍：只返回本体/更新/DLC；系统标题直接跳过。 */
    static List<Item> scan(Context ctx) {
        List<Item> out = new ArrayList<>();
        File root = titleRoot(ctx);
        File[] systems = root.listFiles();
        if (systems == null) return out;
        for (File sys : systems) {
            File[] cards = sys.listFiles();
            if (cards == null) continue;
            for (File card : cards) {
                File titles = new File(card, "title");
                File[] his = titles.listFiles();
                if (his == null) continue;
                for (File hi : his) {
                    int kind = kindOf(hi.getName());
                    if (kind < 0) continue;                    // 系统标题不列
                    File[] los = hi.listFiles();
                    if (los == null) continue;
                    for (File lo : los) {
                        Item it = new Item();
                        it.kind = kind;
                        it.titleId = hi.getName().toLowerCase() + lo.getName().toLowerCase();
                        it.dir = lo;
                        File content = new File(lo, "content");
                        if (!content.isDirectory()) continue;   // 只剩空目录的残壳不进列表
                        it.contentBytes = dirBytes(content);
                        it.when = content.lastModified();
                        it.saveBytes = kind == KIND_BASE ? dirBytes(new File(lo, "data")) : 0;
                        File ext = new File(new File(new File(card, "extdata"), hi.getName()), lo.getName());
                        if (ext.isDirectory()) {
                            it.extDir = ext;
                            it.extBytes = dirBytes(ext);
                        }
                        out.add(it);
                    }
                }
            }
        }
        return out;
    }

    /** 按低位 title id 分组，本体的名字优先，其次已装记录。 */
    static List<Group> groups(Context ctx) {
        Map<String, Group> map = new LinkedHashMap<>();
        for (Item it : scan(ctx)) {
            String key = it.titleId.substring(8);
            Group g = map.get(key);
            if (g == null) {
                g = new Group();
                g.key = key;
                map.put(key, g);
            }
            g.items.add(it);
        }
        for (Group g : map.values()) {
            g.items.sort((a, b) -> Integer.compare(a.kind, b.kind));
            g.name = displayName(ctx, g);
        }
        return new ArrayList<>(map.values());
    }

    /** 名字来源：先查已装记录（本体 content 路径最可靠），再退到 title id。 */
    static String displayName(Context ctx, Group g) {
        for (RomStore.TitleRecord t : RomStore.installedTitles(ctx)) {
            long tid = t.titleId;
            String full = String.format("%08x%08x", (int) (tid >> 32), (int) tid);
            if (full.endsWith(g.key) && (full.startsWith("00040000") || full.startsWith("0004000e")
                    || full.startsWith("0004008c"))) {
                if (full.startsWith("00040000")) return tidy(t.name);
            }
        }
        for (RomStore.TitleRecord t : RomStore.installedTitles(ctx)) {
            long tid = t.titleId;
            String full = String.format("%08x%08x", (int) (tid >> 32), (int) tid);
            if (full.endsWith(g.key)) return tidy(t.name);
        }
        return "未登记 · " + g.key;
    }

    private static String tidy(String s) {
        if (s == null) return "未登记";
        String t = s.trim().replaceAll("\\s+", " ");
        int dot = t.lastIndexOf('.');
        if (dot > 0 && t.length() - dot <= 5) t = t.substring(0, dot);
        return t;
    }

    /** 删某一项：withSave=false 只删 content（保留存档），true 连 data + extdata 一起删。 */
    static long delete(Context ctx, Item item, boolean withSave) {
        if (item == null || item.dir == null) return 0;
        long freed = 0;
        File content = new File(item.dir, "content");
        freed += dirBytes(content);
        wipe(content);
        if (withSave) {
            File data = new File(item.dir, "data");
            freed += dirBytes(data);
            wipe(data);
            if (item.extDir != null) {
                freed += dirBytes(item.extDir);
                wipe(item.extDir);
            }
        }
        // 本体删掉 content 后如果整个目录空了，把它清走，别留空壳
        File[] left = item.dir.listFiles();
        if (left != null && left.length == 0) wipe(item.dir);
        return freed;
    }

    /** 统计某款「还能释放多少」：删本体+更新+DLC 时不含存档。 */
    static long releaseOf(Group g, boolean withSave) {
        long n = 0;
        for (Item i : g.items) {
            n += i.contentBytes;
            if (withSave) n += i.saveBytes + i.extBytes;
        }
        return n;
    }

    private static void wipe(File f) {
        if (f == null || !f.exists()) return;
        if (f.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            return;
        }
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) wipe(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /** 可用空间（应用私有目录所在分区）。 */
    static long freeBytes(Context ctx) {
        File f = ctx.getExternalFilesDir(null);
        if (f == null) f = ctx.getFilesDir();
        return f != null ? f.getUsableSpace() : 0;
    }
}
