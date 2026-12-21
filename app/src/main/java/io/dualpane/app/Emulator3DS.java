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
    /** 【0.1.237】实际装进来的是哪一版内核库（dualpane3ds / dualpane3ds_vk），日志与自检用 */
    private static String loadedLib = "";

    /**
     * 【0.1.237】两版内核一起进包，按 vk3ds 偏好二选一：
     *   libdualpane3ds    = GLES 版（36MB，默认，启动快、省内存）
     *   libdualpane3ds_vk = GLES + Vulkan 版（45MB，要在设置里开 Vulkan 才装）
     * 两条库导出的 Java_... 符号完全同名，同一进程只能装一份（先装的会抢符号），
     * 所以这里不做「两个都 load」，而是按偏好挑一个；Vulkan 版装不上就退回 GLES 版。
     * 换库只能靠重启 App：进程内卸不掉 so。
     */
    static synchronized boolean ensureLibrary() {
        if (libReady) return true;
        if (!libError.isEmpty()) return false;
        if (vulkan) {
            try {
                System.loadLibrary("dualpane3ds_vk");
                loadedLib = "dualpane3ds_vk";
                libReady = true;
                return true;
            } catch (Throwable e) {
                // 回退：库没打进包 / ABI 不匹配 / 设备缺 libvulkan，都别让整个 3DS 起不来
                CrashLog.note("load-libdualpane3ds_vk", e);
                vulkan = false;
                libError = "";
            }
        }
        try {
            System.loadLibrary("dualpane3ds");
            loadedLib = "dualpane3ds";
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

    /** 【0.1.237】当前内核库版本：dualpane3ds_vk / dualpane3ds / 空（还没装） */
    static String loadedLibrary() {
        return loadedLib;
    }

    /** 【0.1.171】当前活着的 3DS 内核实例，供看门狗取卡死探针（没有实例就是 null）。 */
    private static volatile Emulator3DS active;

    /**
     * 卡死探针：画面静止但没崩时由 MjpegServer 的看门狗调用。
     * 返回内核状态 + 最近 64 次同步请求 + tick/GPU 流量；没有 3DS 内核在跑就返回 null。
     */
    static String stallProbe() {
        Emulator3DS cur = active;
        if (cur == null || !libReady) return null;
        try {
            return nativeStallDump();
        } catch (Throwable e) {
            return "卡死探针取失败：" + e;
        }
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

    /** 内部渲染倍率（1~2）。1=原生硬边最锐（默认），2=2x 超采样 + 抓帧 800×480，适合大屏/3D 游戏。 */
    private static int quality = 1;

    /**
     * 【0.1.226 Vulkan 试验】渲染后端：true = Vulkan，false = OpenGL(GLES)。
     * 后端在载入 ROM 时定型（Sys().Load → CreateRenderer），跑起来换不了 ——
     * 只能在载入前设，切换后要重载 ROM；Vulkan 起不来内核会自己退回 GLES。
     */
    private static boolean vulkan = false;

    public static void setVulkan(boolean on) {
        vulkan = on;
        if (libReady) {
            try {
                nativeSetVulkan(on);
            } catch (Throwable ignored) {
            }
            // 【0.1.237】装的若是 GLES 版库，这里等于空转：换库必须重启 App，界面上要说清楚
            if (on && !"dualpane3ds_vk".equals(loadedLib)) {
                CrashLog.note("vulkan-need-relaunch",
                        new IllegalStateException("当前内核库 " + loadedLib + "，Vulkan 要重启换库"));
            }
        }
    }

    public static boolean vulkan() {
        return vulkan;
    }

    public static void setQuality(int q) {
        quality = Math.max(1, Math.min(2, q));
        // 载入前只是记着；跑起来之后再调要当场下发，否则自动降档要等重载 ROM 才生效
        if (libReady) {
            try {
                nativeSetQuality(quality);
            } catch (Throwable ignored) {
            }
        }
    }

    public static int quality() {
        return quality;
    }

    /**
     * 【0.1.147】音频拉伸：跑不满 60 帧时 DSP 每秒产出的样本比实时少，
     * 环形缓冲被一点点抽干 → AudioTrack 欠载 → 用户听到的「咔咔」。
     * 打开后 DSP 用 time-stretch 把「少的帧」铺回实时长度（音高不变），代价是少量 CPU。
     * 只有 3DS 走这里；NDS 的 SPU 是自己在补样本，不受影响。
     */
    private static boolean audioStretch = false;

    public static void setAudioStretch(boolean on) {
        if (audioStretch == on) return;
        audioStretch = on;
        if (libReady) {
            try {
                nativeSetAudioStretch(on);
            } catch (Throwable ignored) {
            }
        }
    }

    public static boolean audioStretch() {
        return audioStretch;
    }

    /**
     * 【0.1.224】音频拉伸的人工档：-1 = 交给自动滞回（fps&lt;57.5 开 / &gt;59.3 关），
     * 0 = 强制关、1 = 强制开。自动逻辑看到非 -1 就整段让路，否则远程关掉会被它一秒后重新打开，
     * A/B 测不出东西。只在本次运行内有效，不落盘（诊断用）。
     */
    public static void setStretchMode(int m) {
        stretchMode = (m < 0 || m > 1) ? -1 : m;
        if (stretchMode >= 0) setAudioStretch(stretchMode == 1);
    }

    public static int stretchMode() {
        return stretchMode;
    }

    private static int stretchMode = -1;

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

    /** 0.1.114：加速倍率（1=原速）。3DS 用「一次 tick 推进多帧模拟时间」实现。 */
    private static volatile int turbo = 1;

    // ---- 0.1.114 工具：金手指 / 内存 / 即时存档 ----

    @Override
    public String romKey() {
        // 金手指按 title id 命名，和内核 LoadCheatFile 找的文件名必须是同一个
        String pid = programId();
        return pid == null || pid.isEmpty() || pid.equals("0000000000000000") ? "" : pid;
    }

    private static java.io.File saveDirFile() {
        return saveDir == null || saveDir.isEmpty() ? null : new java.io.File(saveDir);
    }

    @Override
    public java.util.List<CheatEntry> loadCheats() {
        java.io.File dir = saveDirFile();
        if (dir == null || romKey().isEmpty()) return new java.util.ArrayList<>();
        java.util.List<CheatEntry> list = CheatStore.load(CheatStore.dirOf(dir), romKey());
        // 【0.1.267】投放目录 cheats/3ds/<TID>.txt 顺手扫一遍（放在这儿而不是 saveDir/cheats，
        // 是为了不被我们生成给内核的那份同名文件覆盖掉）
        importCheats(list);
        return list;
    }

    @Override
    public int importCheats() {
        java.util.List<CheatEntry> list = new java.util.ArrayList<>(
                CheatStore.load(CheatStore.dirOf(saveDirFile()), romKey()));
        return importCheats(list);
    }

    private int importCheats(java.util.List<CheatEntry> list) {
        java.io.File dir = saveDirFile();
        String key = romKey();
        if (dir == null || key.isEmpty()) return 0;
        int before = list.size();
        try {
            java.util.List<CheatEntry> incoming = CheatImporter.scan3ds(titleId());
            if (CheatImporter.merge(list, incoming)) {
                CheatStore.save(CheatStore.dirOf(dir), key, list);
            }
        } catch (Throwable ignored) {
        }
        return list.size() - before;
    }

    /** 当前标题的 title id（金手指文件名用它）。取不到返回 0。 */
    public long titleId() {
        String pid = romKey();
        if (pid == null || pid.isEmpty()) return 0L;
        try {
            return Long.parseUnsignedLong(pid, 16);
        } catch (Throwable t) {
            return 0L;
        }
    }

    @Override
    public void applyCheats(java.util.List<CheatEntry> list) {
        java.io.File dir = saveDirFile();
        String key = romKey();
        if (dir == null || key.isEmpty()) return;
        java.io.File cheatDir = CheatStore.dirOf(dir);
        CheatStore.save(cheatDir, key, list);

        // 内核只认 <cheats>/<TITLEID>.txt，写完再让它重新加载（内部有 title_id 缓存，见 reloadCheats）
        java.io.File txt = new java.io.File(cheatDir, key + ".txt");
        String body = CheatStore.toGatewayText(list);
        try {
            if (body.isEmpty()) {
                if (txt.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    txt.delete();
                }
            } else {
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(txt)) {
                    out.write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            }
            reloadCheats();
        } catch (Exception ignored) {
        }
    }

    /** 让内核丢掉缓存的 cheat 列表并从磁盘重读（0.1.114 新加的 JNI）。 */
    public void reloadCheats() {
        if (!ready || !libReady) return;
        try {
            nativeReloadCheats();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 工具符号是否可用（加速/金手指/内存/存档）。回退版 so 里没有这些符号，
     * 任何一处漏判都会以 UnsatisfiedLinkError 直接崩在 UI 线程上
     * （0.1.132+fix3 实测：EmulatorActivity.onCreate → MemTools.sync → nativeSetFrozen）。
     * 所以所有工具入口统一走这一个闸门。
     */
    private boolean toolsReady() {
        return ready && toolsSupported();
    }

    @Override
    public int readMem(int addr, int width) {
        if (!toolsReady()) return 0;
        try {
            return nativeReadMem(addr, width);
        } catch (Throwable t) {
            return 0;
        }
    }

    @Override
    public boolean writeMem(int addr, int width, int value) {
        if (!toolsReady()) return false;
        try {
            return nativeWriteMem(addr, width, value);
        } catch (Throwable t) {
            return false;
        }
    }

    // ---- 0.1.115 内存扫描 ----
    // 内核侧只能在跑帧线程碰 VM，所以这几个调用内部会挂待办并阻塞等结果
    // （单次扫描几十毫秒到几百毫秒），调用方应放在后台线程。

    @Override
    public int scanFirstExact(int value, int width) {
        if (!toolsReady()) return 0;
        try {
            return nativeScanFirstExact(value, width);
        } catch (Throwable t) {
            return 0;
        }
    }

    @Override
    public int scanNextExact(int value) {
        if (!toolsReady()) return 0;
        try {
            return nativeScanNextExact(value);
        } catch (Throwable t) {
            return 0;
        }
    }

    @Override
    public int scanFirstUnknown(int width) {
        if (!toolsReady()) return 0;
        try {
            return nativeScanFirstUnknown(width);
        } catch (Throwable t) {
            return 0;
        }
    }

    @Override
    public int scanFilter(int op) {
        if (!toolsReady()) return 0;
        try {
            return nativeScanFilter(op);
        } catch (Throwable t) {
            return 0;
        }
    }

    @Override
    public int scanCount() {
        if (!toolsReady()) return 0;
        try {
            return nativeScanCount();
        } catch (Throwable t) {
            return 0;
        }
    }

    @Override
    public int[] scanResults(int offset, int limit) {
        if (!toolsReady()) return new int[0];
        try {
            int[] r = nativeScanResults(offset, limit);
            return r == null ? new int[0] : r;
        } catch (Throwable t) {
            return new int[0];
        }
    }

    @Override
    public void scanReset() {
        if (!toolsReady()) return;
        try {
            nativeScanReset();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void setFrozen(int[] addrs, int[] values, int[] widths) {
        if (!toolsReady()) return;
        try {
            nativeSetFrozen(addrs, values, widths);
        } catch (Throwable ignored) {
            // 老 so：冻结直接失效，不能崩
        }
    }

    /**
     * 即时存档：内核序列化必须在跑帧线程做（整机内存 + GPU 状态，跨线程会踩坏）。
     * 这里只挂一个"下一帧开头执行"的待办，然后等结果；调用方应放在后台线程，
     * 别在 UI 线程上等（单次要 0.3~1s）。
     */
    @Override
    public boolean saveState(String path) {
        if (!toolsReady()) return false;
        try {
            if (!nativeRequestState(path, true)) return false;
        } catch (Throwable t) {
            return false;
        }
        return waitStateDone();
    }

    @Override
    public boolean loadState(String path) {
        if (!toolsReady()) return false;
        try {
            if (!nativeRequestState(path, false)) return false;
        } catch (Throwable t) {
            return false;
        }
        return waitStateDone();
    }

    private boolean waitStateDone() {
        for (int i = 0; i < 300; i++) {   // 最多约 9s（存档 1s、读档 0.5s 量级）
            int r;
            try {
                r = nativeStateResult();
            } catch (Throwable t) {
                return false;
            }
            if (r >= 0) return r == 0;
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return false;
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
        if (libReady) {
            try {
                nativeSetSpeed(turbo);
            } catch (Throwable ignored) {
                // 老 so 没有这个符号时保持原速，不影响载入
            }
        }
    }

    @Override
    public int speed() {
        return turbo;
    }

    private static Boolean toolsOk;

    /** 同一套探测器：3DS 老 so 没有加速/工具符号时，UI 收起入口。 */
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
        fatal = false;
        debugPrepareSaveDirs();
        if (!ensureLibrary()) {
            ready = false;
            errorText = "3DS 内核库加载失败（" + libError + "）";
            return false;
        }
        nativeSetQuality(quality);
        nativeSetAA(aa);
        try {
            nativeSetVulkan(vulkan);
        } catch (Throwable ignored) {
            // 回退版内核没有 Vulkan 符号：保持默认 GL，不让载入失败
        }
        nativeSetUiSharp(uiSharp);
        nativeSetTextureFilter(texFilter);
        nativeSetScreenRotate(rotate);
        nativeSetScreenFlip(flip ? 1 : 0);
        nativeSetLayoutLandscape(layoutLandscape ? 1 : 0);
        try {
            nativeSetSpeed(turbo);
        } catch (Throwable ignored) {
            // 当前 so 还没编进加速符号（回退版内核）：保持原速，绝不因此让载入失败
        }
        int code = nativeInit(path, saveDir);        ready = code == 0;
        active = ready ? this : active;   // 【0.1.171】看门狗从这里取卡死探针
        errorText = ready ? "" : nativeLastError();
        if (ready) {
            topW = topH = botW = botH = 0;
            // 0.1.147：内核重启后 DSP 是新对象，拉伸状态要按 Java 侧记的重新下发
            if (audioStretch) {
                try {
                    nativeSetAudioStretch(true);
                } catch (Throwable ignored) {
                }
            }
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
            // 【0.1.173】致命时也要把 IPC 环打出来。
            // 动森这次正是「未实现服务回了 NotImplemented → 游戏走错误分支 → blx 空指针」，
            // 崩溃现场只有 PC=0，看不出是哪一个服务害的；环里最后几条返回值才是答案。
            String ring = "";
            try {
                ring = nativeStallDump();
            } catch (Throwable ignored) {
            }
            CrashLog.note("3ds-fatal", new RuntimeException(
                    errorText + (ring.isEmpty() ? "" : "\n\n---- 致命现场探针 ----\n" + ring)));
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
        // 【0.1.167】以前是 if (ready) nativeStop()。内核进致命错误后 ready 已被置 false，
        // 于是 nativeStop 根本不调 —— 旧 System、旧进程、EGL context 全留在 native 侧，
        // 下一次载入就接着旧进程跑（真机：第一款能玩，之后全黑屏，最后连原来那款也打不开）。
        // fatal 也必须放掉。
        if (ready || fatal) {
            try {
                nativeStop();
            } catch (Throwable ignored) {
            }
        }
        if (active == this) active = null;
        fatal = false;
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

    /** 【0.1.226】渲染后端：true=Vulkan / false=OpenGL。载入 ROM 前设，切换后重载生效。 */
    private static native void nativeSetVulkan(boolean on);

    /** 0.1.114：加速倍率（1=原速，2/3=一次 tick 推进多帧模拟时间）。 */
    private static native void nativeSetSpeed(int speed);

    /** 0.1.147：音频拉伸开关（DSP time-stretch，跑不满 60 帧时防欠载咔咔声）。 */
    private static native void nativeSetAudioStretch(boolean on);

    /** 清掉内核里的 cheat 列表缓存并重读 <cheats>/<TID>.txt。 */
    private static native void nativeReloadCheats();

    /** 内存读写（虚拟地址，width = 1/2/4）。非法地址由内核侧先校验，不刷日志。 */
    private static native int nativeReadMem(int addr, int width);

    private static native boolean nativeWriteMem(int addr, int width, int value);

    // ---- 0.1.115 内存扫描（CE 风格）；内核侧挂待办，调用会阻塞到扫描完成 ----
    private static native int nativeScanFirstExact(int value, int width);

    private static native int nativeScanNextExact(int value);

    private static native int nativeScanFirstUnknown(int width);

    /** op: 0=已改变 1=变大 2=变小 3=未变。 */
    private static native int nativeScanFilter(int op);

    private static native int nativeScanCount();

    private static native int[] nativeScanResults(int offset, int limit);

    private static native void nativeScanReset();

    private static native void nativeSetFrozen(int[] addrs, int[] values, int[] widths);

    /** 即时存档：挂待办（下一帧开头在跑帧线程上执行），返回是否受理。 */
    private static native boolean nativeRequestState(String path, boolean save);

    /** -1=还没做完 / 0=成功 / 1=失败。 */
    private static native int nativeStateResult();

    /**
     * 【0.1.191】此刻的编译状态：{是否在编(1/0), 本轮连续编译已持续毫秒, 累计新编个数}。
     * 返回 null 表示还没载入 / 拿不到。界面靠它决定「要不要给用户一句正在准备画面」。
     */
    public static long[] compileState() {
        if (!libReady) return null;
        try {
            return nativeCompileState();
        } catch (Throwable t) {
            return null;
        }
    }

    private static native long[] nativeCompileState();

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

    /** 【0.1.171】卡死探针：内核状态 + 最近 64 次同步请求 + tick/GPU 流量。 */
    private static native String nativeStallDump();

    /**
     * 【0.1.172】轻量帧状态（不落盘）：抓帧是否成功、亮度、累计 tick、IPC 未实现计数。
     * 给「3DS 批量体检」用——每款跑几百帧后取一次，就能分出「正常/画面静止/致命」。
     */
    static String frameStats() {
        if (!libReady) return "";
        try {
            return nativeFrameStats();
        } catch (Throwable t) {
            return "";
        }
    }

    private static native String nativeFrameStats();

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
            // 3/4 这两档最需要内核原话：光看「写入失败」分不出是路径、权限还是解密失败。
            case 3: return "安装中断（写入失败）" + nativeErrSuffix();
            case 4: return "不是有效的 CIA 文件" + nativeErrSuffix();
            case 5: return "CIA 内容已加密：这是「实机用」版本，模拟器只能装未加密的版本";
            case 6: return "BCIA 包校验失败";
            case -4: return "内核库加载失败：" + libraryError();
            default:
                if (!ensureLibrary()) return "内核库加载失败：" + libraryError();
                String e = nativeLastError();
                return (e == null || e.isEmpty()) ? ("未知错误（" + s + "）") : e;
        }
    }

    /** 失败码背后的内核原话；内核没给话时返回空串，别把文案撑长。 */
    private static String nativeErrSuffix() {
        try {
            if (!ensureLibrary()) return "（内核库加载失败：" + libraryError() + "）";
            String e = nativeLastError();
            return (e == null || e.isEmpty()) ? "" : "：" + e;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     *
     * 返回 "tid|content 路径|1或0"；解析不了（不是真 CIA / 文件读不了）返回空串。
     * 只读探针，不写盘。装过一次之后就可以直接拿 content 路径当「rom 路径」载入，
     * 走的是真机的标题解析链路（tmd / ticket / 更新层都在 title 目录里）。
     */
    public static String installedContent(String ciaPath) {
        if (!ensureLibrary()) return "";
        try {
            String s = native3dsInstalledContent(ciaPath, saveDir);
            return s == null ? "" : s;
        } catch (Throwable t) {
            CrashLog.note("3ds-installed-content", t);
            return "";
        }
    }

    /** installedContent() 的三段解析结果。 */
    public static final class TitleInfo {
        public final long titleId;
        public final String contentPath;
        public final boolean installed;
        TitleInfo(long titleId, String contentPath, boolean installed) {
            this.titleId = titleId;
            this.contentPath = contentPath;
            this.installed = installed;
        }
        static final TitleInfo NONE = new TitleInfo(0, "", false);
    }

    /** 解析 "tid|path|1/0"，失败返回 {@link TitleInfo#NONE}。 */
    public static TitleInfo parseTitleInfo(String s) {
        if (s == null || s.isEmpty()) return TitleInfo.NONE;
        String[] p = s.split("\\|");
        if (p.length < 3) return TitleInfo.NONE;
        try {
            return new TitleInfo(Long.parseLong(p[0], 16), p[1], "1".equals(p[2]));
        } catch (Throwable t) {
            return TitleInfo.NONE;
        }
    }

    private static native String native3dsInstalledContent(String path, String saveDir);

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
