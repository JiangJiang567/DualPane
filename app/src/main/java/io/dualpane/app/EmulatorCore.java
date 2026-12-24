package io.dualpane.app;

import android.graphics.Bitmap;

/**
 * M0 的 melonDS 桥接层：软渲染，直接拿 256×192 的上下屏像素。
 * 这一步验证「内核能跑 + 双屏都能出帧 + 触摸能回传」，性能优化（JIT/GL）排到 M1。
 *
 * 从 M2 起实现 {@link CoreSource}，与 Azahar(3DS) 后端共用一条推流/输入链路。
 */
public final class EmulatorCore implements CoreSource {

    /**
     * 内核库同样是延迟加载：static 块会在启动时 dlopen，库出问题就整机闪退、
     * 什么也留不下。改成载入 ROM 时才加载，失败只返回错误。
     */
    private static boolean libReady;
    private static String libError = "";
    private static String saveDirPath = "";

    static synchronized boolean ensureLibrary() {
        if (libReady) return true;
        if (!libError.isEmpty()) return false;
        try {
            System.loadLibrary("dualpane");
            libReady = true;
            return true;
        } catch (Throwable e) {
            libError = e.getClass().getSimpleName() + "：" + e.getMessage();
            CrashLog.note("load-libdualpane", e);
            return false;
        }
    }

    static String libraryError() {
        return libError;
    }

    /** 内核给的中文失败原因（解析失败 / 内存不足 / 读盘失败…），没有就返回空串。 */
    public String lastError() {
        if (!ensureLibrary()) return libraryError();
        try {
            String s = nativeLastError();
            return s == null ? "" : s;
        } catch (Throwable e) {
            return "";
        }
    }

    public static final int SCREEN_W = 256;
    public static final int SCREEN_H = 192;

    private int[] topPixels = new int[SCREEN_W * SCREEN_H];
    private int[] bottomPixels = new int[SCREEN_W * SCREEN_H];
    /** 翻正后的输出缓冲：只在 stepFrame 线程写，界面/推流只读，避免原地翻造成撕裂 */
    private int[] topOut = new int[SCREEN_W * SCREEN_H];
    private int[] bottomOut = new int[SCREEN_W * SCREEN_H];
    private Bitmap topBitmap = Bitmap.createBitmap(SCREEN_W, SCREEN_H, Bitmap.Config.ARGB_8888);
    private Bitmap bottomBitmap = Bitmap.createBitmap(SCREEN_W, SCREEN_H, Bitmap.Config.ARGB_8888);
    /** 0.1.92：GL 渲染器下屏尺寸随内部倍率变（256×192 × N），软渲染恒为 256×192 */
    private int fw = SCREEN_W, fh = SCREEN_H;

    private boolean ready;

    /**
     * 0.1.111-fix3：NDS 帧源上下颠倒的全局修正。
     * 放在像素层而不是显示层：主机的 ScreenView 和副屏网页都读这两块 Bitmap，
     * 在这里翻一次，两边同时正过来，不用每块屏各点一次「上下翻转」。
     * 由 dp_pref 的 ndsflipv 控制，默认开（这台机器实测 glReadPixels 读出的行序是倒的）。
     */
    private static volatile boolean frameFlipV = true;

    public static void setFrameFlipV(boolean v) {
        frameFlipV = v;
    }

    public static boolean frameFlipV() {
        return frameFlipV;
    }

    /** 【0.1.178】最近一次真正下发给内核的触摸像素坐标（诊断用，0.1.177 的坐标尺只显示了显示层坐标） */
    public static volatile int lastTouchKx = -1;
    public static volatile int lastTouchKy = -1;

    /** 最近一次 stepFrame 的帧序号，界面用来判断「到底有没有在跑帧」 */
    private volatile int lastFrame = -1;

    @Override
    public int frameIndex() {
        return lastFrame;
    }

    /** 存档目录，载入 ROM 前设好；ROM 名会拼成 <名>.sav 放这里。 */
    public static void setSaveDir(String dir) {
        // 只记下来，不在这里触发 dlopen：载入 ROM 时才真正加载内核库
        saveDirPath = dir == null ? "" : dir;
    }

    /** 0.1.114：加速倍率（1=原速）。0.1 版只在帧循环里生效，不改画质。 */
    private volatile int turbo = 1;
    /** 0.1.114：金手指/存档的文件名用。ROM 名去掉扩展名，够稳定也够可读。 */
    private String romKey = "";

    @Override
    public String romKey() {
        return romKey;
    }

    private static String keyOf(String nameOrPath) {
        if (nameOrPath == null || nameOrPath.isEmpty()) return "";
        String s = nameOrPath.replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) s = s.substring(slash + 1);
        int dot = s.lastIndexOf('.');
        if (dot > 0) s = s.substring(0, dot);
        // 文件名里可能有空格/中文，落盘没问题，但别让它变成路径
        return s.replace('/', '_').replace(':', '_');
    }

    private java.io.File saveDirFile() {
        return saveDirPath == null || saveDirPath.isEmpty() ? null : new java.io.File(saveDirPath);
    }

    @Override
    public java.util.List<CheatEntry> loadCheats() {
        java.io.File dir = saveDirFile();
        if (dir == null) return new java.util.ArrayList<>();
        java.util.List<CheatEntry> list = CheatStore.load(CheatStore.dirOf(dir), romKey);
        // 【0.1.267】每次取列表顺手扫一遍用户投放目录：放了文件就能用，不用记「点一下导入」。
        // 文本文件几十 KB，解析在毫秒级；usrcheat.dat 走内核自己的索引，只解这游戏那一段。
        importCheats(list);
        return list;
    }

    @Override
    public int importCheats() {
        java.util.List<CheatEntry> list = new java.util.ArrayList<>(
                CheatStore.load(CheatStore.dirOf(saveDirFile()), romKey));
        return importCheats(list);
    }

    /** 把投放目录里的文件并进本机库；库有变化就回写 json。返回新导入多少条。 */
    private int importCheats(java.util.List<CheatEntry> list) {
        java.io.File dir = saveDirFile();
        if (dir == null) return 0;
        int before = list.size();
        try {
            java.util.List<CheatEntry> incoming = CheatImporter.scanNds(romKey, gameCode());
            if (CheatImporter.merge(list, incoming)) {
                CheatStore.save(CheatStore.dirOf(dir), romKey, list);
            }
        } catch (Throwable ignored) {
            // 导入失败就当没有：金手指不能拖垮载入
        }
        return list.size() - before;
    }

    /** 本机卡带头的 4 字符游戏码（'B','K','I','J'），没载入时为空串。 */
    public String gameCode() {
        if (!ready) return "";
        try {
            int v = nativeGameCode();
            if (v == 0) return "";
            char[] c = {
                    (char) (v & 0xFF), (char) ((v >> 8) & 0xFF),
                    (char) ((v >> 16) & 0xFF), (char) ((v >> 24) & 0xFF)
            };
            for (char ch : c) if (ch < 0x20 || ch > 0x7E) return "";
            return new String(c);
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    public void applyCheats(java.util.List<CheatEntry> list) {
        java.io.File dir = saveDirFile();
        if (dir != null) CheatStore.save(CheatStore.dirOf(dir), romKey, list);
        if (!ensureLibrary()) return;
        int n = 0;
        for (CheatEntry e : list) if (e.enabled && e.lineCount() > 0) n++;
        String[] names = new String[n];
        String[] codes = new String[n];
        int i = 0;
        for (CheatEntry e : list) {
            if (!e.enabled || e.lineCount() == 0) continue;
            names[i] = e.name;
            codes[i] = e.code;
            i++;
        }
        nativeSetCheats(names, codes);
    }

    @Override
    public int readMem(int addr, int width) {
        if (!ready) return 0;
        return nativeReadMem(addr, width);
    }

    @Override
    public boolean writeMem(int addr, int width, int value) {
        return ready && nativeWriteMem(addr, width, value);
    }

    // ---- 0.1.115 内存扫描 ----

    @Override
    public int scanFirstExact(int value, int width) {
        return ready ? nativeScanFirstExact(value, width) : 0;
    }

    @Override
    public int scanNextExact(int value) {
        return ready ? nativeScanNextExact(value) : 0;
    }

    @Override
    public int scanFirstUnknown(int width) {
        return ready ? nativeScanFirstUnknown(width) : 0;
    }

    @Override
    public int scanFilter(int op) {
        return ready ? nativeScanFilter(op) : 0;
    }

    @Override
    public int scanCount() {
        return ready ? nativeScanCount() : 0;
    }

    @Override
    public int[] scanResults(int offset, int limit) {
        if (!ready) return new int[0];
        int[] r = nativeScanResults(offset, limit);
        return r == null ? new int[0] : r;
    }

    @Override
    public void scanReset() {
        if (ready) nativeScanReset();
    }

    @Override
    public void setFrozen(int[] addrs, int[] values, int[] widths) {
        if (ready) nativeSetFrozen(addrs, values, widths);
    }

    @Override
    public boolean saveState(String path) {
        return ready && nativeSaveState(path);
    }

    /** 【0.1.250-e2】退出前急停：冻结帧推进后存档，避免整帧被冻住 800ms。 */
    @Override
    public void holdFrames(boolean on) {
        if (ready) nativeHoldFrames(on);
    }

    @Override
    public boolean loadState(String path) {
        return ready && nativeLoadState(path);
    }

    @Override
    public java.io.File statesDir() {
        java.io.File dir = saveDirFile();
        if (dir == null) return null;
        java.io.File states = new java.io.File(dir, "states");
        if (!states.exists()) {
            //noinspection ResultOfMethodCallIgnored
            states.mkdirs();
        }
        return states;
    }

    @Override
    public void setSpeed(int speed) {
        turbo = Math.max(1, Math.min(4, speed));
        if (ensureLibrary()) {
            try {
                nativeSetSpeed(turbo);
            } catch (Throwable ignored) {
                // 库还没就绪/老 so 没有这个符号时静默退回原速，不能让加速拖垮正常载入
            }
        }
    }

    @Override
    public int speed() {
        return turbo;
    }

    /** 探测加速符号是否存在：老 so 会抛 UnsatisfiedLinkError，就判定工具不可用。 */
    private static Boolean toolsOk;

    @Override
    public boolean toolsSupported() {
        Boolean v = toolsOk;
        if (v != null) return v;
        try {
            nativeSetSpeed(turbo);
            v = true;
        } catch (Throwable e) {
            v = false;
        }
        toolsOk = v;
        return v;
    }

    public boolean loadRom(String path) {
        if (!ensureLibrary()) return false;
        romKey = keyOf(path);
        nativeSetSaveDir(saveDirPath);
        nativeSetQuality(ndsQuality);
        try {
            nativeSet3DCompat(nds3DCompat);
        } catch (Throwable ignored) {
        }
        try {
            nativeSetNdsSoft(ndsSoft);
        } catch (Throwable ignored) {
        }
        try {
            nativeSetDepthEqStrict(ndsDepthEqStrict);
        } catch (Throwable ignored) {
        }
        try {
            nativeSetNdsNoFog(ndsNoFog);
            nativeSetNdsNoEdge(ndsNoEdge);
            nativeSetNdsFogDebug(ndsFogDebug);
        } catch (Throwable ignored) {
        }
        ready = nativeInit(path);
        if (ready) {
            try {
                nativeSetSpeed(turbo);
            } catch (Throwable ignored) {
                // 回退版 so 没有加速符号：保持原速，载入照常
            }
            reapplyCheats();
        }
        return ready;
    }

    /** 直接从文件描述符载入：SAF 选中的 ROM 没有真实路径，走 fd 最稳。 */
    public boolean loadRomFd(int fd, long size, String name) {
        if (!ensureLibrary()) return false;
        romKey = keyOf(name);
        nativeSetSaveDir(saveDirPath);
        nativeSetQuality(ndsQuality);
        try {
            nativeSet3DCompat(nds3DCompat);
        } catch (Throwable ignored) {
        }
        try {
            nativeSetNdsSoft(ndsSoft);
        } catch (Throwable ignored) {
        }
        try {
            nativeSetDepthEqStrict(ndsDepthEqStrict);
        } catch (Throwable ignored) {
        }
        try {
            nativeSetNdsNoFog(ndsNoFog);
            nativeSetNdsNoEdge(ndsNoEdge);
            nativeSetNdsFogDebug(ndsFogDebug);
        } catch (Throwable ignored) {
        }
        ready = nativeInitFd(fd, size, name);
        if (ready) {
            try {
                nativeSetSpeed(turbo);
            } catch (Throwable ignored) {
                // 同上：老 so 无此符号
            }
            reapplyCheats();
        }
        return ready;
    }

    /** 重载 ROM 后内核里没有金手指了（AREngine 是内存态），必须重新灌一次。 */
    private void reapplyCheats() {
        try {
            applyCheats(loadCheats());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 0.1.92：NDS 内部渲染倍率（1~4）。只有 GL 渲染器起来时才真的改变出图尺寸
     * （软渲染固定 256×192）；载入前设置，重载 ROM 生效。
     * 0.1.131：默认 2x → 3x（512×384 → 768×576）。2x 放大到 1140px 宽的屏上
     * 还要再插值 2.2 倍，3D 层明显肉；3x 后这一步只剩 1.5 倍。
     */
    private static int ndsQuality = 3;

    public static void setQuality(int q) {
        ndsQuality = Math.max(1, Math.min(4, q));
    }

    public static int quality() {
        return ndsQuality;
    }

    /**
     * 【0.1.175】NDS 3D 兼容渲染开关（按 ROM 生效，载入前设）。
     * 关掉 GL 侧的两个「优化」：高分辨率顶点坐标（HiresCoordinates）与改进多边形切分
     * （BetterPolygons）。部分游戏在这两项打开时会出上屏几何破碎/贴图错位。
     */
    private static boolean nds3DCompat = false;

    public static void set3DCompat(boolean on) {
        nds3DCompat = on;
    }

    public static boolean compat3D() {
        return nds3DCompat;
    }

    /**
     * 【0.1.180】按 ROM 强制 CPU 软渲染（melonDS SoftRenderer，输出恒 256×192）。
     * 只用于画面错误的 A/B 判定：软渲染干净 = 错在我们的 GL 路径；
     * 软渲染同样花 = 错在 3D 核心 / GPU 状态解释层。默认关。
     */
    private static boolean ndsSoft = false;

    public static void setNdsSoft(boolean on) {
        ndsSoft = on;
    }

    public static boolean isNdsSoft() {
        return ndsSoft;
    }

    /**
     * 【0.1.181】深度相等测试：DS 多边形 attr bit14 语义是「深度完全相等才落笔」，
     * 上游 GL 渲染器把它退化成了 LEQUAL，会让天空/背景层盖到画面上
     * （塞尔达两作上屏的浅蓝色块）。开这个开关改用严格 EQUAL 验证。
     */
    private static boolean ndsDepthEqStrict = false;

    public static void setDepthEqStrict(boolean on) {
        ndsDepthEqStrict = on;
    }

    public static boolean depthEqStrict() {
        return ndsDepthEqStrict;
    }

    /**
     * 【0.1.182】关雾效 / 关边缘标记：这两个都是 3D 最后一遍全屏绘制，
     * 塞尔达上屏色块先在这两处做 A/B（雾色本身就是那片浅蓝）。
     */
    private static boolean ndsNoFog = false;
    private static boolean ndsNoEdge = false;
    /** 【0.1.185】雾密度诊断：0=正常，1=把雾密度当灰度铺满屏。 */
    private static int ndsFogDebug = 0;

    public static void setFogDebug(int mode) {
        ndsFogDebug = mode;
    }

    public static void setNoFog(boolean on) {
        ndsNoFog = on;
    }

    public static void setNoEdge(boolean on) {
        ndsNoEdge = on;
    }

    public boolean isReady() {
        return ready;
    }

    /** 跑一帧，跑完上下屏位图都可用；返回帧序号，失败为 -1。 */
    public synchronized int stepFrame() {
        if (!ready) return -1;
        // 0.1.134：和 3DS 侧同一套探针。以前只有 3DS 调 PerfProbe.tick()，
        // 所以 NDS 的帧率角标永远没有样本（overlayText 返回空串 → 角标不显示）。
        PerfProbe.tick();
        final long t0 = System.nanoTime();
        // 0.1.92：GL 渲染器能按倍率出图（2x = 512×384）。尺寸变了要先把
        // 像素数组和 Bitmap 一起扩容，否则 native 侧会因为长度不够直接返回 -1（画面卡住）。
        syncFrameSize();
        int frame = nativeRunFrame(topPixels, bottomPixels);
        if (frame < 0) return -1;
        final long t1 = System.nanoTime();
        // 帧源行序是自下而上的：在这里统一翻正，主机和副屏都吃同一份像素。
        // 翻转写进独立的输出数组，不在原地翻——原地翻会让界面线程读到「半新半旧」
        // 的一帧（上边已翻、下边还没翻），表现为画面上下抖一下。
        int[] srcTop = topPixels;
        int[] srcBottom = bottomPixels;
        if (frameFlipV && fw > 0 && fh > 0) {
            flipCopy(topPixels, topOut, fw, fh);
            flipCopy(bottomPixels, bottomOut, fw, fh);
            srcTop = topOut;
            srcBottom = bottomOut;
        }
        lastFrame = frame;
        topBitmap.setPixels(srcTop, 0, fw, 0, 0, fw, fh);
        bottomBitmap.setPixels(srcBottom, 0, fw, 0, 0, fw, fh);
        final long t2 = System.nanoTime();
        PerfProbe.add(PerfProbe.CH_CORE, (t1 - t0) / 1000L);
        PerfProbe.add(PerfProbe.CH_COPY, (t2 - t1) / 1000L);
        PerfProbe.maybeReport();
        return frame;
    }

    private void syncFrameSize() {
        int w = nativeFrameWidth();
        int h = nativeFrameHeight();
        if (w <= 0 || h <= 0 || (w == fw && h == fh)) return;
        fw = w;
        fh = h;
        topPixels = new int[w * h];
        bottomPixels = new int[w * h];
        topOut = new int[w * h];
        bottomOut = new int[w * h];
        topBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bottomBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    }

    /**
     * 上下翻行到独立缓冲：逐行 arraycopy，倒序拷。
     * 比逐像素交换快，也不会动到正在被界面读的源数组。
     */
    private static void flipCopy(int[] src, int[] dst, int w, int h) {
        for (int y = 0; y < h; y++) {
            System.arraycopy(src, (h - 1 - y) * w, dst, y * w, w);
        }
    }


    public String[] sids() {
        return new String[]{"nds.top", "nds.bottom"};
    }

    public int widthOf(String sid) { return fw; }

    public int heightOf(String sid) { return fh; }

    public boolean touchable(String sid) { return "nds.bottom".equals(sid); }

    public Bitmap frame(String sid) {
        return "nds.bottom".equals(sid) ? bottomBitmap : topBitmap;
    }

    /**
     * 独立快照：从像素数组新建一张 Bitmap。
     *
     * 界面不能直接复用 frame() 那张——它在原地改像素，而硬件加速的 Canvas 按
     * bitmap 的 generationId 缓存纹理，原地改不会让缓存失效，界面就永远停在
     * 第一帧（真机上表现为双屏全黑）。新建 Bitmap 才有新的 generationId。
     *
     * 0.1.91 起界面改走 snapshotLive()（复用 + notifyPixelsChanged），这条只留给推流/存图。
     */
    @Override
    public Bitmap snapshot(String sid) {
        boolean bot = "nds.bottom".equals(sid);
        int[] px = frameFlipV ? (bot ? bottomOut : topOut) : (bot ? bottomPixels : topPixels);
        return Bitmap.createBitmap(px, fw, fh, Bitmap.Config.ARGB_8888);
    }

    public Bitmap top() {
        return topBitmap;
    }

    public Bitmap bottom() {
        return bottomBitmap;
    }

    /** 归一化坐标（0~1）打到下屏；NDS 的触摸屏就是下屏。 */
    @Override
    public void touch(String sid, float nx, float ny) {
        touch(nx, ny);
    }

    /** 归一化坐标（0~1）打到下屏；保留旧签名给 MainActivity/调试用。 */
    public void touch(float nx, float ny) {
        if (!ready) return;
        // 【0.1.178】这里原来还有一次 `if (frameFlipV) ny = 1f - ny`。
        // 但从 0.1.111-fix3 起上下翻转已经挪到像素层（见 frameFlipV 的注释），
        // 屏上看到的画面方向与内核坐标系已经一致，再翻一次就成了上下镜像：
        // 用户点下屏的「确定」，游戏收到的是上屏那一行——正是「点不准 / 点了没反应」的真因。
        int x = (int) (nx * (SCREEN_W - 1));
        int y = (int) (ny * (SCREEN_H - 1));
        lastTouchKx = x;
        lastTouchKy = y;
        nativeTouch(x, y);
    }

    /**
     * 按键位掩码，位序与 melonDS 一致：
     * 0 A / 1 B / 2 Select / 3 Start / 4 Right / 5 Left / 6 Up / 7 Down / 8 R / 9 L / 10 X / 11 Y
     */
    public void setKeyMask(int mask) {
        if (ready) nativeKeyMask(mask);
    }

    public void releaseTouch() {
        if (ready) nativeReleaseTouch();
    }

    /** 读 SPU 输出（交错立体声），返回帧数。 */
    public int readAudio(short[] out, int maxFrames) {
        return ready ? nativeReadAudio(out, maxFrames) : 0;
    }

    public synchronized void release() {
        if (ready) nativeStop();
        ready = false;
    }

    private static native void nativeSetSaveDir(String dir);

    /** 0.1.143：查内核兼容表（ROMList）。返回 {命中, 表里ROM大小, SaveMemType}。 */
    private static native int[] nativeLookupRom(String gameCode);

    /** 0.1.143：强制存档类型（-1 = 按表），必须在 nativeInit/nativeInitFd 之前设。 */
    private static native void nativeSetSaveOverride(int type);

    /** 0.1.143：头校验不过也继续载入（汉化/魔改 ROM 用）。 */
    private static native void nativeSetForceLoad(boolean on);

    /** 查表；老 so 没有这个符号时返回空表，不影响载入。 */
    static int[] lookupRom(String gameCode) {
        try {
            return nativeLookupRom(gameCode == null ? "" : gameCode);
        } catch (Throwable t) {
            return new int[]{0, 0, 0};
        }
    }

    static void setSaveOverride(int type) {
        try {
            nativeSetSaveOverride(type);
        } catch (Throwable ignored) {
        }
    }

    static void setForceLoad(boolean on) {
        try {
            nativeSetForceLoad(on);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 【0.1.154】NDS 兼容模式：关掉 ARM9/ARM11 的 JIT，改用解释器。
     * 偶见「载入后一条指令都不推进、PC 卡在入口」的黑屏是 JIT 编译块的问题，
     * 关掉 JIT 能跑通（代价是明显变慢）。必须在 nativeInit/nativeInitFd 之前设。
     */
    static void setJit(boolean on) {
        try {
            nativeSetJit(on);
        } catch (Throwable ignored) {
        }
    }

    private static native void nativeSetJit(boolean on);

    /** 【0.1.155】内核是否在跑。供自动续档后自检：载入完还是 false 说明这一档没救，别当成功。 */
    boolean isKernelRunning() {
        try {
            return nativeIsRunning();
        } catch (Throwable t) {
            return false;
        }
    }

    private native boolean nativeIsRunning();

    /**
     * 【0.1.160】立刻让内核抓一份 CPU 现场（PC / IRQ / ARM7 停机状态）写进阶段日志。
     * 单帧超过 800ms 时调用：此时帧号不一定撞上常规采样点，强制落一份，卡死现场才不会漏。
     */
    static void probeNow() {
        try {
            nativeProbeNow();
        } catch (Throwable ignored) {
        }
    }

    private static native void nativeProbeNow();

    /**
     * 【0.1.187】往 native-stage.txt 追加一行（布局自检等 Java 侧现场）。
     * 老 so 上没有这个符号，包一层 try/catch，别让日志功能把游戏拖崩。
     */
    static void stageNote(String line) {
        if (line == null || line.isEmpty()) return;
        // 【1.0.8】复古内核（Snes9x / Genesis Plus GX / mGBA / FCEUmm / PCSX）跑的时候
        // libdualpane 根本没载，调下去 ART 会打一行
        // "No implementation found for ...nativeStageNote" 的 E 日志（虽然被 catch 住
        // 不崩），每换一次布局刷一行，现场很吵。库没就绪就直接跳过。
        if (!libReady) return;
        try {
            nativeStageNote(line);
        } catch (Throwable ignored) {
        }
    }

    private static native void nativeStageNote(String line);

    private native String nativeLastError();

    private native boolean nativeInit(String romPath);

    private native boolean nativeInitFd(int fd, long size, String name);

    /** 返回帧序号，失败为 -1。 */
    private native int nativeRunFrame(int[] top, int[] bottom);
    /** 【0.1.250-e2】帧推进急停（true=停，false=恢复）：退出前先停再存档。 */
    private native void nativeHoldFrames(boolean on);
    /** 0.1.92：GL 渲染器下当前帧的屏尺寸（软渲染恒为 256×192）。 */
    private native int nativeFrameWidth();
    private native int nativeFrameHeight();

    /** 内部渲染倍率（1~4），载入前设置；GL 渲染器下才真的影响出图尺寸。 */
    private native void nativeSetQuality(int scale);

    /** 【0.1.175】3D 兼容渲染（关 HiresCoordinates / BetterPolygons），载入前设，重载生效。 */
    private native void nativeSet3DCompat(boolean on);
    private native void nativeSetNdsSoft(boolean on);
    private native void nativeSetDepthEqStrict(boolean on);
    private native void nativeSetNdsNoFog(boolean on);
    private native void nativeSetNdsFogDebug(int mode);
    private native void nativeSetNdsNoEdge(boolean on);

    /** 0.1.114：加速倍率（1=原速，2/3=一次 tick 推进多帧）。 */
    private static native void nativeSetSpeed(int speed);

    // ---- 0.1.114 工具 ----
    /** 金手指：names[i] 与 codes[i] 一一对应，只传启用项；空数组等于全关。 */
    private native void nativeSetCheats(String[] names, String[] codes);

    /**
     * 【0.1.267】R4/AK 金手指库（usrcheat.dat）取当前游戏的那一段。
     * 返回每项一行 `名字\u0001代码(8+8 每行)`；库格式不对或没有这个游戏码时返回 null。
     * 解析走内核的 ARDatabaseDAT，Java 侧不重复实现二进制格式。
     */
    static native String[] nativeCheatDb(String path, int gameCode);

    /** 【0.1.267】卡带头里的游戏码（内存序 u32，'B','K','I','J' → 0x4A494B42）。 */
    private native int nativeGameCode();

    /** 内存读写（ARM9 总线），width = 1/2/4。 */
    private native int nativeReadMem(int addr, int width);

    private native boolean nativeWriteMem(int addr, int width, int value);

    // ---- 0.1.115 内存扫描（CE 风格） ----
    private native int nativeScanFirstExact(int value, int width);

    private native int nativeScanNextExact(int value);

    private native int nativeScanFirstUnknown(int width);

    /** op: 0=已改变 1=变大 2=变小 3=未变。 */
    private native int nativeScanFilter(int op);

    private native int nativeScanCount();

    private native int[] nativeScanResults(int offset, int limit);

    private native void nativeScanReset();

    private native void nativeSetFrozen(int[] addrs, int[] values, int[] widths);

    /** 即时存档（melonDS Savestate 流）。 */
    private native boolean nativeSaveState(String path);

    private native boolean nativeLoadState(String path);

    private native void nativeTouch(int x, int y);

    private native void nativeReleaseTouch();

    private native void nativeKeyMask(int mask);

    private native int nativeReadAudio(short[] out, int maxFrames);

    private native void nativeStop();
}
