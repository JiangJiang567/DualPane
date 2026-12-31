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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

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
    private static final String KEY_SHOW_EXTRAS = "show_3ds_extras";
    private static final String JSON_NAME = "library.json";
    private static final int SCAN_MAX_DEPTH = 4;
    /** 超过这个大小不算 CRC（NDS/3DS 动辄几百 MB~几 GB，逐字节扫会卡死） */
    private static final long CRC_LIMIT = 16L * 1024 * 1024;

    private final Context app;
    private final LinkedHashMap<String, RomEntry> map = new LinkedHashMap<>();
    private String rootPath;
    private boolean lastScanHadAllFiles;
    /**
     * 【F1】本次扫描 root() 是否因缺全盘权限回落到了应用专属目录。
     * 回落时扫描面根本不完整，后面标 missing 就是纯误导。
     */
    private boolean lastRootFallback;
    /**
     * 【F1】本次扫描里 listFiles() 返回 null 的目录（目录在、但列不出来）。
     * 典型成因：重装后 uid 变了，而 /sdcard/DualPane 的属主还是旧 uid。
     */
    private final java.util.List<String> unreadableDirs = new java.util.ArrayList<>();
    private long lastScanAt;
    private int lastScanFiles;
    /**
     * 扫描取消标志。NDS 是 CPU 软渲染 + 60Hz 时钟推进，任何后台 CPU/IO 都会先伤到它，
     * 所以进游戏前必须能把扫描立刻掐掉，别让哈希和遍历跟帧节拍抢核。
     */
    private volatile boolean cancelRequested;

    /**
     * 【0.1.326 / #278】「轻扫」：内核还留在内存里（存在上次进度会话）时，用户主动点「扫描」，
     * 就跳过 CRC、只按「名字 + 大小」算 romId，免得读盘和 60Hz 帧时钟抢核。
     * 内核没载入时是 false，行为与以前完全一致。
     */
    private volatile boolean lightScan;

    void setLightScan(boolean v) {
        lightScan = v;
    }

    /**
     * 【0.1.304】被 .cue 压掉的 .bin/.img 路径。
     * 这些文件不是「不见了」，是「故意不入库」，所以不能走 missing 保留那条路，
     * 否则库里会一直挂着一条永远点不开的假条目。
     */
    private final java.util.Set<String> suppressedPaths = new java.util.HashSet<>();
    /** 同 suppressedPaths，但针对 SAF 条目（uri 条目没有 path）。 */
    private final java.util.Set<String> suppressedUris = new java.util.HashSet<>();

    /**
     * 【1.0.10】3DS .cia 里被判成补丁（0004000E）/ DLC（0004008C）/ 系统标题的条目。
     *
     * 不进主列表（它们不是能直接启动的游戏），但**不是删除**：库底部的
     * 「已隐藏 N 个补丁 / DLC」点开还能看到、还能点（里面仍有「直接运行试试」）。
     */
    private final java.util.List<RomEntry> hiddenExtras = new java.util.ArrayList<>();
    /** 本次扫描的「显示补丁 / DLC」开关快照。 */
    private boolean showExtrasNow;

    /** 「显示补丁与 DLC」开关：默认关 = 库里只列可运行的本体。 */
    static boolean show3dsExtras(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_SHOW_EXTRAS, false);
    }

    static void setShow3dsExtras(Context c, boolean on) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_SHOW_EXTRAS, on).apply();
    }

    /** 供 UI 取快照：扫描在后台线程写，别把内部 list 直接交出去（会踩并发修改）。 */
    java.util.List<RomEntry> hiddenExtras() {
        synchronized (hiddenExtras) {
            return new java.util.ArrayList<>(hiddenExtras);
        }
    }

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

    /** 【F1】本次扫描是不是退回了应用专属目录（=没有全盘权限、也没手动指定根）。 */
    boolean rootFallback() {
        return lastRootFallback;
    }

    /** 【F1】本次扫描里读不到的目录（最多留 20 条给 UI 提示用）。 */
    java.util.List<String> unreadableDirs() {
        return unreadableDirs;
    }

    /**
     * 【F1】上次扫描时的权限状态跟现在不一样了？
     * 用户去系统页授权完回来，库必须自己重扫一遍，否则还是会显示老结果。
     */
    boolean permChangedSinceScan() {
        return lastScanAt > 0 && hasAllFiles() != lastScanHadAllFiles;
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
        // T6-3：顺手清一次过期回收站（>7 天），随时扫随时清，不靠定时任务
        try {
            purgeTrash();
        } catch (Throwable ignored) {
        }
        LinkedHashMap<String, RomEntry> next = new LinkedHashMap<>();
        suppressedPaths.clear();
        suppressedUris.clear();
        synchronized (hiddenExtras) {
            hiddenExtras.clear();
        }
        // 开关一次扫描只读一次：扫描里每个 .cia 都去读 prefs 没必要
        showExtrasNow = show3dsExtras(app);
        lastScanHadAllFiles = hasAllFiles();
        // 【F1】没指定根 + 没权限 → root() 必然回落应用目录，这一趟扫描看不到 /sdcard/DualPane
        lastRootFallback = (rootPath == null || rootPath.isEmpty()) && !lastScanHadAllFiles;
        unreadableDirs.clear();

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
                int ek = extraKindOf(r);
                if (ek > 0) {
                    r.titleKind = ek;
                    if (!showExtrasNow) {
                        synchronized (hiddenExtras) {
                            hiddenExtras.add(r);
                        }
                        suppressedUris.add(r.uri);
                        continue;
                    }
                }
                next.put(r.key(), r);
            }
        }

        // 4) 【0.1.250-e10】装成标题的 3DS 游戏：源 .cia 可能已经被删（选「装完删源」），
        // 但虚拟 SD 卡上的 title content 还在，库里必须还能看见、还能点进去。
        // e11：先清历史脏记录（同一款两条 / 名字是 00000000.app），再按 title id 去重。
        try { RomStore.pruneTitleRecords(context); } catch (Throwable ignored) { }
        java.util.Set<Long> seenBase = new java.util.HashSet<>();
        for (RomStore.TitleRecord t : RomStore.installedTitles(context)) {
            if (cancelRequested) return -1;
            // 只有本体（00040000 段）才当一款游戏；更新包 / DLC 归「存储管理」管，
            // 否则装完补丁库里就多出一行「ACC_amiibo+1.0…」还抢主页「上次」。
            long hi = (t.titleId >>> 32) & 0xFFFFFFFFL;
            if (hi != 0x00040000L) {
                // 顺手清掉历史遗留的"更新包/DLC 也算上次"记录（0.1.250-e11 修）
                try { RomStore.removeTitleInstallByTitleId(context, t.titleId); } catch (Throwable ignored) { }
                continue;
            }
            if (!seenBase.add(t.titleId)) continue;
            // 【1.0.10】装好的 content 已经不在了（清过缓存 / 装坏了）：这行进库只会是一句
            // 「文件不见了」，点开什么都做不了。不进库，记录留给 pruneTitleRecords 收。
            if (t.contentPath == null || !new File(t.contentPath).isFile()) continue;
            RomEntry r = new RomEntry();
            r.path = t.contentPath;
            r.name = t.name;
            r.size = t.size;
            r.system = SystemDef.MODE_3DS;
            r.romId = fallbackId(r.name, r.size);
            next.put(r.key(), r);
        }

        // 【1.0.6】已装成标题的源 .cia 不再单独占一行：装完库里一款一行。
        // 源包还在的话，已装那行会标「源包 XXX 可删」，删除入口在存储管理。
        // 顺手记进 suppressedPaths，免得下一段把它当成「上次有这次没有」标成文件不见了。
        java.util.Map<String, Boolean> installedKeys = new java.util.HashMap<>();
        for (RomStore.TitleRecord t : RomStore.installedTitles(context)) {
            if (t.name != null) installedKeys.put(t.name + "|" + t.size, Boolean.TRUE);
        }
        java.util.Iterator<RomEntry> hidden = next.values().iterator();
        while (hidden.hasNext()) {
            RomEntry e = hidden.next();
            if (e.path == null || isTitlePath(e.path)) continue;
            if (!SystemDef.MODE_3DS.equals(e.system)) continue;
            if (installedKeys.containsKey(e.name + "|" + e.size)) {
                suppressedPaths.add(e.path);
                hidden.remove();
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
            if (old.path != null && suppressedPaths.contains(old.path)) continue; // 被 .cue 接管，直接丢
            if (old.uri != null && suppressedUris.contains(old.uri)) continue;    // 被补丁/DLC 过滤，直接丢
            // 【1.0.10】3DS .cia 源包丢了就直接丢条目：它只是安装介质，装好的那份在
            // 「已装标题」那行走；没装的，文件都不在了留着也点不开，只会变成一条「文件不见了」。
            if (SystemDef.MODE_3DS.equals(old.system) && old.name != null
                    && old.name.toLowerCase(Locale.ROOT).endsWith(".cia")) {
                continue;
            }
            // 【F1】这一趟没扫到真正的受管根（缺权限回落了应用目录），
            // "上次有这次没有"是假象：条目原样留着、不标 missing，授权后重扫自愈。
            if (lastRootFallback) {
                next.put(old.key(), old);
                continue;
            }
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

    /**
     * 【1.0.10】3DS .cia 是不是补丁 / DLC / 系统标题（返回 RomStore.titleKind 的 1/2/3）。
     *
     * 只判 .cia：补丁包只有 cia 形态，.3ds/.cci 本身是完整镜像，对它们做判定纯属增加误伤面。
     * 解析失败、拿不到 title id、或用户之前试过确实能跑 → 返回 0（放行）。
     */
    private int extraKindOf(RomEntry e) {
        if (e == null || !SystemDef.MODE_3DS.equals(e.system)) return 0;
        String n = e.name == null ? "" : e.name.toLowerCase(Locale.ROOT);
        if (!n.endsWith(".cia")) return 0;
        long tid = 0;
        try {
            if (e.path != null) tid = RomStore.titleIdFromCia(new File(e.path));
            else if (e.uri != null) tid = RomStore.titleIdFromCiaUri(app, Uri.parse(e.uri));
        } catch (Throwable ignored) {
            return 0;   // 读不动就当不认识，绝不吞条目
        }
        if (tid == 0) return 0;
        e.titleId = tid;
        int kind = RomStore.titleKind(tid);
        if (kind == 0) return 0;
        if (RomStore.isRunnableTitle(app, tid)) return 0;   // 用户试过能跑，别再藏
        return kind;
    }

    private void walk(File dir, LinkedHashMap<String, RomEntry> out, int depth) {
        if (depth > SCAN_MAX_DEPTH || dir == null || cancelRequested) return;

        File[] kids = dir.listFiles();
        if (kids == null) {
            // 【F1】目录存在却列不出来（属主不是当前 uid / FUSE 拒绝）。
            // 这跟"目录不存在"是两码事，记下来让上层能明说，不能再静默当空目录。
            if (unreadableDirs.size() < 20) unreadableDirs.add(dir.getAbsolutePath());
            return;
        }
        // 【0.1.304】PS1 的 .bin/.img 和 .cue 是一对：库里只留 .cue。
        // 不这样做，同一款游戏会多出一条 .bin 假条目，点开必然失败。
        java.util.Set<String> cueBases = new java.util.HashSet<>();
        for (File k : kids) {
            if (k == null || !k.isFile()) continue;
            String n = k.getName().toLowerCase(Locale.ROOT);
            if (n.endsWith(".cue")) cueBases.add(n.substring(0, n.length() - 4));
        }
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
            String lower = f.getName().toLowerCase(Locale.ROOT);
            if ((lower.endsWith(".bin") || lower.endsWith(".img"))
                    && cueBases.contains(lower.substring(0, lower.length() - 4))) {
                suppressedPaths.add(f.getAbsolutePath());
                continue;
            }
            SystemDef d = SystemDef.detect(f.getName());
            if (d == null) continue;
            RomEntry e = new RomEntry();
            e.path = f.getAbsolutePath();
            e.name = f.getName();
            e.size = f.length();
            e.mtime = f.lastModified();
            e.system = d.id;
            // 【1.0.10】3DS 的补丁 / DLC 源包不进主列表：判据是 CIA 自己的 title id。
            // 拿不到 title id（解析不动 / 不是 .cia）一律放行，宁可多显示一个也不吞条目。
            int extraKind = extraKindOf(e);
            if (extraKind > 0) {
                e.titleKind = extraKind;
                if (!showExtrasNow) {
                    synchronized (hiddenExtras) {
                        hiddenExtras.add(e);
                    }
                    suppressedPaths.add(e.path);   // 别让下一轮把它当「文件不见了」
                    continue;
                }
            }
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
        // 【0.1.326 / #278】轻扫档：内核还在内存里，别为了算 id 去读盘
        if (lightScan) return fallbackId(e.name, e.size);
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
            out.put(d, dedupeByRomId(list));
        }
        return out;
    }

    /**
     * 【0.1.168】库列表里同一份内容只出一行。
     *
     * 以前同一份 ROM 有几份物理副本（外部 `DualPane/roms/…` + 导入时的 `files/roms/…` + 旧残留）
     * 就在库里排几行，只靠行尾「重复 ×N」提示 —— 用户眼里就是「列表越用越长、18 款变成一堆重复」。
     * 现在只显示首选那份（内部安装 > 没丢 > 最近玩过），其余副本还在 map 里，
     * 由「清理重复副本」逐组列出来删。
     */
    private List<RomEntry> dedupeByRomId(List<RomEntry> list) {
        Set<String> seen = new HashSet<>();
        List<RomEntry> out = new ArrayList<>();
        List<RomEntry> ordered = new ArrayList<>(list);
        ordered.sort((a, b) -> {
            // 【e10-hotfix】「找得到」优先于「装在内部」。
            // 以前内部副本排最前，源文件删掉后那行只剩「（文件不见了）」，
            // 而真正能用的「已装成标题」反而被藏到后面 —— 用户看到的就是一条点不了的破行。
            if (a.missing != b.missing) return a.missing ? 1 : -1;
            boolean ia = isInstalled(a), ib = isInstalled(b);
            if (ia != ib) return ia ? -1 : 1;
            if (a.lastPlayed != b.lastPlayed) return Long.compare(b.lastPlayed, a.lastPlayed);
            return 0;
        });
        for (RomEntry e : ordered) {
            String id = e.romId == null ? "" : e.romId;
            if (!id.isEmpty() && !seen.add(id)) continue;
            out.add(e);
        }
        return out;
    }

    /** 内部安装目录（files/roms）。3DS 走「装进内部、外部源文件可删」的路子。 */
    File installedDir() {
        File d = app.getExternalFilesDir("roms");
        return d != null ? d : new File(app.getFilesDir(), "roms");
    }

    boolean isInstalledPath(String path) {
        if (path == null) return false;
        return path.startsWith(installedDir().getAbsolutePath() + "/");
    }

    /** 【e10】虚拟 SD 卡上「装成标题」的 content（`.../title/<hi8>/<lo8>/content/*.app`）。 */
    boolean isTitlePath(String path) {
        if (path == null) return false;
        return path.endsWith(".app") && path.contains("/title/");
    }

    boolean isInstalled(RomEntry e) {
        return e != null && (isInstalledPath(e.path) || isTitlePath(e.path));
    }

    /** 同内容（romId 相同）且不止一份的分组；清理重复副本用。 */
    List<List<RomEntry>> duplicateGroups() {
        LinkedHashMap<String, List<RomEntry>> g = new LinkedHashMap<>();
        for (RomEntry e : map.values()) {
            if (e.romId == null || e.romId.isEmpty()) continue;
            g.computeIfAbsent(e.romId, k -> new ArrayList<>()).add(e);
        }
        List<List<RomEntry>> out = new ArrayList<>();
        for (List<RomEntry> l : g.values()) if (l.size() > 1) out.add(l);
        return out;
    }

    int total() {
        return map.size();
    }

    /**
     * 【0.1.263】把几条记录从库里抹掉（文件已经不在、或刚由别的通路删掉了）。
     * 只按对象身份匹配，不会误删同 romId 的另一份；抹完立刻落盘。
     */
    void forget(java.util.Collection<RomEntry> entries) {
        if (entries == null || entries.isEmpty()) return;
        java.util.Set<RomEntry> dead =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<RomEntry, Boolean>());
        dead.addAll(entries);
        map.values().removeIf(dead::contains);
        save();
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
            if (d != null && d.playable() && !e.missing) n++;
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
                // 【0.1.263】JSON 里的 null / 空串都归一成 null：否则会造出 path="" 的条目，
                // new File("").isFile() 恒 false，清理重复副本时被静默跳过（曾表现为「已删除 0 份」）。
                e.path = o.isNull("path") ? null : o.optString("path", null);
                if (e.path != null && e.path.isEmpty()) e.path = null;
                e.uri = o.isNull("uri") ? null : o.optString("uri", null);
                if (e.uri != null && e.uri.isEmpty()) e.uri = null;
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

    // ---------------- T6-2 归位（移动） ----------------

    /** 一条归位动作：把 from 搬到 roms/<system>/ 下的 to；skip 非空表示不搬（带原因）。 */
    static final class MoveOp {
        RomEntry entry;
        String from;
        String to;
        String name;
        String system;
        String skip;
    }

    /**
     * 生成归位计划（纯只读，不动物件）。
     * 边界：只动受管根内的文件、只同卷（SD 卡/别处一律拒绝）、目标同名冲突不覆盖。
     */
    List<MoveOp> movePlan() {
        List<MoveOp> ops = new ArrayList<>();
        File romsRoot = new File(root(), "roms");
        String rootPath = root().getAbsolutePath();
        for (RomEntry e : map.values()) {
            if (e.path == null || e.missing) continue;
            SystemDef d = e.def();
            if (d == null) continue;
            File src = new File(e.path);
            if (!src.isFile() || src.length() <= 0) continue;
            File wantDir = new File(romsRoot, d.id);
            File parent = src.getParentFile();
            if (parent != null && parent.getAbsolutePath().equals(wantDir.getAbsolutePath())) continue;

            MoveOp op = new MoveOp();
            op.entry = e;
            op.from = src.getAbsolutePath();
            op.to = new File(wantDir, src.getName()).getAbsolutePath();
            op.name = src.getName();
            op.system = d.id;
            // 受管根以内，或历史的「应用专属 files/roms」都算自家地盘
            File legacy = app.getExternalFilesDir("roms");
            boolean underLegacy = legacy != null
                    && op.from.startsWith(legacy.getAbsolutePath() + File.separator);
            if (!op.from.startsWith(rootPath + File.separator) && !underLegacy) {
                op.skip = "不在受管根内";
            } else if (new File(op.to).exists()) {
                op.skip = "目标已有同名文件";
            } else if (!sameVolume(src, wantDir)) {
                op.skip = "跨卷（SD 卡/别的存储）";
            }
            ops.add(op);
        }
        return ops;
    }

    private static String volumeOf(File f) {
        try {
            String p = f.getCanonicalPath();
            String[] parts = p.split("/");
            if (parts.length >= 3 && "storage".equals(parts[1])) return parts[2];
            if (p.startsWith("/sdcard")) return "emulated";
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static boolean sameVolume(File a, File b) {
        File dir = b;
        while (dir != null && !dir.exists()) dir = dir.getParentFile();
        if (dir == null) return false;
        String va = volumeOf(a);
        String vb = volumeOf(dir);
        return !va.isEmpty() && va.equals(vb);
    }

    /** 执行归位：返回 {moved, failed, skipped}，并写一份 move 日志（可撤销）。 */
    int[] applyMoves(List<MoveOp> ops) {
        int moved = 0, failed = 0, skipped = 0;
        File logDir = new File(app.getFilesDir(), "moves");
        //noinspection ResultOfMethodCallIgnored
        logDir.mkdirs();
        File log = new File(logDir, "move-" + System.currentTimeMillis() + ".jsonl");
        StringBuilder sb = new StringBuilder();
        for (MoveOp op : ops) {
            if (op.skip != null) {
                skipped++;
                sb.append("{\"skip\":\"").append(esc(op.skip)).append("\",\"from\":\"")
                        .append(esc(op.from)).append("\"}\n");
                continue;
            }
            File src = new File(op.from);
            File dst = new File(op.to);
            File dir = dst.getParentFile();
            boolean ok = src.isFile() && dir != null
                    && (dir.isDirectory() || dir.mkdirs()) && src.renameTo(dst);
            if (ok) {
                moved++;
                if (op.entry != null) {
                    op.entry.path = op.to;
                    op.entry.name = dst.getName();
                    op.entry.mtime = dst.lastModified();
                }
            } else {
                failed++;
            }
            sb.append("{\"from\":\"").append(esc(op.from)).append("\",\"to\":\"")
                    .append(esc(op.to)).append("\",\"ok\":").append(ok).append("}\n");
        }
        try (FileOutputStream out = new FileOutputStream(log)) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
        if (moved > 0) save();
        return new int[]{moved, failed, skipped};
    }

    /** 最近一份归位日志（没有则 null）。 */
    File lastMoveLog() {
        File dir = new File(app.getFilesDir(), "moves");
        File[] kids = dir.listFiles();
        if (kids == null) return null;
        File best = null;
        for (File f : kids) {
            if (f == null || !f.isFile() || !f.getName().startsWith("move-")) continue;
            if (best == null || f.getName().compareTo(best.getName()) > 0) best = f;
        }
        return best;
    }

    /** 撤销最近一次归位：按日志倒序把文件搬回去。返回 {restored, failed}。 */
    int[] undoLastMove() {
        File log = lastMoveLog();
        if (log == null) return new int[]{0, 0};
        int restored = 0, failed = 0;
        try {
            String text = new String(readAll(log), StandardCharsets.UTF_8);
            String[] lines = text.split("\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i].trim();
                if (line.isEmpty() || line.contains("\"skip\"")) continue;
                String from = field(line, "from");
                String to = field(line, "to");
                if (from == null || to == null) continue;
                File dst = new File(from);
                File src = new File(to);
                if (!src.isFile()) continue;
                File dir = dst.getParentFile();
                if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) {
                    failed++;
                    continue;
                }
                if (src.renameTo(dst)) {
                    restored++;
                    RomEntry e = byPath(to);
                    if (e != null) e.path = from;
                } else {
                    failed++;
                }
            }
        } catch (Throwable t) {
            failed++;
        }
        if (restored > 0) save();
        // 日志改名，避免重复撤销
        //noinspection ResultOfMethodCallIgnored
        log.renameTo(new File(log.getParentFile(), log.getName() + ".undone"));
        return new int[]{restored, failed};
    }

    private RomEntry byPath(String path) {
        if (path == null) return null;
        for (RomEntry e : map.values()) {
            if (path.equals(e.path)) return e;
        }
        return null;
    }

    private static byte[] readAll(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 8L * 1024 * 1024)];
            int n = 0, r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            byte[] out = new byte[n];
            System.arraycopy(buf, 0, out, 0, n);
            return out;
        } catch (Throwable t) {
            return new byte[0];
        }
    }

    /** 从一行简单 JSON 里取字符串字段（只用于自己写的 move 日志）。 */
    private static String field(String line, String key) {
        String tag = "\"" + key + "\":\"";
        int at = line.indexOf(tag);
        if (at < 0) return null;
        int from = at + tag.length();
        int to = line.indexOf('"', from);
        if (to < 0) return null;
        return line.substring(from, to);
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    // ---------------- T6-3 回收站 ----------------

    /** 保留 7 天；到期在打开回收站或下次扫描时清掉并留日志。 */
    static final long TRASH_KEEP_MS = 7L * 24 * 60 * 60 * 1000;

    /** 回收站里的一条。 */
    static final class TrashItem {
        long at;
        long size;
        String name;
        String from;        // 原绝对路径，还原用
        String stored;      // trash/items/ 下的相对名
        String system;
    }

    private File trashDir() {
        return new File(new File(root(), "trash"), "items");
    }

    private File trashManifest() {
        return new File(new File(root(), "trash"), "index.jsonl");
    }

    private List<TrashItem> readTrashManifest() {
        List<TrashItem> out = new ArrayList<>();
        File mf = trashManifest();
        if (!mf.isFile()) return out;
        try {
            String text = new String(readAll(mf), StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                line = line.trim();
                if (line.isEmpty() || !line.startsWith("{")) continue;
                TrashItem it = new TrashItem();
                it.at = numOf(line, "at");
                it.size = numOf(line, "size");
                it.name = field(line, "name");
                it.from = field(line, "from");
                it.stored = field(line, "stored");
                it.system = field(line, "sys");
                if (it.stored == null || it.from == null) continue;
                out.add(it);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static long numOf(String line, String key) {
        String tag = "\"" + key + "\":";
        int at = line.indexOf(tag);
        if (at < 0) return 0;
        int from = at + tag.length();
        int i = from;
        while (i < line.length() && (Character.isDigit(line.charAt(i)) || line.charAt(i) == '-')) i++;
        try {
            return Long.parseLong(line.substring(from, i));
        } catch (Throwable t) {
            return 0;
        }
    }

    private void appendTrashManifest(String line) {
        try {
            File dir = new File(root(), "trash");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(trashManifest(), true)) {
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        }
    }

    /** 删除 = 搬进 trash/items/，返回是否成功。SAF 条目（没有真实路径）不支持。 */
    boolean trash(RomEntry e) {
        if (e == null || e.path == null) return false;
        File src = new File(e.path);
        if (!src.isFile()) return false;
        File dir = trashDir();
        if (!dir.isDirectory() && !dir.mkdirs()) return false;
        String stored = System.currentTimeMillis() + "-" + src.getName();
        File dst = new File(dir, stored);
        if (!src.renameTo(dst)) return false;
        long now = System.currentTimeMillis();
        appendTrashManifest("{\"at\":" + now + ",\"size\":" + dst.length()
                + ",\"name\":\"" + esc(src.getName()) + "\",\"from\":\"" + esc(e.path)
                + "\",\"stored\":\"" + esc(stored) + "\",\"sys\":\"" + esc(e.system) + "\"}");
        map.values().remove(e);
        save();
        return true;
    }

    /** 回收站清单（只列文件还在的）。 */
    List<TrashItem> trashItems() {
        List<TrashItem> out = new ArrayList<>();
        for (TrashItem it : readTrashManifest()) {
            File f = new File(trashDir(), it.stored);
            if (f.isFile() && f.length() > 0) out.add(it);
        }
        out.sort((a, b) -> Long.compare(b.at, a.at));
        return out;
    }

    /** 从回收站还原：原路径被占就失败（不覆盖别人的文件）。 */
    boolean restore(TrashItem it) {
        if (it == null) return false;
        File src = new File(trashDir(), it.stored);
        if (!src.isFile()) return false;
        File dst = new File(it.from);
        if (dst.exists()) return false;
        File dir = dst.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return false;
        if (!src.renameTo(dst)) return false;
        rewriteTrashManifestWithout(it.stored);
        return true;
    }

    private void rewriteTrashManifestWithout(String stored) {
        List<TrashItem> list = readTrashManifest();
        StringBuilder sb = new StringBuilder();
        for (TrashItem it : list) {
            if (stored.equals(it.stored)) continue;
            sb.append("{\"at\":").append(it.at).append(",\"size\":").append(it.size)
                    .append(",\"name\":\"").append(esc(it.name)).append("\",\"from\":\"")
                    .append(esc(it.from)).append("\",\"stored\":\"").append(esc(it.stored))
                    .append("\",\"sys\":\"").append(esc(it.system)).append("\"}\n");
        }
        try (FileOutputStream out = new FileOutputStream(trashManifest())) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    /**
     * 到期清理：超过 7 天的直接删，留一行日志（files/trash-purge.log）。
     * 返回 {deleted, kept}。
     */
    int[] purgeTrash() {
        long now = System.currentTimeMillis();
        int deleted = 0, kept = 0;
        List<TrashItem> list = readTrashManifest();
        StringBuilder log = new StringBuilder();
        StringBuilder keep = new StringBuilder();
        for (TrashItem it : list) {
            if (now - it.at <= TRASH_KEEP_MS) {
                kept++;
                keep.append("{\"at\":").append(it.at).append(",\"size\":").append(it.size)
                        .append(",\"name\":\"").append(esc(it.name)).append("\",\"from\":\"")
                        .append(esc(it.from)).append("\",\"stored\":\"").append(esc(it.stored))
                        .append("\",\"sys\":\"").append(esc(it.system)).append("\"}\n");
                continue;
            }
            File f = new File(trashDir(), it.stored);
            boolean ok = f.isFile() ? f.delete() : true;
            deleted++;
            log.append(now).append('\t').append(ok ? "purged" : "purge-failed")
                    .append('\t').append(it.name).append('\t').append(it.from).append('\n');
        }
        try (FileOutputStream out = new FileOutputStream(trashManifest())) {
            out.write(keep.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
        if (log.length() > 0) {
            try (FileOutputStream out = new FileOutputStream(
                    new File(app.getFilesDir(), "trash-purge.log"), true)) {
                out.write(log.toString().getBytes(StandardCharsets.UTF_8));
            } catch (Throwable ignored) {
            }
        }
        return new int[]{deleted, kept};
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
