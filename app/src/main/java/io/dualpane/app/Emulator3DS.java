package io.dualpane.app;

import android.graphics.Bitmap;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.io.File;

/**
 * Azahar（3DS）后端：Headless 前端 + 软件渲染取帧。
 * 上屏 400×240、下屏 320×240（下屏可触摸）；音频尚未接（先保证能出帧能分屏）。
 *
 * JNI 由 src/dualpane_agent/jni_3ds.cpp 提供，库文件为 libdualpane3ds.so。
 * Azahar 的 Load() 只认真实路径，所以 ROM 必须先由 Java 侧落到私有目录的普通文件。
 *
 * 屏尺寸不是写死的：个别游戏会切宽屏（800×240），所以每帧都按内核给的尺寸校正缓冲。
 */
public final class Emulator3DS implements CoreSource {

    /**
     * 内核库改成延迟加载：原来放在 static 块里，只要有人碰一下这个类
     * （比如启动时 setSaveDir）就会 dlopen。库一旦有问题，应用在启动阶段直接消失，
     * 连日志都留不下。现在改成第一次载入 ROM 时才加载，失败也只是返回中文原因。
     */
    private static boolean libReady;
    private static String libError = "";

    static synchronized boolean ensureLibrary() {
        if (libReady) return true;
        if (!libError.isEmpty()) return false;
        try {
            System.loadLibrary("dualpane3ds");
            libReady = true;
            return true;
        } catch (Throwable e) {
            libError = e.getClass().getSimpleName() + "：" + e.getMessage();
            CrashLog.note("load-libdualpane3ds", e);
            return false;
        }
    }

    static String libraryError() {
        return libError;
    }

    public static final int TOP_W = 400;
    public static final int TOP_H = 240;
    public static final int BOT_W = 320;
    public static final int BOT_H = 240;

    private Bitmap topBitmap;
    private Bitmap bottomBitmap;
    private ByteBuffer topBuf;
    private ByteBuffer bottomBuf;
    private int topW, topH, botW, botH;

    private final int[] dims = new int[2];

    private static String saveDir = "";
    private volatile boolean ready;
    /** 0.1.96：跑帧期间内核进入致命状态（异常/关机），停下不再空转。 */
    private volatile boolean fatal;
    private int frameCount;

    /** 存档目录，载入 ROM 前设好。 */
    public static void setSaveDir(String dir) {
        saveDir = dir == null ? "" : dir;
    }

    /** 抗锯齿：0 关 / 1 MSAA 2x / 2 MSAA 4x，载入前设。 */
    private static int aa = 0;

    public static void setAA(int level) {
        aa = Math.max(0, Math.min(2, level));
    }

    public static int aa() {
        return aa;
    }

    /** 内部渲染倍率（1~4）：载入前设，生效需要重载 ROM。 */
    private static int quality = 2;

    public static void setQuality(int q) {
        quality = Math.max(1, Math.min(4, q));
    }

    public static int quality() {
        return quality;
    }

    /**
     * 0.1.90 纹理采样：0 = 双三次（倍率>1 时默认，3D 贴图柔和），
     * 1 = 最近邻（菜单/对话框文字明显更锐，代价是 3D 贴图带锯齿）。载入前设，重载生效。
     * 0.1.93 起被 texFilter 取代，仅作兼容保留（texFilter < 0 时才用它）。
     */
    private static int uiSharp = 0;

    public static void setUiSharp(int v) {
        uiSharp = v == 0 ? 0 : 1;
    }

    public static int uiSharp() {
        return uiSharp;
    }

    /**
     * 0.1.93：直接对应 Azahar 内核的 Settings::TextureFilter 枚举，六档全开。
     * 0 NoFilter（最近邻）/ 1 Anime4K / 2 Bicubic（双三次）/ 3 ScaleForce / 4 xBRZ / 5 MMPX。
     * 这几个滤镜是内核在绘制目标 blit 阶段真的重采样放大，属于"内核级增像素"，
     * 比前端采样滤镜更有效，但只作用于纹理采样，不等于全屏放大。载入前设，重载生效。
     */
    private static int texFilter = -1;

    public static void setTextureFilter(int v) {
        texFilter = (v < 0 || v > 5) ? -1 : v;
    }

    public static int textureFilter() {
        return texFilter;
    }

    /** 屏幕旋转：0 不转 / 1 顺时针 / 2 逆时针 / 3 自动（纵向 framebuffer 默认逆时针）。实时生效。 */
    private static int rotate = 3;

    public static void setScreenRotate(int mode) {
        rotate = Math.max(0, Math.min(3, mode));
        // 库是延迟加载的（见 ensureLibrary），启动阶段主界面就会调这个方法，
        // 之前直接调 native 会 UnsatisfiedLinkError → 一开就闪退，连主界面都进不去（0.1.49）。
        // 这里只在库已就绪时下发；没就绪也没关系，loadRom 里还会同步一次。
        if (libReady) {
            nativeSetScreenRotate(rotate);
        }
    }

    public static int screenRotate() {
        return rotate;
    }

    /**
     * 0.1.68：当前 ROM 的 title id（16 位十六进制，未载入为全 0）。
     * 用于「按游戏记忆朝向」——每颗 ROM 的 framebuffer 朝向约定不同，全局一个档位不够。
     */
    public static String programId() {
        if (!libReady) return "0000000000000000";
        try {
            return nativeProgramId();
        } catch (Throwable t) {
            return "0000000000000000";
        }
    }

    /** 合成时是否左右镜像（独立于旋转的自由度）。实时生效。 */
    private static boolean flip = false;

    public static void setScreenFlip(boolean on) {
        flip = on;
        if (libReady) {
            nativeSetScreenFlip(flip ? 1 : 0);
        }
    }

    public static boolean screenFlip() {
        return flip;
    }

    /**
     * 当前布局要不要「竖画幅」：横屏 / 单上屏 / 单下屏 三种都为 true（0.1.61）。
     * 参考系固定手机竖持，这三种都是把内容向左（逆时针）转 90°，让横画幅变竖条。
     */
    private static boolean layoutLandscape = false;

    public static void setLayoutLandscape(boolean on) {
        layoutLandscape = on;
        if (libReady) {
            nativeSetLayoutLandscape(on ? 1 : 0);
        }
    }

    /** 3DS 系 ROM 后缀：.3ds/.cci/.cxi/.cia（加密的由内核就地解密，需要自己导入密钥）。 */
    static boolean isRomName(String name) {
        return RomStore.is3dsName(name);
    }

    /** 载入失败原因（中文，来自 JNI 的文件头预检 / 载入器状态码），成功为空串。 */
    private String errorText = "";

    public String lastError() {
        return errorText == null || errorText.isEmpty() ? "3DS 内核载入失败（原因未知）" : errorText;
    }

    /** 跑帧期间触发的内核致命错误原因；正常运行时为 null。 */
    public String fatalError() {
        return fatal ? lastError() : null;
    }

    /**
     * 0.1.96 诊断钩子：外部私有 files/ 下放 mk-save-test.txt 时，
     * 给动森 amiibo+ 预建 extdata/savedata 目录，验证「首启存档创建失败」假设。
     * 没有标记文件时完全不动作，正式使用无影响。
     */
    private static void debugPrepareSaveDirs() {
        try {
            File filesDir = new File(saveDir).getParentFile();
            if (filesDir == null) return;
            if (!new File(filesDir, "mk-save-test.txt").exists()) return;
            File nand = new File(saveDir,
                    "sdmc/Nintendo 3DS/00000000000000000000000000000000/00000000000000000000000000000000");
            boolean a = new File(nand, "extdata/00000000/0000198D/user").mkdirs();
            boolean b = new File(nand, "title/00040000/00198d00/data").mkdirs();
            CrashLog.note("mk-save-test", new RuntimeException(
                    "extdata=" + a + " savedata=" + b + " base=" + nand.getAbsolutePath()));
        } catch (Throwable e) {
            CrashLog.note("mk-save-test", e);
        }
    }

    public boolean loadRom(String path) {
        fatal = false;
        debugPrepareSaveDirs();
        if (!ensureLibrary()) {
            ready = false;
            errorText = "3DS 内核库加载失败（" + libError + "）";
            return false;
        }
        nativeSetQuality(quality);
        nativeSetAA(aa);
        nativeSetUiSharp(uiSharp);
        nativeSetTextureFilter(texFilter);
        nativeSetScreenRotate(rotate);
        nativeSetScreenFlip(flip ? 1 : 0);
        nativeSetLayoutLandscape(layoutLandscape ? 1 : 0);
        int code = nativeInit(path, saveDir);        ready = code == 0;
        errorText = ready ? "" : nativeLastError();
        if (ready) {
            topW = topH = botW = botH = 0;
        }
        return ready;
    }

    @Override
    public boolean isReady() {
        return ready;
    }

    @Override
    public synchronized int stepFrame() {
        if (!ready) return -1;
        PerfProbe.tick();
        long t0 = System.nanoTime();
        // 0.1.96：native 返回非 0 表示内核已进致命状态（异常/关机）。
        // 以前不检查，异常后继续跑同一段坏代码 → 42500 次异常刷屏、日志 100MB、UI 卡死。
        if (nativeRunFrame() != 0) {
            fatal = true;
            ready = false;
            errorText = nativeLastError();
            CrashLog.note("3ds-fatal", new RuntimeException(errorText));
            return -1;
        }
        long t1 = System.nanoTime();
        if (!syncSize(0) || !syncSize(1)) return -1;
        if (nativeFrameCopy(0, topBuf, dims) <= 0) return -1;
        nativeFrameCopy(1, bottomBuf, dims);
        topBuf.rewind();
        bottomBuf.rewind();
        topBitmap.copyPixelsFromBuffer(topBuf);
        bottomBitmap.copyPixelsFromBuffer(bottomBuf);
        long t2 = System.nanoTime();
        PerfProbe.add(PerfProbe.CH_CORE, (t1 - t0) / 1000L);
        PerfProbe.add(PerfProbe.CH_COPY, (t2 - t1) / 1000L);
        PerfProbe.maybeReport();
        return ++frameCount;
    }

    /** 按内核当前给的尺寸准备位图和缓冲区；尺寸变了就重建（宽屏游戏会走到这里）。 */
    private boolean syncSize(int sid) {
        if (nativeScreenDims(sid, dims) == 0 || dims[0] <= 0 || dims[1] <= 0) return false;
        int w = dims[0];
        int h = dims[1];
        if (sid == 0) {
            if (w == topW && h == topH) return true;
            topW = w;
            topH = h;
            topBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            topBuf = direct(w * h * 4);
        } else {
            if (w == botW && h == botH) return true;
            botW = w;
            botH = h;
            bottomBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bottomBuf = direct(w * h * 4);
        }
        return true;
    }

    @Override
    public String[] sids() {
        return new String[]{"3ds.top", "3ds.bottom"};
    }

    @Override
    public int frameIndex() {
        return frameCount;
    }

    @Override
    public int widthOf(String sid) {
        return isBottom(sid) ? (botW > 0 ? botW : BOT_W) : (topW > 0 ? topW : TOP_W);
    }

    @Override
    public int heightOf(String sid) {
        return isBottom(sid) ? (botH > 0 ? botH : BOT_H) : (topH > 0 ? topH : TOP_H);
    }

    @Override
    public boolean touchable(String sid) {
        return isBottom(sid);
    }

    @Override
    public Bitmap frame(String sid) {
        return isBottom(sid) ? bottomBitmap : topBitmap;
    }

    @Override
    public Bitmap top() {
        return topBitmap;
    }

    @Override
    public Bitmap bottom() {
        return bottomBitmap;
    }

    /** 归一化坐标（0~1）→ 下屏像素坐标，JNI 内部再换算到 framebuffer。 */
    @Override
    public synchronized void touch(String sid, float nx, float ny) {
        if (!ready) return;
        // 一律换算到 3DS 原生坐标（320×240）：画面开了 2x 超采样后位图是 640×480，
        // 拿位图尺寸直接乘会让触点落在左上四分之一。
        nativeTouch(clamp(nx) * BOT_W, clamp(ny) * BOT_H, true);
    }

    @Override
    public synchronized void releaseTouch() {
        if (ready) nativeTouch(0f, 0f, false);
    }

    /** 位序见 jni_3ds.cpp：0-11 是 PadState，14=ZL、15=ZR（走 extra HID）。 */
    @Override
    public void setKeyMask(int mask) {
        if (ready) nativeKeyMask(mask);
    }

    /** 摇杆 -1..1，JNI 里换算成 HID 的 ±0x9A。 */
    @Override
    public synchronized void setCirclePad(float x, float y) {
        if (!ready) return;
        nativeCirclePad(clampUnit(x), clampUnit(y));
    }

    /** 3DS DSP 输出（32728Hz 交错立体声 PCM16），从 JNI 里的环形缓冲取。 */
    @Override
    public int readAudio(short[] out, int maxFrames) {
        return ready ? nativeReadAudio(out, maxFrames) : 0;
    }

    @Override
    public int audioSampleRate() {
        return 32728;
    }

    /**
     * 独立快照：从内核那张原地更新的位图复制一份。
     * 直接给界面 frame() 的话，硬件加速 Canvas 会按 generationId 缓存纹理，
     * 原地改像素不换 id，画面就永远停在第一帧（真机双屏全黑）。
     */
    @Override
    public Bitmap snapshot(String sid) {
        Bitmap src = isBottom(sid) ? bottomBitmap : topBitmap;
        if (src == null) return null;
        return src.copy(Bitmap.Config.ARGB_8888, false);
    }

    @Override
    public synchronized void release() {
        if (ready) nativeStop();
        ready = false;
        topBitmap = null;
        bottomBitmap = null;
        topBuf = null;
        bottomBuf = null;
        topW = topH = botW = botH = 0;
    }

    private static boolean isBottom(String sid) {
        return "3ds.bottom".equals(sid);
    }

    private static float clamp(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    /** 摇杆取值 -1..1，和按键的 0..1 clamp 不是一回事。 */
    private static float clampUnit(float v) {
        return v < -1f ? -1f : (v > 1f ? 1f : v);
    }

    private static ByteBuffer direct(int bytes) {
        ByteBuffer b = ByteBuffer.allocateDirect(bytes);
        b.order(ByteOrder.nativeOrder());
        return b;
    }

    // ---- native ----

    /** 成功返回 0，失败返回非 0，原因用 nativeLastError() 取。 */
    private static native int nativeInit(String romPath, String saveDir);

    /** 内部渲染倍率（1~4），必须在 nativeInit 之前调用，重载 ROM 才生效。 */
    private static native void nativeSetQuality(int scale);

    /** 0.1.90 纹理采样（0 双三次 / 1 最近邻），必须在 nativeInit 之前调用。 */
    private static native void nativeSetUiSharp(int on);

    /**
     * 0.1.93 纹理滤镜（0~5，对应内核 TextureFilter 枚举；-1 = 沿用 uiSharp 旧逻辑），
     * 必须在 nativeInit 之前调用，重载 ROM 生效。
     */
    private static native void nativeSetTextureFilter(int mode);

    /** 抗锯齿（0/1/2），必须在 nativeInit 之前调用。 */
    private static native void nativeSetAA(int level);

    /** 屏幕旋转（0 不转 / 1 顺时针 / 2 逆时针 / 3 自动），每帧读取，实时生效。 */
    private static native void nativeSetScreenRotate(int mode);

    /** 0.1.68：当前 ROM 的 title id（16 位十六进制字符串）。 */
    private static native String nativeProgramId();

    private static native void nativeSetScreenFlip(int on);

    /** 0.1.59：布局要不要竖画幅（横屏 / 单上屏 / 单下屏）标记，决定纵向源要不要转 90° */
    private static native void nativeSetLayoutLandscape(int on);

    /**
     * 【0.1.61】内核当前生效的旋转方向：0 不转 / 1 顺时针 / 2 逆时针。
     * 触摸换算要用它：画面转了 90°，手指落点必须反向转回源坐标。
     */
    public static int rotationHint() {
        if (!libReady) return 0;
        try {
            return nativeRotation();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static native int nativeRotation();

    /** 0.1.57 单视口自检：内核当前认为的源尺寸/显示尺寸/画布/旋转/镜像，一行字符串。 */
    public static String geometry() {
        if (!libReady) return "";
        try {
            return nativeGeometry();
        } catch (Throwable t) {
            return "";
        }
    }

    private static native String nativeGeometry();

    private static native String nativeLastError();

    // ---- CIA 安装（更新包 / DLC）----
    //
    // 内核早就有 Service::AM::InstallCIA 的完整实现，但 App 一直没有入口：之前只能把 .cia
    // 当 ROM 直接载入，而更新包和 DLC 没有可执行程序，必然失败。这里把安装能力接出来。

    /** 安装进度回调（在安装线程上调用，UI 需要自己切回主线程） */
    public interface InstallProgress {
        void onProgress(long done, long total);
    }

    /**
     * 安装 .cia 到内核的 SD 目录。更新包写 0004000E-xxxx、DLC 写 0004008C-xxxx。
     * 返回 0 表示成功，其余用 {@link #installStatusText(int)} 转中文。
     */
    public static int installCia(String path, InstallProgress cb) {
        // 库是延迟加载的（第一次载入 ROM 时才 dlopen）。主页从没载入过游戏，
        // 直接调 native 会 UnsatisfiedLinkError，所以这里先确保库起来了。
        if (!ensureLibrary()) {
            return -4;
        }
        // 存档目录一起传下去：没载入过 ROM 时内核的 user path 仍是空的，
        // Init 里 NEWS 等系统服务会拿着非法 NAND 路径直接崩。
        return nativeInstallCia(path, saveDir, cb);
    }

    /** 安装结果码 → 中文说明 */
    public static String installStatusText(int s) {
        switch (s) {
            case 0: return "安装成功";
            case 1: return "打不开文件";
            case 2: return "文件不存在";
            case 3: return "安装中断（写入失败）";
            case 4: return "不是有效的 CIA 文件";
            case 5: return "CIA 内容已加密：这是「实机用」版本，模拟器只能装未加密的版本";
            case 6: return "BCIA 包校验失败";
            case -4: return "内核库加载失败：" + libraryError();
            default:
                if (!ensureLibrary()) return "内核库加载失败：" + libraryError();
                String e = nativeLastError();
                return (e == null || e.isEmpty()) ? ("未知错误（" + s + "）") : e;
        }
    }

    private static native int nativeInstallCia(String path, String saveDir, Object cb);

    /** 返回 0=正常，1=内核致命（已停帧），-1=未载入。 */
    private static native int nativeRunFrame();

    /** 成功返回 1，dims 回填 [w,h]。 */
    private static native int nativeScreenDims(int sid, int[] dims);

    /** sid 0=上屏 / 1=下屏；dst 是 RGBA8 行主序直接缓冲，返回写入字节数。 */
    private static native int nativeFrameCopy(int sid, ByteBuffer dst, int[] dims);

    private static native void nativeTouch(float x, float y, boolean pressed);

    private static native void nativeKeyMask(int mask);

    private static native int nativeReadAudio(short[] out, int maxFrames);

    private static native void nativeCirclePad(float x, float y);

    private static native void nativeStop();
}
