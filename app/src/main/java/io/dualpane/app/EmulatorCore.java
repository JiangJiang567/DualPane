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

    public boolean loadRom(String path) {
        if (!ensureLibrary()) return false;
        nativeSetSaveDir(saveDirPath);
        nativeSetQuality(ndsQuality);
        ready = nativeInit(path);
        return ready;
    }

    /** 直接从文件描述符载入：SAF 选中的 ROM 没有真实路径，走 fd 最稳。 */
    public boolean loadRomFd(int fd, long size, String name) {
        if (!ensureLibrary()) return false;
        nativeSetSaveDir(saveDirPath);
        nativeSetQuality(ndsQuality);
        ready = nativeInitFd(fd, size, name);
        return ready;
    }

    /**
     * 0.1.92：NDS 内部渲染倍率（1~4）。只有 GL 渲染器起来时才真的改变出图尺寸
     * （软渲染固定 256×192）；载入前设置，重载 ROM 生效。
     */
    private static int ndsQuality = 2;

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
        // 显示层翻正过（frameFlipV），触摸坐标要跟着翻回去，否则点上面点到下面。
        if (frameFlipV) ny = 1f - ny;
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

    private native void nativeTouch(int x, int y);

    private native void nativeReleaseTouch();

    private native void nativeKeyMask(int mask);

    private native int nativeReadAudio(short[] out, int maxFrames);

    private native void nativeStop();
}
