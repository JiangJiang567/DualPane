package io.dualpane.app;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.util.ArrayList;
import java.util.List;

/**
 * ROM 的存放与选择记录：
 * - 单个 ROM 用 SAF 选文件，Uri 持久化；
 * - 也可以选一个目录，下次启动直接列出目录里的 .nds/.dsi 让用户挑。
 * 一切都走 SAF，不需要存储权限，也不用把 ROM 拷进应用目录。
 */
final class RomStore {

    private static final String PREFS = "dualpane_rom";
    private static final String KEY_ROM = "rom_uri";
    private static final String KEY_TREE = "tree_uri";
    private static final String KEY_NAME = "rom_name";
    /** 从 files/roms 载入时记的绝对路径（和 SAF 的 rom_uri 二选一） */
    private static final String KEY_FILE = "rom_file";
    /** 【0.1.191】上一次安装 CIA 时选中的那个文件：只用来当下次选择器的起始位置 */
    private static final String KEY_CIA_LAST = "cia_last_uri";

    private RomStore() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static void saveRom(Context context, Uri uri, String name) {
        prefs(context).edit().putString(KEY_ROM, uri.toString())
                .putString(KEY_NAME, name).remove(KEY_FILE).apply();
    }

    /** 记一条「从本地 roms 目录载入」的 ROM：没有 SAF uri，只存绝对路径。 */
    static void saveLocalRom(Context context, java.io.File file) {
        saveLocalRom(context, file, null);
    }

    /**
     * 【0.1.250-e11】同上，但显示名单独给：装成标题的点进去时文件是
     * .../title/<hi>/<lo>/content/00000000.app，直接拿文件名会把主页「上次」
     * 变成「00000000.app」，所以由调用方传游戏名。
     */
    static void saveLocalRom(Context context, java.io.File file, String displayName) {
        if (file == null) return;
        String name = (displayName == null || displayName.isEmpty()) ? file.getName() : displayName;
        prefs(context).edit().putString(KEY_FILE, file.getAbsolutePath())
                .putString(KEY_NAME, name).remove(KEY_ROM).apply();
    }

    /** 【0.1.273】清掉「上次 ROM」：补丁/DLC 不该占这个位置（主页会顶着「继续：ACC…」误导）。 */
    static void clearRom(Context context) {
        prefs(context).edit().remove(KEY_ROM).remove(KEY_FILE).remove(KEY_NAME).apply();
    }

    /** 上次载入的是本地文件时返回它（文件被删掉就返回 null）。 */
    static java.io.File romFile(Context context) {        String path = prefs(context).getString(KEY_FILE, null);
        if (path == null) return null;
        java.io.File f = new java.io.File(path);
        return f.exists() ? f : null;
    }

    static Uri rom(Context context) {
        String value = prefs(context).getString(KEY_ROM, null);
        return value == null ? null : Uri.parse(value);
    }

    static String romName(Context context) {
        return prefs(context).getString(KEY_NAME, "");
    }

    static void saveTree(Context context, Uri uri) {
        prefs(context).edit().putString(KEY_TREE, uri.toString()).apply();
    }

    static Uri tree(Context context) {
        String value = prefs(context).getString(KEY_TREE, null);
        return value == null ? null : Uri.parse(value);
    }

    /**
     * 【0.1.191】安装 CIA 时的「上次用过的位置」。
     * 存的不是目录，而是上次选中的那个 .cia 的 document uri —— SAF 没有稳定接口从文件反推
     * 父目录，而系统文件选择器拿到 document uri 时会落在它所在的文件夹，效果等同「记住目录」。
     * 只保留最近一条：用户换到别处装了，就以新的为准。
     */
    static void saveCiaLast(Context context, Uri uri) {
        if (uri == null) return;
        prefs(context).edit().putString(KEY_CIA_LAST, uri.toString()).apply();
    }

    static Uri ciaLast(Context context) {
        String value = prefs(context).getString(KEY_CIA_LAST, null);
        return value == null ? null : Uri.parse(value);
    }

    /** 3DS 系 ROM 后缀判断（放在这里是为了「列目录」时不触发原生库加载）。 */
    static boolean is3dsName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase();
        return lower.endsWith(".3ds") || lower.endsWith(".cci") || lower.endsWith(".cxi")
                || lower.endsWith(".app") || lower.endsWith(".cia") || lower.endsWith(".3dsx");
    }

    // ===== 0.1.250-e10：3DS「装成标题」记录 =====
    //
    // 装到虚拟 SD 卡之后，源文件可以删掉，游戏本体只剩 title/<hi8>/<lo8>/content/xxxx.app。
    // 这条记录把「用户看到的名字」和「装好的 content 路径」对上，下次点同一款就不用再拷/装。

    private static final String KEY_3DS_TITLES = "3ds_titles";

    /** 一条「已装成标题」的记录。 */
    static final class TitleRecord {
        final String name;        // 显示名（通常就是 .cia 原名）
        final long size;          // 源文件大小，用来判断是不是同一份
        final long titleId;
        final String contentPath; // 装好的 <title>/content/xxxx.app
        TitleRecord(String name, long size, long titleId, String contentPath) {
            this.name = name; this.size = size; this.titleId = titleId; this.contentPath = contentPath;
        }
    }

    private static final char RS = '\u001f';

    static void saveTitleInstall(Context context, String name, long size, long titleId,
                                 String contentPath) {
        if (name == null || contentPath == null || contentPath.isEmpty()) return;
        List<TitleRecord> list = installedTitles(context);
        list.removeIf(t -> t.name != null && t.name.equals(name));
        // 【e11】同一款只留一条：以前装跟装更新包/重装会按不同名字各记一条，
        // 库里就出现「同名游戏两条」，主页「上次」也可能指到旧名字。
        if (titleId != 0) list.removeIf(t -> t.titleId == titleId);
        list.add(new TitleRecord(name, size, titleId, contentPath));
        StringBuilder sb = new StringBuilder();
        for (TitleRecord t : list) {
            sb.append(t.name).append(RS).append(t.size).append(RS)
                    .append(t.titleId).append(RS).append(t.contentPath).append('\n');
        }
        prefs(context).edit().putString(KEY_3DS_TITLES, sb.toString()).apply();
    }

    static void removeTitleInstall(Context context, String name) {        List<TitleRecord> list = installedTitles(context);
        list.removeIf(t -> t.name != null && t.name.equals(name));
        StringBuilder sb = new StringBuilder();
        for (TitleRecord t : list) {
            sb.append(t.name).append(RS).append(t.size).append(RS)
                    .append(t.titleId).append(RS).append(t.contentPath).append('\n');
        }
        prefs(context).edit().putString(KEY_3DS_TITLES, sb.toString()).apply();
    }

    /** 【e11】按 title id 删记录：存储管理删掉装好的标题后，库里的那行也要跟着消失。 */
    static void removeTitleInstallByTitleId(Context context, long titleId) {
        List<TitleRecord> list = installedTitles(context);
        list.removeIf(t -> t.titleId == titleId);
        StringBuilder sb = new StringBuilder();
        for (TitleRecord t : list) {
            sb.append(t.name).append(RS).append(t.size).append(RS)
                    .append(t.titleId).append(RS).append(t.contentPath).append('\n');
        }
        prefs(context).edit().putString(KEY_3DS_TITLES, sb.toString()).apply();
    }

    /** 名字看着就是 content 文件名（00000000.app）时算「脏记录」。 */
    private static boolean bogusTitleName(String name) {
        if (name == null) return true;
        String n = name.trim().toLowerCase(java.util.Locale.ROOT);
        return n.endsWith(".app") || n.isEmpty();
    }

    /**
     * 【0.1.250-e11】清历史脏记录：
     * 1) 同一个 title id 既有游戏名、又有 content 文件名，删掉后者的那条；
     * 2) 主页「上次」如果记的正是 content 文件名，跟着换成游戏名。
     */
    static void pruneTitleRecords(Context context) {
        List<TitleRecord> list = installedTitles(context);
        if (list.isEmpty()) return;
        List<TitleRecord> keep = new ArrayList<>();
        for (TitleRecord t : list) {
            if (bogusTitleName(t.name)) {
                boolean better = false;
                for (TitleRecord o : list) {
                    if (o != t && o.titleId == t.titleId && !bogusTitleName(o.name)) { better = true; break; }
                }
                if (better) continue;
            }
            keep.add(t);
        }
        StringBuilder sb = new StringBuilder();
        for (TitleRecord t : keep) {
            sb.append(t.name).append(RS).append(t.size).append(RS)
                    .append(t.titleId).append(RS).append(t.contentPath).append('\n');
        }
        prefs(context).edit().putString(KEY_3DS_TITLES, sb.toString()).apply();

        String lastFile = prefs(context).getString(KEY_FILE, null);
        String lastName = prefs(context).getString(KEY_NAME, "");
        if (lastFile != null && bogusTitleName(lastName)) {
            for (TitleRecord t : keep) {
                if (lastFile.equals(t.contentPath) && !bogusTitleName(t.name)) {
                    prefs(context).edit().putString(KEY_NAME, t.name).apply();
                    break;
                }
            }
        }
    }

    /** 全部已装标题（content 文件不在的会被过滤掉）。 */
    static List<TitleRecord> installedTitles(Context context) {        List<TitleRecord> out = new ArrayList<>();
        String raw = prefs(context).getString(KEY_3DS_TITLES, "");
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\n")) {
            if (line.isEmpty()) continue;
            String[] p = line.split(String.valueOf(RS));
            if (p.length < 4) continue;
            try {
                long size = Long.parseLong(p[1]);
                long tid = Long.parseLong(p[2]);
                String path = p[3];
                if (path.isEmpty() || !new java.io.File(path).isFile()) continue;
                out.add(new TitleRecord(p[0], size, tid, path));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 按「名字 + 源大小」找已装标题的 content 路径；没装过返回 null。 */
    static String installedContentFor(Context context, String name, long size) {
        for (TitleRecord t : installedTitles(context)) {
            if (t.name == null || !t.name.equals(name)) continue;
            if (size > 0 && t.size > 0 && t.size != size) continue;
            return t.contentPath;
        }
        return null;
    }

    /** 【0.1.272】给 boot-trace 用的记录摘要：排查「更新包没被识别」时才看。 */
    static String debugRecords(Context context) {
        StringBuilder sb = new StringBuilder();
        for (TitleRecord t : installedTitles(context)) {
            if (sb.length() > 0) sb.append(" ; ");
            sb.append(t.name).append('|').append(t.size).append('|')
                    .append(String.format(java.util.Locale.ROOT, "%016X", t.titleId));
        }
        return sb.toString();
    }

    /** 【0.1.272】按「名字 + 源大小」取已装标题的 title id；没装过返回 0。 */
    static long titleIdFor(Context context, String name, long size) {
        for (TitleRecord t : installedTitles(context)) {
            if (t.name == null || !t.name.equals(name)) continue;
            if (size > 0 && t.size > 0 && t.size != size) continue;
            return t.titleId;
        }
        return 0L;
    }

    // ---- 源安装包记录 ----
    // 与 TitleRecord 分开放：后者只登记本体，而更新包 / DLC 装完也要能「删源包」。
    // 键是 title id，值是安装时那份源文件的真实路径、大小、文件名。

    private static final String KEY_3DS_SOURCES = "3ds_sources";

    static final class SourceRec {
        final long titleId;
        final String path;
        final long size;
        final String name;
        SourceRec(long titleId, String path, long size, String name) {
            this.titleId = titleId; this.path = path; this.size = size; this.name = name;
        }
    }

    /** 记一条源安装包。拿不到可读路径（content:// 拷了 cache）就不记。 */
    static void saveSource(Context context, long titleId, String path, long size, String name) {
        if (path == null || path.isEmpty() || titleId == 0) return;
        List<SourceRec> list = allSources(context);
        list.removeIf(r -> r.titleId == titleId);
        list.add(new SourceRec(titleId, path, size, name == null ? "" : name));
        StringBuilder sb = new StringBuilder();
        for (SourceRec r : list) {
            sb.append(r.titleId).append(RS).append(r.path).append(RS)
                    .append(r.size).append(RS).append(r.name).append('\n');
        }
        prefs(context).edit().putString(KEY_3DS_SOURCES, sb.toString()).apply();
    }

    /** 某 title 的源安装包；没记录或源文件已不在都返回 null。 */
    static SourceRec sourceFor(Context context, long titleId) {
        for (SourceRec r : allSources(context)) {
            if (r.titleId != titleId) continue;
            return new java.io.File(r.path).isFile() ? r : null;
        }
        return null;
    }

    static void removeSource(Context context, long titleId) {
        List<SourceRec> list = allSources(context);
        if (!list.removeIf(r -> r.titleId == titleId)) return;
        StringBuilder sb = new StringBuilder();
        for (SourceRec r : list) {
            sb.append(r.titleId).append(RS).append(r.path).append(RS)
                    .append(r.size).append(RS).append(r.name).append('\n');
        }
        prefs(context).edit().putString(KEY_3DS_SOURCES, sb.toString()).apply();
    }

    static List<SourceRec> allSources(Context context) {
        List<SourceRec> out = new ArrayList<>();
        String raw = prefs(context).getString(KEY_3DS_SOURCES, "");
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\n")) {
            if (line.isEmpty()) continue;
            String[] p = line.split(String.valueOf(RS));
            if (p.length < 4) continue;
            try {
                out.add(new SourceRec(Long.parseLong(p[0]), p[1], Long.parseLong(p[2]), p[3]));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /**
     * 【0.1.272】直接从 CIA 文件头读 title id —— 不依赖安装记录。
     *
     * 结构：文件头 0x2020（内含证书链 + 票据）→ TMD → 私有 content → meta。
     * 头部字段：0x00 header_size，0x08 cert_size，0x0C ticket_size；
     * TMD 里 title id 在 0x1DC（大端 8 字节）。只读 20 字节，不进内存。
     *
     * 为什么要这么判：补丁（0004000E…）装过之后，RomStore 里那条记录可能
     * 因为改名、或装的时候走的是别的路子而缺失（真机实测：动森补丁已装在
     * 虚拟 SD 卡里，记录里却只有本体）。这时只能信文件自己。
     */
    static long titleIdFromCia(java.io.File f) {
        if (f == null || !f.isFile() || f.length() < 0x3000) return 0L;
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            byte[] h = new byte[16];
            raf.seek(0);
            raf.readFully(h);
            // 【0.1.272】CIA 头这三项是小端，别按大端读（读错会把 header 读成 0x20200000）
            long headerSize = le32(h, 0);
            long certSize = le32(h, 8);
            long ticketSize = le32(h, 12);
            long tmd = headerSize + certSize + ticketSize;
            if (headerSize <= 0 || headerSize > 0x4000 || tmd + 0x1E4 > f.length()) return 0L;
            byte[] tid = new byte[8];
            raf.seek(tmd + 0x1DC);
            raf.readFully(tid);
            long v = be32(tid, 0) & 0xFFFFFFFFL;      // TMD 里的 title id 是大端
            v = (v << 32) | (be32(tid, 4) & 0xFFFFFFFFL);
            return v;
        } catch (Exception e) {
            return 0L;
        }
    }

    /** 同上，但源是 SAF 的 content Uri（用户从文件管理器选进来的那种）。 */
    static long titleIdFromCiaUri(Context context, android.net.Uri uri) {
        if (context == null || uri == null) return 0L;
        try (java.io.InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) return 0L;
            byte[] h = new byte[16];
            int n = 0;
            while (n < 16) {
                int r = in.read(h, n, 16 - n);
                if (r <= 0) return 0L;
                n += r;
            }
            long headerSize = le32(h, 0);
            long certSize = le32(h, 8);
            long ticketSize = le32(h, 12);
            long tmd = headerSize + certSize + ticketSize;
            if (headerSize <= 0 || headerSize > 0x4000) return 0L;
            // InputStream 只能顺序跳：票据+证书就是这几千字节，直接把 tmd+0x1DC 之前的读完扔掉。
            long need = tmd + 0x1DC - 16;
            while (need > 0) {
                long s = in.skip(need);
                if (s <= 0) {
                    if (in.read() < 0) return 0L;   // skip 不支持时逐字节退让
                    s = 1;
                }
                need -= s;
            }
            byte[] tid = new byte[8];
            int m = 0;
            while (m < 8) {
                int r = in.read(tid, m, 8 - m);
                if (r <= 0) return 0L;
                m += r;
            }
            long v = be32(tid, 0) & 0xFFFFFFFFL;
            return (v << 32) | (be32(tid, 4) & 0xFFFFFFFFL);
        } catch (Exception e) {
            return 0L;
        }
    }

    // ---- 3DS 标题类型与「试过能跑」白名单 ----

    /**
     * title id 高位分类：0 = 本体或未知（放行）、1 = 更新包、2 = 追加内容（DLC）、3 = 系统标题。
     *
     * 判据只有一个：CIA 的 TMD 里那个 8 字节 title id。文件名、目录名都不算数——
     * 汉化整合包常把本体内容重新打成 0004000E / 0004008C 的 id，光看名字必然误判。
     */
    static int titleKind(long tid) {
        if (tid == 0) return 0;
        int hi = (int) (tid >>> 32);
        if (hi == 0x00040000) return 0;
        if (hi == 0x0004000E) return 1;
        if (hi == 0x0004008C) return 2;
        return 3;
    }

    private static final String KEY_3DS_RUNNABLE = "3ds_runnable";

    /**
     * 白名单：表头判成补丁/DLC，但用户点「直接运行试试」确实载入成功过的那种。
     *
     * 这是「宁可放过」的兜底：静态判据永远猜不到汉化组怎么打包，
     * 真跑起来一次就永久回到游戏列表，比任何启发式都硬。
     */
    static boolean isRunnableTitle(Context context, long tid) {
        if (context == null || tid == 0) return false;
        return prefs(context).getStringSet(KEY_3DS_RUNNABLE, java.util.Collections.emptySet())
                .contains(String.format(java.util.Locale.ROOT, "%016x", tid));
    }

    static void markRunnableTitle(Context context, long tid) {
        if (context == null || tid == 0) return;
        java.util.Set<String> cur = new java.util.HashSet<>(
                prefs(context).getStringSet(KEY_3DS_RUNNABLE, java.util.Collections.emptySet()));
        if (!cur.add(String.format(java.util.Locale.ROOT, "%016x", tid))) return;
        prefs(context).edit().putStringSet(KEY_3DS_RUNNABLE, cur).apply();
    }

    private static long be32(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 24) | ((b[off + 1] & 0xFFL) << 16)
                | ((b[off + 2] & 0xFFL) << 8) | (b[off + 3] & 0xFFL);
    }

    private static long le32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    /**
     * 【0.1.272】虚拟 SD 卡里按 title id 反查「已经装上了吗」，返回 content 下的 .app 路径。
     *
     * 存在的意义：安装记录会丢（补丁那条就丢过），但目录不会骗人。
     * 非本体（补丁/DLC）提示「已装好、不用再点安装」全靠这个。
     */
    static String installedContentByTitleId(Context context, long tid) {
        if (context == null || tid == 0) return null;
        java.io.File files = context.getExternalFilesDir(null);
        java.io.File base = files != null ? files : context.getFilesDir();
        java.io.File root = new java.io.File(base, "saves/sdmc/Nintendo 3DS");
        String hi = String.format(java.util.Locale.ROOT, "%08x", tid >>> 32);
        String lo = String.format(java.util.Locale.ROOT, "%08x", tid & 0xFFFFFFFFL);
        java.io.File[] systems = root.listFiles();
        if (systems == null) return null;
        for (java.io.File sys : systems) {
            java.io.File[] cards = sys.listFiles();
            if (cards == null) continue;
            for (java.io.File card : cards) {
                java.io.File content = new java.io.File(
                        new java.io.File(new java.io.File(new java.io.File(card, "title"), hi), lo), "content");
                if (!content.isDirectory()) continue;
                java.io.File[] apps = content.listFiles();
                if (apps != null) {
                    for (java.io.File a : apps) {
                        if (a.isFile() && a.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".app")) {
                            return a.getAbsolutePath();
                        }
                    }
                }
                return content.getAbsolutePath();   // 目录在但没 .app：也算“装过”
            }
        }
        return null;
    }

    /** content 路径 → 用户看到的名字（从库里点进装好的标题时用）。 */
    static String displayNameForContent(Context context, String contentPath) {
        if (contentPath == null) return null;
        for (TitleRecord t : installedTitles(context)) {
            if (contentPath.equals(t.contentPath)) return t.name;
        }
        return null;
    }

    static final class Entry {
        final Uri uri;             // SAF 文档 uri；来自本地 roms 目录时为 null
        final java.io.File file;   // 本地 roms 目录里的文件；来自 SAF 时为 null
        final String name;
        final long size;
        Entry(Uri uri, String name, long size) { this(uri, null, name, size); }
        Entry(Uri uri, java.io.File file, String name, long size) {
            this.uri = uri;
            this.file = file;
            this.name = name;
            this.size = size;
        }
    }

    /** 列出用户选定目录下可直接运行的 ROM（不进子目录，先做一层）。 */
    static List<Entry> listRoms(Context context, Uri treeUri) {
        List<Entry> out = new ArrayList<>();
        if (treeUri != null) {
            String docId = null;
            try {
                docId = DocumentsContract.getTreeDocumentId(treeUri);
            } catch (Exception ignored) {
            }
            if (docId != null) {
                out = queryChildren(context, treeUri,
                        DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId));
                if (out.isEmpty()) {
                    // 有些定制 provider（ColorOS 的 externalstorage）对 children URI 返回空结果集，
                    // 但直接查 tree URI 本身能列出子项。
                    List<Entry> alt = queryChildren(context, treeUri, treeUri);
                    if (!alt.isEmpty()) out = alt;
                }
                if (out.isEmpty()) {
                    // 最后再试不带 tree 前缀的老式 children URI。
                    List<Entry> alt = queryChildren(context, treeUri,
                            DocumentsContract.buildChildDocumentsUri(treeUri.getAuthority(), docId));
                    if (!alt.isEmpty()) out = alt;
                }
            }
        }
        // 再并上应用自己的 roms 目录（files/roms）：这条走 File API，完全不依赖 SAF。
        // Android 16 上有时候 SAF 的 children 查询会返回空结果集（文件明明在，OPPO 的
        // 文件管理器也看得到），留一条确定能列出来的通路，ROM 放这儿就一定能在库里看到。
        java.io.File local = context.getExternalFilesDir("roms");
        if (local != null && local.isDirectory()) {
            java.io.File[] fs = local.listFiles();
            if (fs != null) {
                java.util.Arrays.sort(fs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
                for (java.io.File f : fs) {
                    if (f == null || !f.isFile()) continue;
                    String n = f.getName();
                    if (SystemDef.detect(n) == null) continue;
                    boolean dup = false;
                    for (Entry e : out) {
                        if (e.name != null && e.name.equals(n)) { dup = true; break; }
                    }
                    if (!dup) out.add(new Entry(null, f, n, f.length()));
                }
            }
        }
        return out;
    }

    private static List<Entry> queryChildren(Context context, Uri treeUri, Uri children) {
        List<Entry> out = new ArrayList<>();
        ContentResolver cr = context.getContentResolver();
        try (Cursor c = cr.query(children, null, null, null, null)) {
            if (c == null) {
                android.util.Log.w("DPRom", "listRoms cursor=null uri=" + children);
                return out;
            }
            int iId = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
            int iName = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            int iSize = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE);
            int rows = 0;
            while (c.moveToNext()) {
                rows++;
                String id = iId < 0 ? null : c.getString(iId);
                String name = iName < 0 ? null : c.getString(iName);
                long size = iSize < 0 || c.isNull(iSize) ? 0 : c.getLong(iSize);
                if (name == null || id == null) continue;
                if (SystemDef.detect(name) == null) continue;
                out.add(new Entry(DocumentsContract.buildDocumentUriUsingTree(treeUri, id), name, size));
            }
            android.util.Log.d("DPRom", "listRoms rows=" + rows + " matched=" + out.size()
                    + " uri=" + children);
        } catch (Exception e) {
            // 以前这里静默返回空表，界面上就是「0 个可运行 ROM」——看不出是权限没了还是目录没文件。
            android.util.Log.w("DPRom", "listRoms 查询失败 " + children, e);
        }
        return out;
    }
}
