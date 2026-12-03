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
    private Bitmap topBitmap = Bitmap.createBitmap(SCREEN_W, SCREEN_H, Bitmap.Config.ARGB_8888);
    private Bitmap bottomBitmap = Bitmap.createBitmap(SCREEN_W, SCREEN_H, Bitmap.Config.ARGB_8888);
    /** 0.1.92：GL 渲染器下屏尺寸随内部倍率变（256×192 × N），软渲染恒为 256×192 */
    private int fw = SCREEN_W, fh = SCREEN_H;

    private boolean ready;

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
        return CheatStore.load(CheatStore.dirOf(dir), romKey);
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

    public boolean loadRom(String path) {
        if (!ensureLibrary()) return false;
        romKey = keyOf(path);
        nativeSetSaveDir(saveDirPath);
        nativeSetQuality(ndsQuality);
        ready = nativeInit(path);
        if (ready) {
            nativeSetSpeed(turbo);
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
        ready = nativeInitFd(fd, size, name);
        if (ready) {
            nativeSetSpeed(turbo);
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

    public boolean isReady() {
        return ready;
    }

    /** 跑一帧，跑完上下屏位图都可用；返回帧序号，失败为 -1。 */
    public synchronized int stepFrame() {
        if (!ready) return -1;
        // 0.1.92：GL 渲染器能按倍率出图（2x = 512×384）。尺寸变了要先把
        // 像素数组和 Bitmap 一起扩容，否则 native 侧会因为长度不够直接返回 -1（画面卡住）。
        syncFrameSize();
        int frame = nativeRunFrame(topPixels, bottomPixels);
        if (frame < 0) return -1;
        lastFrame = frame;
        topBitmap.setPixels(topPixels, 0, fw, 0, 0, fw, fh);
        bottomBitmap.setPixels(bottomPixels, 0, fw, 0, 0, fw, fh);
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
        topBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bottomBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    }

    /** 这块内核对外暴露的屏幕源 id（M1 起按 D-09 描述符统一） */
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
        return Bitmap.createBitmap("nds.bottom".equals(sid) ? bottomPixels : topPixels,
                fw, fh, Bitmap.Config.ARGB_8888);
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
        int x = (int) (nx * (SCREEN_W - 1));
        int y = (int) (ny * (SCREEN_H - 1));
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

    private native String nativeLastError();

    private native boolean nativeInit(String romPath);

    private native boolean nativeInitFd(int fd, long size, String name);

    /** 返回帧序号，失败为 -1。 */
    private native int nativeRunFrame(int[] top, int[] bottom);

    /** 0.1.92：GL 渲染器下当前帧的屏尺寸（软渲染恒为 256×192）。 */
    private native int nativeFrameWidth();
    private native int nativeFrameHeight();

    /** 内部渲染倍率（1~4），载入前设置；GL 渲染器下才真的影响出图尺寸。 */
    private native void nativeSetQuality(int scale);

    /** 0.1.114：加速倍率（1=原速，2/3=一次 tick 推进多帧）。 */
    private static native void nativeSetSpeed(int speed);

    // ---- 0.1.114 工具 ----
    /** 金手指：names[i] 与 codes[i] 一一对应，只传启用项；空数组等于全关。 */
    private native void nativeSetCheats(String[] names, String[] codes);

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
