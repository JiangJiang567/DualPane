package io.dualpane.app;

import android.content.res.AssetManager;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * M0 的最小服务端：
 *  - GET /            副屏页面（assets/web/rtc.html，0.1.193 起只有这一套界面）
 *  - GET /stream      multipart/x-mixed-replace 的 MJPEG 流
 *  - GET /apk         把主机自己这份 APK 发给副屏安装（0.1.193）
 *  - POST /api/touch  触摸回传（归一化坐标 + 屏 id）
 *  - GET  /api/state  会话状态（调试用）
 * M1 会换成 WebRTC（video-屏id 轨道 + data 通道），这里只是用来先把链路跑通。
 */
public final class MjpegServer {

    /**
     * 监听端口。原来是写死的常量，遇到「路由器/别的服务占了 8080」就只能等更新；
     * 现在设置里可改（1024~65535），改完当场重开监听，不用重启 App。
     */
    public static volatile int PORT = 8080;
    public static final int PORT_MIN = 1024;
    public static final int PORT_MAX = 65535;
    /** 推流参数可在网页里改（/api/perf），默认 30fps / q70 */

    /**
     * 0.1.193：副屏客户端安装包（就是主机自己这份 APK）。
     *
     * 车机装不了浏览器之外的东西时，最省事的办法是让主机把安装包直接发出去：
     * 副屏页里点一下「下载 APK」，浏览器下载完就能装。路径和版本由 MainActivity
     * 起服务时喂进来（getPackageCodePath + PackageInfo）。
     */
    private static volatile String apkPath;
    private static volatile String apkVer = "";
    private static volatile long apkCode;

    public static void setApkInfo(String path, String ver, long code) {
        apkPath = path;
        apkVer = ver == null ? "" : ver;
        apkCode = code;
    }

    /**
     * 【1.0.8】主界面被系统重建时服务实例要复用（见 start() 注释），复用就得能换掉 assets
     * —— 旧 Activity 的 AssetManager 一直攥着不放会把整个 Activity 拖住不回收。
     */
    private volatile AssetManager assets;
    private final TestPattern pattern = new TestPattern();
    /** 被编码线程和主线程同时读写：volatile 保证可见性，读的地方都先取局部快照 */
    private volatile CoreSource core;
    private final ByteArrayOutputStream jpegOut = new ByteArrayOutputStream(64 * 1024);
    /**
     * 副屏 MJPEG 编码前先做 2 倍平滑放大（0.1.134+lib14）。
     *
     * 原因：3DS/NDS 抓帧就是 400×240 / 256×192，浏览器把这 400 像素拉到 1080p 是 2.7 倍
     * 最近邻，像素大小不均、边缘发毛；JPEG 的 8×8 DCT 块也被一起放大，看着最糊。
     * 先在服务端 2 倍双线性（GPU 不可用，走 Canvas FILTER_BITMAP），浏览器只剩 1.3~1.7 倍，
     * 块效应被摊开、字口干净很多。放大用缓存 Bitmap，不每帧分配。
     */
    private static final int MJPEG_UPSCALE = 2;
    private android.graphics.Bitmap upBuf;
    /** 上一帧放大用的倍数，用于在缓存尺寸不变但档位变化时也能察觉（尺寸已够判断，留着便于日志）。 */
    private volatile int lastScale = MJPEG_UPSCALE;
    /**
     * 副屏上报的“我要多少像素”（CSS 宽 × devicePixelRatio），0 = 没上报，按默认 2 倍。
     * 0.1.135+lib15：不再写死 2 倍——小屏（手机竖着看单屏）只发 1 倍就够，省带宽；
     * 大屏（平板/桌面副屏铺满）发 2~3 倍，字口才不糊。上限按总像素 90 万压着，免得 30fps 打爆 WiFi。
     */
    private volatile int viewW;
    private volatile int viewH;
    private volatile long viewAt;
    /**
     * 【1.0.9 / #246】按副屏分别记视口：cid → {物理宽, 物理高, 更新秒}。
     *
     * 老写法只有一个全局 viewW，多台副屏尺寸不同时「最后上报者通吃」——1080 宽的手机后上报，
     * 2560 宽的平板就跟着变糊。现在每台各记一份，编码时取「订阅这块屏的在线副屏里最大宽度」，
     * 小屏不再把大屏拖下水。按 cid 记账而不是按连接：同一台副屏刷新页面后账还能接着用。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, int[]> clientView
            = new java.util.concurrent.ConcurrentHashMap<>();
    /** 记账表上限，防页面反复刷新把表撑大（超了按最久未更新淘汰）。 */
    private static final int CLIENT_VIEW_MAX = 16;
    /**
     * 【0.1.216】WiFi 下的放大像素上限收到 480k：400×240 最多放大到 2 倍（800×480）。
     *
     * 以前是 900k，也就是允许 3 倍（1200×720）。3DS 上屏 400×240 放大 3 倍后单帧要压
     * 1200×720 的 JPEG，两块屏 60fps 就是每秒 120 次大图编码 —— 主机 CPU 直接被吃满，
     * 真机日志里「其余=86ms」就是这么来的。2 倍已经够看，多出来的锐度不值这几百毫秒。
     */
    private static final long VIEW_PIXEL_CAP = 480_000;
    /** 走 USB 网络共享（对端 192.168.42.x 等 usb 网段）时的像素上限：带宽和抖动都不是问题，可以给足。 */
    private static final long VIEW_PIXEL_CAP_WIRED = 2_000_000;
    /** 有线上限给到 q92：JPEG 块效应是"糊"的主因之一，有线没必要省这点流量。 */
    private static final int WIRED_MIN_QUALITY = 92;
    /**
     * 最近一次连接是否来自 USB 网络共享（手机开「USB 网络共享」，电脑有线接进来）。
     * 有线时把画质和像素上限都放开——这是目前唯一能稳定跑 2~3 倍放大的通道。
     */
    private volatile boolean wiredPeer;
    private volatile long wiredAt;
    private final android.graphics.Canvas upCanvas = new android.graphics.Canvas();
    private final android.graphics.Paint upPaint =
            new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);

    /** sid -> 最新一帧 JPEG；内核换（NDS/3DS）时上层不用改 */
    private final Map<String, byte[]> latestBySid = new ConcurrentHashMap<>();
    /**
     * 【0.1.196】整帧去重用的上一帧快照 + 该 sid 最后一次真正发出的时间。
     *
     * streamMjpeg 里是 {@code frame == last} 引用比较，而 encodeFrames 每拍都会
     * {@code compressForStream} 出一个新 byte[]，所以「没变就不发」从来没生效过。
     * 这里在压缩之前先比像素，一样就既不压、也不替换 latestBySid 的引用，
     * 引用比较才真正成立。内核 60Hz 一直在跑，frameIndex 每拍都涨，比帧号没用，只能比像素。
     */
    /**
     * 【0.1.213】整帧去重的双缓冲：每块屏两块常驻 ARGB 位图来回换，
     * 取代 0.1.196 那种「每拍 copy 一份新位图」的做法。
     *
     * 0.1.196 每拍对每块屏 {@code bmp.copy()} 出一张快照再 sameAs 比较：
     * 上屏 400×240（384KB）+ 下屏 320×240（307KB），60fps 下约 40MB/s 的垃圾，
     * 3DS 全速跑时 GC 被压得很死 —— 3DS 那份日志里「总=106ms、其余=95ms」就是
     * 内核其实只算 11ms、整帧却被推流线程的分配/回收拖住了。
     * 现在两块常驻位图各占一次内存，之后只做「画进去 + 比一次 + 交换引用」。
     */
    private static final class SnapBuf {
        android.graphics.Bitmap prev;
        android.graphics.Bitmap scratch;
    }

    private final Map<String, SnapBuf> snapBufs = new java.util.concurrent.ConcurrentHashMap<>();
    /** 快照用的 SRC 画笔：整块覆盖，语义等价于 0.1.196 的 copy() */
    private final android.graphics.Paint snapPaint = newSnapPaint();

    private static android.graphics.Paint newSnapPaint() {
        android.graphics.Paint p = new android.graphics.Paint();
        p.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC));
        return p;
    }
    private final Map<String, Long> lastSentSidAt = new ConcurrentHashMap<>();
    /** 某块屏静默超过这么久就强制重发一帧，避免 TCP 长时间零字节被中间设备判死 */
    private static final long KEEPALIVE_MS = 10_000L;
    /**
     * 【0.1.213】连接级心跳：没有新帧就每秒把上一帧原样再写一遍。
     *
     * 整帧去重让静态画面几乎不产流量，但「长时间零字节」在 WiFi 省电、车机热点、代理上
     * 会被判空闲并静默丢弃连接，客户端表现就是莫名重连。心跳不重新编码（复用同一份
     * byte[]），只在连接层多写几次，代价约 60KB/s；换来的是这条连接永远有流量。
     */
    private static final long HEARTBEAT_MS = 1000L;
    final AtomicLong diagSkip = new AtomicLong();
    final AtomicLong diagSent = new AtomicLong();
    /**
     * 【0.1.224】编码节流：内核没产出新帧就不重复压图。
     *
     * 3DS 投屏「越玩越卡」的真凶是推流线程按固定 fps 压图，不管内核这一拍有没有新画面：
     * 60 次/秒（30fps×两块屏）全尺寸 JPEG，实测量子 48% 单核，而客户端真正看到的只有内核
     * 产出的那些帧。改成「内核帧号变了才压」，推流帧率自动跟着内核走，画面质量一点没降。
     */
    private volatile int lastEncodedFrame = -1;
    private volatile long lastEncodedAt = 0;
    /** 因「内核没有新帧」而整批跳过的次数（诊断用） */
    final AtomicLong diagNoNewFrame = new AtomicLong();
    private final AtomicLong frameIndex = new AtomicLong();
    private final AtomicInteger clients = new AtomicInteger();

    /**
     * 0.1.144+lib26：推流连接登记表。
     *
     * 之前 {@link #clients} 只增不减，崩溃包里能看到「客户端=79」——不是真有 79 块屏，
     * 而是页面关掉/车机断网后，只要画面是静止的，服务端永远不去写，也就永远发现不了
     * 对端没了，线程和计数一起泄漏。这里给每条连接留个句柄，由 conn-reaper 定期探测。
     */
    private static final class Conn {
        final Socket socket;
        final InputStream in;
        /** 【0.1.192】这条流属于哪台副屏（页面 ?cid=）与哪块屏（sid），同 cid+sid 只留最新一条 */
        final String cid;
        final String sid;
        /** 【0.1.212】这条流自己的最小发包间隔：手机"看一眼"用 5fps，别让它跟满速推流抢带宽 */
        final int minGapMs;
        /** 上次真正写出帧的时刻，配合 minGapMs 做节流 */
        long lastWriteAt;
        /** 大于 0 = 正卡在 write/flush 里（毫秒时间戳），写完清 0 */
        volatile long writingSince;
        /** 【0.1.213】建连时刻：回收时一起打出来，才分得清「刚连上就被掐」还是「用了很久才断」 */
        final long openedAt = SystemClock.elapsedRealtime();
        /** 【0.1.213】这条连接一共写出过多少帧（含心跳重发） */
        volatile int framesSent;
        /** 【0.1.213】读探测连续异常次数；连续 2 次且期间没有成功写出才判死 */
        volatile int probeFails;
        /** 【0.1.325】这条连接原生的读超时，reaper 探完要按它恢复（以前固定复原成 0） */
        final int readTimeoutMs;

        Conn(Socket s, InputStream i, String c, String sd, int gap) {
            socket = s;
            in = i;
            cid = c == null ? "" : c;
            sid = sd == null ? "" : sd;
            minGapMs = gap;
            lastWriteAt = 0;
            int to = 0;
            try {
                to = s.getSoTimeout();
            } catch (Throwable ignored) {
            }
            readTimeoutMs = to;
        }
    }

    private final java.util.Set<Conn> conns =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<Conn, Boolean>());
    /**
     * 同时在线推流上限。0.1.192：6 → 12。
     * 6 的时候只要有两三块屏 + 几次重连残留就顶满，顶满后所有新流一律被拒，
     * 表现就是「副屏一直转『正在重连』」，而且只有重启 App 能救。
     * 去重（同 cid+sid 顶掉旧的）才是治本的，这个数只是兜底。
     */
    private static final int MAX_STREAM_CLIENTS = 12;
    /** 一次 write+flush 卡超过这么久 = 对端已经死了（半开连接），关掉它 */
    private static final long STUCK_WRITE_MS = 8000;
    /**
     * 【0.1.325】请求阶段的读超时。
     *
     * 症状：app 跑久了，PC/浏览器再连 8080 全部超时，`force-stop` 重开就好。
     * 根因之一是每条连接 `handle()` 里 `readLine`/`readBody` 都是**无限阻塞读**：
     * 页面被强杀、网络半开、fetch 上传体没发完，这条 conn 线程就永远挂着，
     * 线程与 fd 只增不减，最后 accept 跟不上、新连接卡在 SYN_SENT。
     * 这里给「读请求头 + 读请求体」一个上限，超时走 catch 关 socket。
     * **长连接（/stream、/ws、/ws-audio）在进入分支前会把它重置成 0**，
     * 否则副屏静置 15 秒不按键就会被自己掐断。
     */
    private static final int REQ_READ_TIMEOUT_MS = 15_000;
    /** 【0.1.325】并发连接硬上限：不为每条连接留线程而无限膨胀，超了快速 503。 */
    private static final int MAX_CONNS = 160;
    private final AtomicInteger connCount = new AtomicInteger();
    /**
     * 【0.1.319】对等广播协议版本。/api/peer 的 proto 字段就是它。
     * 2 = 带 id/name/port/lib 的完整身份；1 时代只有 /api/time 的裸 200（现在退化成 legacy）。
     */
    static final int PEER_PROTO = 2;

    // ============================ 【0.1.194 诊断探针】 ============================
    // 「连不上 / 连上没画面 / 时不时断」这几类问题，光看界面分不出是
    //   (a) 推流线程被饿死（编码或写 socket 太久）、(b) 内核根本没产帧、
    //   (c) 连接被配额/顶旧/reaper 反复回收，还是 (d) 主机界面切前台导致的。
    // 这里只记录、不改变任何行为；现场从 /api/diag 或主机「推流诊断」按钮取。
    private static final int DIAG_MAX = 90;
    private static final java.util.ArrayDeque<String> diagLog = new java.util.ArrayDeque<>();
    private static final Object diagLock = new Object();
    private static final java.text.SimpleDateFormat diagFmt =
            new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US);
    /** 模拟时钟累计跳数（每 stepFrame 一次 +1） */
    static final AtomicLong diagTicks = new AtomicLong();
    /** 最近一次编码的耗时 / 历史最大 */
    static volatile long diagEncMs, diagEncMaxMs;
    /** 最近两次编码批次的间隔（正常应 ≈ 1000/fps） */
    static volatile long diagEncGapMs;
    private static volatile long diagLastEncAt;
    private static volatile long diagLastEncLog;
    private static volatile long diagLastTouchLog;
    /** 每个 sid 的帧放入时间（用于算「帧龄」） */
    private static final Map<String, Long> diagFrameAt = new ConcurrentHashMap<>();
    /** 写阻塞超时 / 读探测回收 次数 */
    static final AtomicInteger diagStuck = new AtomicInteger();
    static final AtomicInteger diagReaped = new AtomicInteger();
    /** 主机界面是否在前台（MainActivity 转发进来的） */
    static volatile boolean diagUiForeground = true;

    /** 记一条诊断事件（时间 + 文本），满了丢最旧的。频率很低，别用在每帧路径上。 */
    static void diag(String s) {
        try {
            String line;
            synchronized (diagFmt) {
                line = diagFmt.format(new java.util.Date(System.currentTimeMillis())) + "  " + s;
            }
            synchronized (diagLock) {
                if (diagLog.size() >= DIAG_MAX) diagLog.removeFirst();
                diagLog.addLast(line);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 【1.1.1】把连上来的客户端 UA 记一条到 /diag 事件里。
     *
     * 为什么要它：车机 / 电视盒 / 老平板这类远端我们手上没有，判断「该给现代页还是兼容版」
     * 只能靠它自己连上来留个指纹。以前只按 UA 关键词粗判，错了没有任何现场证据。
     * 同一个 UA 只记一次，不进每帧路径，不刷屏。
     */
    private static volatile String diagLastUa = "";

    static void noteClientUa(String ua, String pick) {
        try {
            String u = ua == null ? "" : ua.trim();
            if (u.isEmpty() || u.equals(diagLastUa)) return;
            diagLastUa = u;
            diag("页面给「" + pick + "」  UA=" + (u.length() > 160 ? u.substring(0, 160) + "…" : u));
        } catch (Throwable ignored) {
        }
    }

    /** 给主机界面 / 副屏页读的诊断正文 */
    static String diagText() {
        StringBuilder sb = new StringBuilder();
        long now = SystemClock.elapsedRealtime();
        sb.append("DualPane 推流诊断\n");
        MjpegServer s = instance;
        sb.append("端口=").append(PORT).append("  上限=").append(MAX_STREAM_CLIENTS)
                .append("  运行=").append(s != null && s.running)
                // 【1.0.8】监听状态单独报一行：以前「运行=true」就算健康，
                // 实际可能是另一个实例握着端口、这个只顶着 instance 名字（真机上就这么骗过人）
                .append("  监听=").append(s == null ? "无实例"
                        : (s.serverSocket != null ? "ok" : "失败(" + s.bindErrorText() + ")"))
                .append("  主机界面前台=").append(diagUiForeground).append('\n');
        long tick = s == null ? 0 : now - s.lastTickAt;
        sb.append("模拟时钟：累计跳数=").append(diagTicks.get())
                .append("  最近一跳=").append(tick).append("ms 前\n");
        sb.append("编码：最近=").append(diagEncMs).append("ms  最大=").append(diagEncMaxMs)
                .append("ms  批次间隔=").append(diagEncGapMs).append("ms\n");
        StringBuilder ages = new StringBuilder();
        for (Map.Entry<String, Long> e : diagFrameAt.entrySet()) {
            ages.append(' ').append(e.getKey()).append('=').append(now - e.getValue()).append("ms");
        }
        sb.append("帧龄:").append(ages.length() == 0 ? " (还没有帧)" : ages).append('\n');
        sb.append("回收：写超时=").append(diagStuck.get()).append(" 次  读探测=")
                .append(diagReaped.get()).append(" 次\n");
        sb.append("去重：跳过=").append(s == null ? 0 : s.diagSkip.get())
                .append(" 拍  真正发=").append(s == null ? 0 : s.diagSent.get()).append(" 拍\n");
        sb.append("节流：内核无新帧跳过=").append(s == null ? 0 : s.diagNoNewFrame.get())
                .append(" 批（0.1.224 起推送帧率跟随内核）\n");
        if (s != null) {
            sb.append("连接：clients=").append(s.clients.get()).append("  conns=")
                    .append(s.conns.size()).append('\n');
            for (Conn c : s.conns) {
                long w = c.writingSince;
                sb.append("  · sid=").append(c.sid).append(" cid=")
                        .append(c.cid.length() > 10 ? c.cid.substring(0, 10) + "…" : c.cid)
                        .append(w > 0 ? (" 正在写 " + (now - w) + "ms") : " 空闲").append('\n');
            }
        }
        sb.append("--- 事件（旧 → 新）---\n");
        synchronized (diagLock) {
            for (String l : diagLog) sb.append(l).append('\n');
        }
        return sb.toString();
    }

    static void setUiForeground(boolean b) {
        diagUiForeground = b;
    }

    private final AtomicLong lastTouchAt = new AtomicLong(0);
    private volatile float lastTouchX = -1f;
    private volatile float lastTouchY = -1f;

    /** 每台副屏的按键状态（cid -> mask），取并集下发，多台同时按不会互相擦掉 */
    private final Map<String, Integer> keyMasks = new ConcurrentHashMap<>();
    private final Map<String, Long> keyTimes = new ConcurrentHashMap<>();

    /** 本进程内唯一的推流服务；主机端界面靠它把按键并进去 */
    private static volatile MjpegServer instance;
    /** 主机手机自己的软键掩码 */
    private static volatile int hostMask;
    /** WebRTC 那条通道的按键掩码 */
    private static volatile int rtcMask;

    /**
     * 库索引（T1-2）：/rom 靠它把 romId 翻回真实文件。
     * 只接受库里查得到的 id，任何路径参数都不进文件系统，天然挡掉 `../`。
     */
    private static volatile Library library;

    static void setLibrary(Library lib) {
        library = lib;
        saveStore = lib == null ? null : new SaveStore(lib);
    }

    /** 【0.1.319】对等模块下载完 ROM 要立刻重扫库，需要一个只读入口。 */
    static Library lib() {
        return library;
    }

    /** 存档真源（T4-1），跟着库一起建。 */
    private static volatile SaveStore saveStore;

    /** 主机端「存档槽」界面直接操作存储侧（T4-5 的 UI 一半）。 */
    static SaveStore saveStore() { return saveStore; }

    /**
     * 主机端软键合并入口。
     *
     * 以前主机界面直接 core.setKeyMask()，副屏页面抬手时发 mask=0，一算并集就把
     * 主机按住的键清掉了——表现为菜单光标乱跳、方向键「按了没反应」。现在两侧都走并集。
     */
    static void setHostMask(int mask) {
        hostMask = mask;
        bumpPad();
        pushUnion();
    }

    static void setRtcMask(int mask) {
        rtcMask = mask;
        bumpPad();
        pushUnion();
    }

    /**
     * 0.1.138 虚拟手柄：按席位存掩码。
     * 现在内核只有一个手柄端口，所以只有 P1 会真正送进核心；
     * P2~P4 先记着，等 libretro 多端口核心接进来直接可用。
     */
    static void setPadMask(int slot, int mask) {
        MjpegServer s = instance;
        if (s == null) return;
        if (slot < 1 || slot > Devices.MAX_SLOT) slot = 1;
        String k = "pad" + slot;
        if (mask == 0) s.keyMasks.remove(k);
        else s.keyMasks.put(k, mask);
        s.keyTimes.put(k, System.currentTimeMillis());
        bumpPad();
        pushUnion();
    }

    /** 【0.1.207】唤醒所有 /api/pad 订阅端：掩码变了，该推一帧了 */
    private static void bumpPad() {
        synchronized (padLock) {
            padSeq++;
            padLock.notifyAll();
        }
    }

    /** 把自己设成中枢（或退出）×  供主机菜单调用 */
    public void setHub(boolean v) {
        hub = v;
    }

    /**
     * 【0.1.208】菜单遥控的上抛口。主机界面实现它，把 up/down/left/right/ok/back
     * 翻成方向键事件；服务端只管收，不碰 UI 线程。
     */
    public interface NavSink {
        void onNav(String k);
    }

    private volatile NavSink navSink;

    public void setNavSink(NavSink s) {
        navSink = s;
    }

    public boolean isHub() {
        return hub;
    }

    private static void pushUnion() {
        MjpegServer s = instance;
        CoreSource c = EmulatorCoreHolder.core();
        if (c == null || c.isReady() == false) return;
        int common = hostMask | rtcMask | (s != null ? s.unionFor(0) : 0);
        // P1 端口：主机界面 + 副屏按键 + 虚拟手柄 pad1 一起按
        int p1 = common | (s != null ? s.unionFor(1) : 0);
        c.setKeyMask(p1);
        // P2~P4：只有 libretro 多端口内核（NES 起）真的吃，其它内核默认忽略
        for (int slot = 2; slot <= Devices.MAX_SLOT; slot++) {
            c.setKeyMaskFor(slot - 1, s != null ? s.unionFor(slot) : 0);
        }
    }

    /** 推流参数：帧率与 JPEG 质量，改完立即生效 */
    private volatile int fps = 60;   // 【0.1.279】默认 30 → 60（用户拍板）
    /** 副屏 MJPEG 画质：70 时细线/文字最先烂，提到 88（局域网带宽够，单帧约 40~70KB）。 */
    private volatile int jpegQuality = 88;
    /**
     * 【0.1.288 / P0-3】副屏推流画质档，替代"随手给个 q 数字"：
     * 0 = 流畅（JPEG 70）/ 1 = 清晰（JPEG 92，默认）/ 2 = 无损（PNG）。
     * 副屏在大屏上放大像素画时，JPEG 的 8×8 DCT 振铃会跟着放大，所以给一条无损档；
     * PNG 单帧体积约 JPEG 的 3~6 倍，只适合有线 / 局域网好、且副屏 CPU 有余量时手动开。
     */
    private volatile int qGrade = 1;
    private static final int[] GRADE_JPEG = {70, 92, 92};
    /**
     * T10-1：主机是否先自己放大。1 = 直发原生帧（副屏自己放大/锐化），2 = 老行为（2 倍双线性后编码）。
     * 默认 2，保持与主干一致；验证过再改默认。
     */
    private volatile int sendScale = 2;
    /** 【0.1.216】帧生产是否处于「没有副屏，已暂停」状态（只用于日志去重） */
    private volatile boolean producerIdle;
    /** 状态面板用：当前内核与 ROM 名 */
    private volatile String kernelLabel = "";
    private volatile String romLabel = "";
    /**
     * 【0.1.207】中枢模式：主机自己不跑游戏，只把按键转发给"本地跑游戏"的那台副屏。
     * 用途是绕开 0.1.204 的判据 —— 副屏看到 hub 为 true 时，"rom 为空"不再意味着
     * "主机没载游戏，只能待在小游戏里"。
     */
    private volatile boolean hub = false;
    /** pad 掩码变化计数：SSE 订阅端靠它判断"有没有新状态要推" */
    private static final Object padLock = new Object();
    private static long padSeq = 0;
    /**
     * 【0.1.202】副屏硬件探测结果。副屏自己跑一段短基准后上报，主机只负责收与显示。
     * 用途不是「识别型号」，而是量化「这台设备扛不扛得住 WASM 复古内核」。
     */
    private volatile String probeJson = "{}";
    private volatile String probeSum = "";
    private volatile long probeAt = 0;

    public int fps() { return fps; }
    public int jpegQuality() { return jpegQuality; }

    /** 【0.1.202】副屏硬件探测摘要，给主机界面显示。没上报过时是空串。 */
    public String probeSummary() { return probeSum; }

    /** 距上次上报多少毫秒，-1 表示从没上报过。 */
    public long probeAgeMs() {
        return probeAt == 0 ? -1 : SystemClock.elapsedRealtime() - probeAt;
    }

    /** 宽松数字校验：副屏填的不是合法数字就回退默认，别让整段 /api/state JSON 坏掉。 */
    private static String numStr(String s, String def) {
        if (s == null || s.isEmpty()) return def;
        try {
            Double.parseDouble(s);
            return s;
        } catch (Exception e) {
            return def;
        }
    }

    public void setPerf(int fps, int quality) {
        this.fps = fps < 5 ? 5 : (fps > 60 ? 60 : fps);
        this.jpegQuality = quality < 30 ? 30 : (quality > 95 ? 95 : quality);
    }

    /** 【0.1.288 / P0-3】切画质档（0 流畅 / 1 清晰 / 2 无损 PNG）。越界忽略。 */
    public void setQGrade(int g) {
        if (g < 0 || g > 2) return;
        boolean changed = qGrade != g;
        qGrade = g;
        if (g < 2) jpegQuality = GRADE_JPEG[g];
        // 缓存里是旧档编码出来的帧；不清掉的话，静止的屏（下屏、菜单）会一直重发旧格式，
        // 一条流里就混着 JPEG 和 PNG 两种分片。清空让所有屏按新档重新编一遍。
        if (changed) latestBySid.clear();
    }

    public int qGrade() { return qGrade; }

    public void setKernelInfo(String kernel, String rom) {
        this.kernelLabel = kernel == null ? "" : kernel;
        this.romLabel = rom == null ? "" : rom;
    }

    /** 3DS 密钥/种子状态（由 KeyStore 拼好的 JSON 片段，服务端只负责转发） */
    private volatile String keyJson = "{}";

    public void setKeyInfo(String json) {
        this.keyJson = json == null || json.isEmpty() ? "{}" : json;
    }

    /** 存档根目录（saves/），导入导出都落在这里 */
    private java.io.File saveRoot;

    public void setSaveRoot(java.io.File dir) {
        this.saveRoot = dir;
    }

    private volatile boolean running = true;
    private volatile boolean started;
    private volatile ServerSocket serverSocket;

    public MjpegServer(AssetManager assets) {
        this.assets = assets;
    }

    /** 【1.0.8】复用已有实例时把 assets 换成新 Activity 的，避免旧 Activity 被静态单例钉住。 */
    public void rebindAssets(AssetManager a) {
        if (a != null) this.assets = a;
    }

    /**
     * 【1.0.8】取一个用来跑服务的实例：已经有在跑的就复用它，没有才新建。
     *
     * 主界面重建时（旋转、深色模式、系统回收后重开）如果每次 new 一个新的，同进程就会出现
     * 两个 MjpegServer：新的一个 attachEmulator 挂内核，应答 HTTP 的却是另一个，副屏永远
     * 拿不到画面。所以一律先问 static 单例。
     */
    public static MjpegServer obtain(AssetManager assets) {
        MjpegServer s = instance;
        if (s != null && s.isServing()) {
            s.rebindAssets(assets);
            return s;
        }
        return new MjpegServer(assets);
    }

    /** 这个实例是不是真的在监听（running 只说明「没被叫停」，不代表端口还在手上）。 */
    private boolean isServing() {
        ServerSocket ss = serverSocket;
        return running && ss != null && !ss.isClosed();
    }

    public void attachEmulator(CoreSource core) {
        this.core = core;
    }

    /**
     * 【1.0.8】退出游戏时先打一声招呼：主线程要停帧/存档/拆内核，正在执行的那一拍 stepFrame
     * 会被打断（真机实测返回耗时 1.7–2.6 秒），不该算成 emu-slow。
     * 用「时间窗」而不是一次性标志：拆除流程会先后经过 holdFrames、audio.stop、native release
     * 几个阶段，哪一拍被打断都要覆盖住，窗口结束后再恢复正常判据。
     */
    private volatile long releasingUntil;

    public void markCoreReleasing() {
        releasingUntil = SystemClock.elapsedRealtime() + 3000;
    }

    /**
     * 【1.0.8】先抢端口，抢到了才认领单例，再起线程。
     *
     * 旧写法是无条件 {@code instance = this} 然后由 acceptLoop 去 bind。真机上撞出过这样一幕：
     * 主界面被系统重建一次，同进程就多出一个 MjpegServer（第二个），它把静态 instance 抢走、
     * 端口却 bind 不上（EADDRINUSE，acceptLoop 每 300ms 刷一篇现场记录）。结果是——
     * 第一个实例握着端口、握着内核、在推真帧，但所有 HTTP handler 读的都是第二个实例的字段：
     * /api/state 报 kernel=""，/stream 现场画一张 TestPattern。副屏永远是那张测试图，杀进程才能好。
     *
     * 所以顺序改成 bind → 认领 → 起线程；抢不到端口就整体不起，静态引用留给真正在服务的那个实例。
     */
    public void start() {
        // 【1.0.8】同一实例只起一次：主界面重建时会拿 obtain() 复用实例再调一次 start()，
        // 不挡的话第二次 bind 必然撞自己的端口，白白打一条「启动跳过」。
        synchronized (this) {
            if (started) return;
            started = true;
        }
        if (!bindSocket()) {
            diag("启动跳过：端口 " + PORT + " 已占用（同进程已有服务实例，本实例只做内核不再监听）");
            synchronized (this) {
                started = false;   // 抢占失败不算起过，留给下一次
            }
            return;
        }
        instance = this;
        RemoteAudio.ensureAttached();   // 0.1.137：接上远端音频分发口（不占资源，没客户端就空转）
        Thermo.listenStatus();          // 0.1.145+lib27：热状态一变就落一条日志（最早的降频信号）
        Thread producer = new Thread(this::produceFrames, "frame-producer");
        producer.setDaemon(true);
        producer.start();
        emuThread = new Thread(this::emuClock, "emu-clock");
        emuThread.setDaemon(true);
        emuThread.start();
        Thread acceptor = new Thread(this::acceptLoop, "http-acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
        Thread watchdog = new Thread(this::watchdog, "emu-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        // 0.1.144+lib26：死连接回收（客户端计数只增不减的老毛病）
        Thread reaper = new Thread(this::reapConns, "conn-reaper");
        reaper.setDaemon(true);
        reaper.start();
    }

    /** 只负责把监听 socket 建起来；端口被占返回 false，并把原因留在 lastBindError 里。 */
    private boolean bindSocket() {
        try {
            serverSocket = new ServerSocket(PORT, 128);
            // 【0.1.325】backlog 从默认 50 提到 128：页面一次加载会并发拉
            // html/js/css/webm/若干 api，50 的队列在慢机器上会被打满，
            // 表现就是「新标签页转圈十几秒才出来」。
            lastBindError = null;
            return true;
        } catch (IOException e) {
            serverSocket = null;
            lastBindError = e;
            return false;
        }
    }

    /** 【1.0.8】最近一次 bind 失败的原因（没失败过就是 null）。诊断页用来解释「服务为什么没起来」。 */
    private volatile IOException lastBindError;

    public String bindErrorText() {
        IOException e = lastBindError;
        return e == null ? "" : String.valueOf(e.getMessage());
    }

    private volatile long lastTickAt = SystemClock.elapsedRealtime();
    private volatile long lastSlowLog = 0;
    private volatile long lastPerfStage = 0;
    /** 【0.1.218】副屏端 clientlog 回传限速 */
    private volatile long lastClientLogAt = 0;
    /** 【0.1.325】/api/key 诊断限速 */
    private volatile long lastKeyLogAt = 0;

    /** 最近一次跑完一帧的时刻（elapsedRealtime）。界面用它判断内核是否已经卡死。 */
    public long lastTickAt() {
        return lastTickAt;
    }

    private Thread emuThread;

    /** 屏幕是否在亮（熄屏后进程会被冻结，不能拿「没推帧」当卡死）。 */
    private static boolean isScreenOn() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager)
                    DualPaneApp.context().getSystemService(android.content.Context.POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (Throwable ignored) {
            return true;
        }
    }

    /**
     * 看门狗：模拟时钟 3 秒没推进就记一份现场（带 emu-clock 线程的栈）。
     *
     * 之前的「画面定住、帧号不动」只能靠猜——是线程死了、卡在 JNI、还是被 GC 拖住，
     * 现场一份栈都没有。现在卡住时会把栈写进 crash-*.txt，导出就能看到卡在哪一行。
     */
    private void watchdog() {
        long lastLog = 0;
        while (running) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
            long idle = SystemClock.elapsedRealtime() - lastTickAt;
            // 熄屏时 Android 会把这个进程冻住（App Freezer），emu-clock 与看门狗一起停摆，
            // 亮屏回来必然读到十几秒的 idle —— 那不是卡死，是进程被冻过。2026-12-11 踩过：
            // 锁屏十几分钟后误报一条 emu-stall（内核帧号=0 也照报），白记一份崩溃现场。
            if (!isScreenOn()) {
                lastTickAt = SystemClock.elapsedRealtime();
                lastLog = System.currentTimeMillis();
                continue;
            }
            if (idle > 3000 && System.currentTimeMillis() - lastLog > 5000) {
                lastLog = System.currentTimeMillis();
                Runtime rt = Runtime.getRuntime();
                String detail = "emu-clock 已 " + idle + "ms 没有推进一帧\n"
                        + "内核帧号=" + frameIndex.get()
                        + " 客户端=" + clients.get()
                        + " 堆已用=" + ((rt.totalMemory() - rt.freeMemory()) / 1048576) + "MB"
                        + " 堆上限=" + (rt.maxMemory() / 1048576) + "MB";
                // 【0.1.171】3DS 卡死（画面静止但没崩）时补一份内核侧探针：
                // 最近 64 次同步请求 + tick/GPU 流量，否则崩溃包里只有「没崩」这一条信息。
                try {
                    String probe = Emulator3DS.stallProbe();
                    if (probe != null && !probe.isEmpty()) {
                        detail += "\n3DS 卡死探针：\n" + probe;
                    }
                } catch (Throwable ignored) {
                }
                CrashLog.watch("emu-stall", detail, emuThread);
            }
        }
    }

    /**
     * 模拟时钟：固定 60Hz 推进内核，与推流帧率彻底解耦。
     *
     * 以前「推一帧 = 跑一帧」，把模拟速度绑在 fps 上（默认 30），DS 实体是 59.83Hz，
     * 于是游戏只跑半速——真机上的「很卡」和菜单光标一格一格跳，都是这个造成的。
     * 现在内核按 60Hz 跑，推流想多少帧就多少帧，只是少编几张图。
     */
    private void emuClock() {
        // 这条线程就是「模拟器的心脏」，被后台活抢占一点，NDS（CPU 软渲染）立刻掉帧、
        // 音频供给跟着断，听起来就是拖长不连贯。给到 DISPLAY 级，别让普通线程抢走时间片。
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
        } catch (Throwable ignored) {
        }
        // 之前用 1000/60 = 16（整数截断），实际推成 62.5Hz，比真机快 4%，
        // 音频越攒越多直到爆缓冲。改成纳秒绝对值，60.0Hz。
        final long periodNanos = 16_666_667L;
        long next = SystemClock.elapsedRealtimeNanos();
        while (running) {
            CoreSource c = core;
            if (c == null || !c.isReady()) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    return;
                }
                next = SystemClock.elapsedRealtimeNanos();
                lastTickAt = SystemClock.elapsedRealtime();
                continue;
            }
            long t0 = SystemClock.elapsedRealtime();
            try {
                c.stepFrame();
                diagTicks.incrementAndGet();
            } catch (Throwable e) {
                CrashLog.note("emu-clock", e);
            }
            long t1 = SystemClock.elapsedRealtime();
            lastTickAt = t1;
            long cost = t1 - t0;
            // 【1.0.8】退出游戏那一拍不算慢帧：releaseEmulator() 可能在 stepFrame() 执行途中
            // 把内核摘掉，native 侧被打断后 step 返回能到 2.6 秒，旧逻辑会把它当成 emu-slow
            // 现场记一笔（真机 logcat 里误导过一次，误以为内核卡死）。内核换了/服务停了就直接下一轮。
            if (!running || core != c) {
                next = SystemClock.elapsedRealtimeNanos();
                continue;
            }
            // 【1.0.8】主线程这一段正在停帧/存档/拆内核（退出游戏）：step 被打断的耗时不是卡顿。
            if (SystemClock.elapsedRealtime() < releasingUntil) {
                next = SystemClock.elapsedRealtimeNanos();
                continue;
            }
            // 【0.1.134+lib4】每 5 秒往阶段日志落一行性能快照。崩溃包只收集 boot-trace /
            // 内核阶段日志，logcat 拿不到，所以「越玩越卡」以前只能靠猜。
            long nowMs = System.currentTimeMillis();
            if (nowMs - lastPerfStage > 5000) {
                lastPerfStage = nowMs;
                Runtime rt = Runtime.getRuntime();
                BootTrace.stage(DualPaneApp.context(),
                        "perf " + PerfProbe.dump() + Thermo.summary()
                                + " 堆=" + ((rt.totalMemory() - rt.freeMemory()) / 1048576)
                                + "/" + (rt.maxMemory() / 1048576) + "MB"
                                + " 客户端=" + clients.get()
                                // 【0.1.216】把编码的放大倍率与耗时直接写进快照：
                                // 「连过副屏之后变卡」到底是放大编码还是内核，看这两个数就分得开
                                + " 视口=" + viewW + "x" + viewH + " 缩放=" + lastScale
                                + "x 编码=" + diagEncMs + "ms"
                                // 【0.1.218】WebRTC 原来在日志里完全隐身：副屏走 RTC 时
                                // 「客户端=0」会被误读成没人看，其实 RTC 那路一直在推
                                + " " + WebRtcBridge.summary());
                // 0.1.194：把「内核到底有没有在推进」写成时间线，卡住时能看出是从哪一刻停的
                diag("emu 累计=" + diagTicks.get() + " 单帧=" + cost + "ms 客户端=" + clients.get()
                        + " 前台=" + diagUiForeground
                        + " 去重 跳过=" + diagSkip.get() + " 发=" + diagSent.get());
            }
            if (cost > 800) {
                // 单帧超过 800ms：不是掉帧，是这一步卡住了。记一次现场，限频。
                long now = System.currentTimeMillis();
                if (now - lastSlowLog > 5000) {
                    lastSlowLog = now;
                    CrashLog.watch("emu-slow", "单次 stepFrame 耗时 " + cost + "ms（正常应 ≤ 17ms）"
                            + "\n" + PerfProbe.dump() + Thermo.summary(), emuThread);
                    // 【0.1.160】顺手让内核抓一份 CPU 现场：帧号不一定撞上常规采样点，
                    // 不强制抓的话最容易漏掉的正是「卡住的那一帧」。
                    try {
                        io.dualpane.app.EmulatorCore.probeNow();
                    } catch (Throwable ignored) {
                    }
                }
            }
            next += periodNanos;
            long nowNanos = SystemClock.elapsedRealtimeNanos();
            if (next < nowNanos - periodNanos * 4) {
                // 落后 4 帧以上就别追了：追帧会把音频挤成一股，不如从当前时间重新起步
                next = nowNanos;
            }
            long sleepNanos = next - SystemClock.elapsedRealtimeNanos();
            if (sleepNanos > 500_000L) {
                // 留不到 1ms 就不睡了，直接进下一轮（避免 Thread.sleep(0) 变成纯忙等）
                try {
                    Thread.sleep(sleepNanos / 1_000_000L);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        // 【1.0.8】停了就不再是「当前服务实例」，免得 obtain() 复用一个已经关掉端口的空壳
        if (instance == this) instance = null;
    }

    public boolean isRunning() { return running; }

    public byte[] frameFor(String sid) {
        byte[] f = latestBySid.get(sid);
        if (f != null) return f;
        // 落回主屏：没有内核时是测试图案，有内核时是第一块屏
        byte[] primary = latestBySid.get(core != null && core.isReady() ? core.primarySid() : "nds.top");
        return primary;
    }

    public long frameCount() { return frameIndex.get(); }
    public int clientCount() { return clients.get(); }

    /** 当前服务实例（没启动时为 null）。给 LayoutSpec 判「有没有副屏」用 */
    public static MjpegServer current() { return instance; }
    public long lastTouchTime() { return lastTouchAt.get(); }
    public float lastTouchX() { return lastTouchX; }
    public float lastTouchY() { return lastTouchY; }

    private void produceFrames() {
        // 【0.1.224】推流压图是纯 CPU 活，绝不能让它的时间片优先于模拟器（emu-clock 是 DISPLAY 级）。
        // 以前用默认优先级，投屏一开就等于和模拟器平起平坐地抢核，3DS 被压到 0.3 倍速。
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE);
        } catch (Throwable ignored) {
        }
        long next = System.currentTimeMillis();
        while (running) {
            // 【0.1.216】没有副屏在看就完全不编码。
            // 以前这里无条件按 60fps 给两块屏出图，而且用的是「上一次上报的视口」——
            // 那块副屏（车机 1440 宽）上报过之后 viewW 就一直留着，于是主机即便一条流
            // 都没有（客户端=0），也仍然每帧把 400×240 放大到 1200×720 再压 JPEG×2 份，
            // 白白吃掉几十毫秒 CPU：3DS 就是这么从 60 帧掉到 13 帧的，跟你开没开加速无关。
            // 没人看就不出图，副屏一连上来生产者自己就恢复。
            if (clients.get() <= 0) {
                if (!producerIdle) {
                    producerIdle = true;
                    // 【0.1.270】暂停时把「编码」耗时清零：以前留着上一批的旧值，
                    // perf 角标上一直挂个「编码=12ms」，看的时候会误以为是当前开销。
                    diagEncMs = 0;
                    diag("帧生产 暂停：没有副屏在看（视口=" + viewW + "x" + viewH + "）");
                }
                next = System.currentTimeMillis();
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    return;
                }
                continue;
            }
            if (producerIdle) {
                producerIdle = false;
                diag("帧生产 恢复：客户端=" + clients.get() + " 视口=" + viewW + "x" + viewH);
            }
            try {
                encodeFrames();
            } catch (Throwable e) {
                // 编码线程是 daemon 线程，异常跑出去会被系统的默认 handler 当成
                // 未捕获异常，直接把整个进程结束掉。这里吞掉并记一笔，掉一帧无所谓。
                CrashLog.note("frame-producer", e);
            }
            next += 1000L / Math.max(fps, 1);
            long sleep = next - System.currentTimeMillis();
            if (sleep < 1) {
                next = System.currentTimeMillis();
                sleep = 1;
            }
            try {
                Thread.sleep(sleep);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** 每次推一帧：内核态时同时产出上、下两屏。帧由 emuClock 推进，这里只编码。 */
    private void encodeFrames() {
        // 先取局部快照：重载 ROM 时主线程会把 core 置空，
        // 直接连用字段的话，判空之后、调用之前就可能变成 null（0.1.16 在真机上就是这么崩的）。
        CoreSource c = core;
        if (c != null && c.isReady()) {
            int frame = c.frameIndex();
            if (frame < 0) return;
            frameIndex.set(frame);
            long tEnc = SystemClock.elapsedRealtime();
            diagEncGapMs = diagLastEncAt == 0 ? 0 : tEnc - diagLastEncAt;
            diagLastEncAt = tEnc;
            // 【0.1.224】内核这一拍没出新帧就整批不压：客户端看到的只可能是上一帧，
            // 压一次是把完全相同的像素重新跑一遍 JPEG（实测每批 8–12ms，30 批/秒就是半个核）。
            // 静默超过 KEEPALIVE_MS 才强制重压一次，保证连接上还有「真编码」后的新鲜帧。
            boolean noNewFrame = frame == lastEncodedFrame
                    && tEnc - lastEncodedAt < KEEPALIVE_MS;
            // 只压真正有人在看的那几块屏：副屏页一次只订一块（上屏或下屏），
            // 以前两屏都压，等于每条流多付一倍 CPU。
            java.util.Set<String> wanted = subscribedSids();
            if (!wanted.isEmpty()) {
                // 订阅的屏当前不存在（比如页面还记着上一款内核的 sid）→ 退回「全都压」，绝不把流饿死
                wanted.retainAll(java.util.Arrays.asList(c.sids()));
                if (wanted.isEmpty()) wanted = Collections.emptySet();
            }
            if (noNewFrame) {
                diagNoNewFrame.incrementAndGet();
            } else {
            for (String sid : c.sids()) {
                if (!wanted.isEmpty() && !wanted.contains(sid)) continue;
                // 第一次出帧前内核可能还没产出位图（nativeFrameCopy 返回 0 时 stepFrame 直接返回），
                // 这里不能直接 compress：Bitmap 为 null 时会抛 NPE，把整个推流线程打死（0.1.39 真机就是这么死的）。
                android.graphics.Bitmap bmp = c.frame(sid);
                if (bmp != null) {
                    FlashMark.apply(bmp);
                    long nowSid = SystemClock.elapsedRealtime();
                    // 【0.1.213】整帧去重改成双缓冲，不再每拍分配新位图（见 SnapBuf 注释）。
                    // 内核很可能复用同一块 Bitmap，所以必须画到自己的缓冲里再比。
                    SnapBuf sb = snapBufs.get(sid);
                    if (sb == null) {
                        sb = new SnapBuf();
                        snapBufs.put(sid, sb);
                    }
                    if (sb.scratch == null || sb.scratch.getWidth() != bmp.getWidth()
                            || sb.scratch.getHeight() != bmp.getHeight()) {
                        try {
                            sb.scratch = android.graphics.Bitmap.createBitmap(
                                    bmp.getWidth(), bmp.getHeight(),
                                    android.graphics.Bitmap.Config.ARGB_8888);
                        } catch (Throwable oom) {
                            sb.scratch = null;
                        }
                    }
                    boolean same = false;
                    if (sb.scratch != null) {
                        try {
                            new android.graphics.Canvas(sb.scratch).drawBitmap(bmp, 0, 0, snapPaint);
                            same = sb.prev != null && sb.scratch.sameAs(sb.prev);
                        } catch (Throwable ignored) {
                            same = false;
                        }
                    }
                    Long sentAt = lastSentSidAt.get(sid);
                    boolean keepAlive = sentAt == null || nowSid - sentAt >= KEEPALIVE_MS;
                    if (same && !keepAlive) {
                        // 画面一个像素都没变：不压缩、不替换 latestBySid，下游那条流一个字节都不发
                        diagSkip.incrementAndGet();
                        continue;
                    }
                    latestBySid.put(sid, compressForStream(bmp, sid));
                    diagFrameAt.put(sid, nowSid);
                    if (same) {
                        // keepAlive 重发：像素没变，prev 已经就是这帧，不用换缓冲
                    } else if (sb.scratch != null) {
                        // 交换双缓冲：scratch 里是这一帧，它变成下一次要对比的 prev
                        android.graphics.Bitmap t = sb.prev;
                        sb.prev = sb.scratch;
                        sb.scratch = t;
                    }
                    lastSentSidAt.put(sid, nowSid);
                    diagSent.incrementAndGet();
                }
            }
            lastEncodedFrame = frame;
            lastEncodedAt = tEnc;
            }
            long costEnc = SystemClock.elapsedRealtime() - tEnc;
            diagEncMs = costEnc;
            if (costEnc > diagEncMaxMs) diagEncMaxMs = costEnc;
            // 编码单批次超过 200ms 说明推流线程被抢得厉害（软渲染吃满 CPU 的典型现场）
            if (costEnc > 200 && SystemClock.elapsedRealtime() - diagLastEncLog > 5000) {
                diagLastEncLog = SystemClock.elapsedRealtime();
                diag("enc 慢 单批=" + costEnc + "ms 帧号=" + frame + " 客户端=" + clients.get()
                        + " 前台=" + diagUiForeground);
            }
            WebRtcBridge.feed(c);
            return;
        }
        frameIndex.incrementAndGet();
        byte[] test = pattern.nextFrame(frameIndex.get(), quality());
        latestBySid.put("nds.top", test);
        latestBySid.put("nds.bottom", test);
    }

    /**
     * 【0.1.224】当前有哪几块屏真的有人订：返回空集 = 都要压（老客户端没带 sid / 订了 both）。
     */
    private java.util.Set<String> subscribedSids() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            for (Conn c : conns) {
                String sd = c.sid;
                if (sd == null || sd.isEmpty() || "both".equals(sd)) return Collections.emptySet();
                out.add(sd);
            }
        } catch (Throwable ignored) {
            return Collections.emptySet();
        }
        return out;
    }

    private byte[] compress(android.graphics.Bitmap bmp) {
        jpegOut.reset();
        // 【0.1.288 / P0-3】无损档走 PNG：像素画放大到大屏时，JPEG 的块效应会被一起放大，
        // PNG 逐像素无损（单帧大 3~6 倍，只给手动开启用）。jpegOut 只是复用的字节缓冲，名字保留。
        if (qGrade == 2) {
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, jpegOut);
        } else {
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality(), jpegOut);
        }
        return jpegOut.toByteArray();
    }

    /**
     * 分片 MIME 按帧字节判，不按档位猜：
     * 无损档下绝大多数帧是 PNG（魔数 89 50 4E 47），但「没载 ROM 时的测试图案」这条老链路
     * 出的是预先压好的 JPEG，按档位声明会让副屏按 PNG 解 JPEG，直接黑屏。
     */
    private static String mimeOf(byte[] frame) {
        if (frame != null && frame.length > 8 && (frame[0] & 0xFF) == 0x89
                && frame[1] == 'P' && frame[2] == 'N' && frame[3] == 'G') {
            return "image/png";
        }
        return "image/jpeg";
    }

    /** 实际压图用的质量：有线连过来的副屏直接抬到 92（用户手动调到更高则听用户的）。 */
    private int quality() {
        return wiredPeer ? Math.max(jpegQuality, WIRED_MIN_QUALITY) : jpegQuality;
    }

    /** MJPEG 专用：按副屏上报的像素宽选放大倍数，平滑放大后再压 JPEG。 */
    private byte[] compressForStream(android.graphics.Bitmap bmp, String sid) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        // T10-1：sendScale=1 时主机只发原生帧，放大交给副屏
        if (sendScale <= 1) {
            lastScale = 1;   // 【0.1.217】perf 里要如实显示「没放大」，别留着上次的值误导排查
            return compress(bmp);
        }
        int s = pickScale(w, h, sid);
        lastScale = s;
        // 宽屏 3DS 的上屏是 800×240，本身已经够大，再放大只是白烧带宽
        if (s <= 1 || w > 640) return compress(bmp);
        int uw = w * s;
        int uh = h * s;
        try {
            if (upBuf == null || upBuf.getWidth() != uw || upBuf.getHeight() != uh) {
                upBuf = android.graphics.Bitmap.createBitmap(uw, uh,
                        android.graphics.Bitmap.Config.ARGB_8888);
            }
            upCanvas.setBitmap(upBuf);
            upCanvas.drawBitmap(bmp, null, new android.graphics.Rect(0, 0, uw, uh), upPaint);
            return compress(upBuf);
        } catch (Throwable t) {
            return compress(bmp);
        }
    }

    /**
     * 选放大倍数：够副屏的物理像素就行，多给是浪费带宽。
     * 没上报（或上报过期）时退回默认 2 倍，保持 lib14 的表现。
     */
    private int pickScale(int w, int h) {
        return pickScale(w, h, null);
    }

    /**
     * 【1.0.9 / #246】带 sid 的版本：按「订阅这块屏的副屏」里最大的目标宽度选倍数。
     * sid 为 null（诊断/兼容路径）时仍按全局最近一次上报，行为与老版本一致。
     */
    private int pickScale(int w, int h, String sid) {
        int tw = (sid == null) ? viewW : targetWidthFor(sid);
        // 上报只在打开/转屏/切模式时发生，不设过期——过期退回 2 倍会让大屏莫名其妙变糊
        if (tw <= 0) return MJPEG_UPSCALE;
        int s = (int) Math.ceil(tw / (double) w);
        if (s < 1) s = 1;
        if (s > 3) s = 3;
        // 总像素封顶：1200×720 已经很够看，再大就是拿带宽换心理安慰；有线时放宽到 200 万
        long cap = wiredPeer ? VIEW_PIXEL_CAP_WIRED : VIEW_PIXEL_CAP;
        while (s > 1 && (long) (w * s) * (h * s) > cap) s--;
        return s;
    }

    /**
     * 判断对端是不是走 USB 网络共享进来的：
     * 一是经典网段（Android 共享给电脑通常是 192.168.42.x，Windows 的 ICS 是 192.168.137.x），
     * 二是同网段比对——只要对端地址落在某个 rndis/usb 网卡的子网里，就算有线。
     */
    private static boolean isWiredPeer(InetAddress peer) {
        if (!(peer instanceof Inet4Address)) return false;
        String ip = peer.getHostAddress();
        if (ip == null) return false;
        if (ip.startsWith("192.168.42.") || ip.startsWith("192.168.137.")
                || ip.startsWith("192.168.49.")) {
            return true;
        }
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = (nif.getName() + " " + nif.getDisplayName()).toLowerCase(Locale.ROOT);
                boolean usbLike = name.contains("rndis") || name.contains("usb")
                        || name.contains("rmnet_usb") || name.contains("ncm");
                if (!usbLike) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    InetAddress local = ia.getAddress();
                    if (!(local instanceof Inet4Address)) continue;
                    if (sameSubnet(local, peer, ia.getNetworkPrefixLength())) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean sameSubnet(InetAddress a, InetAddress b, int prefixLen) {
        byte[] x = a.getAddress();
        byte[] y = b.getAddress();
        if (x.length != 4 || y.length != 4) return false;
        int bits = prefixLen <= 0 ? 24 : Math.min(prefixLen, 32);
        int full = bits / 8;
        for (int i = 0; i < full; i++) {
            if (x[i] != y[i]) return false;
        }
        int rem = bits % 8;
        if (rem == 0) return true;
        int mask = (0xFF << (8 - rem)) & 0xFF;
        return (x[full] & mask) == (y[full] & mask);
    }

    private void acceptLoop() {
        // 【1.0.8】首次监听已在 start() 里 bind 好了（见那里的注释），这里只管 accept。
        // 只有「改端口」这条正常路径会让 socket 变成 null —— setPort() 主动 close 掉旧 socket，
        // 这里捕获 IOException 后用新端口重绑。
        int failStreak = 0;
        while (running) {
            ServerSocket ss = serverSocket;
            if (ss == null) {
                if (!bindSocket()) {
                    failStreak++;
                    // 旧写法每 300ms 打一整篇现场记录，真机上把日志刷爆过；这里只在第一次说一句
                    if (failStreak == 1) {
                        diag("监听失败：端口 " + PORT + " 被占用，稍后重试（原因：" + bindErrorText() + "）");
                        CrashLog.note("http-acceptor", lastBindError);
                    }
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    continue;
                }
                failStreak = 0;
                continue;
            }
            try {
                while (running) {
                    Socket socket = ss.accept();
                    // 【0.1.325】并发上限：每条连接一个线程，攒到上千条就会把线程/内存吃光，
                    // 到那时候连 accept 都排不上。超限的连接立刻回 503 关掉，不占线程。
                    if (connCount.incrementAndGet() > MAX_CONNS) {
                        connCount.decrementAndGet();
                        try {
                            OutputStream o = socket.getOutputStream();
                            o.write(("HTTP/1.1 503 Service Unavailable\r\n"
                                    + "Content-Length: 4\r\nConnection: close\r\n\r\nbusy")
                                    .getBytes(StandardCharsets.UTF_8));
                            o.flush();
                        } catch (Throwable ignored) {
                        }
                        try {
                            socket.close();
                        } catch (Throwable ignored) {
                        }
                        diag("并发满 拒连 当前=" + connCount.get() + "/" + MAX_CONNS);
                        continue;
                    }
                    Thread t = new Thread(() -> handle(socket), "conn");
                    t.setDaemon(true);
                    try {
                        t.start();
                    } catch (Throwable e) {
                        // 线程起不来（OOM）也要把计数减回去，否则配额会被「假连接」吃满
                        connCount.decrementAndGet();
                        try {
                            socket.close();
                        } catch (Throwable ignored) {
                        }
                        diag("conn 线程起不来：" + e);
                    }
                }
            } catch (Throwable e) {
                // 【0.1.325】这里以前只 catch IOException。若 accept 之后 new Thread/start 抛出
                // Error（线程耗尽/OOM），Error 会直接冲出整个 acceptLoop，**acceptor 线程就此死掉**，
                // 监听 socket 还开着但再也没人 accept —— 现象正是「PC/浏览器连 8080 一律超时、
                // 只有 force-stop 重开才好」。现在一律兜住，打一条诊断，外层 while 会重开监听。
                if (!running) break;
                diag("监听重开：端口=" + PORT + "（" + e + "）");
                try {
                    CrashLog.note("http-acceptor", e);
                } catch (Throwable ignored) {
                }
            } finally {
                try {
                    ss.close();
                } catch (IOException ignored) {
                }
                if (serverSocket == ss) serverSocket = null;
            }
            if (!running) break;
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** 改端口并重开监听；非法值直接忽略（返回 false）。 */
    public boolean setPort(int port) {
        if (port < PORT_MIN || port > PORT_MAX || port == PORT) return false;
        PORT = port;
        try {
            ServerSocket ss = serverSocket;
            if (ss != null) ss.close();
        } catch (IOException ignored) {
        }
        return true;
    }

    public int port() { return PORT; }

    private void handle(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            // 【0.1.325】请求头/请求体读一个上限，慢速或半开连接不许永久占线程。
            // /stream、/ws* 这些长连接在进分支前会重置成 0（见下方）。
            try {
                socket.setSoTimeout(REQ_READ_TIMEOUT_MS);
            } catch (Throwable ignored) {
            }
            InputStream in = socket.getInputStream();
            String requestLine = readLine(in);
            if (requestLine == null) { socket.close(); return; }

            int contentLength = 0;
            String upgrade = null;
            String wsKey = null;
            String rangeHeader = null;
            String uaHdr = null;
            String cookieHdr = null;
            /** 【0.1.319】对等请求带过来的设备 ID（受控接口用它查白名单） */
            String peerHdr = null;
            while (true) {
                String header = readLine(in);
                if (header == null || header.isEmpty()) break;
                String lower = header.toLowerCase();
                if (lower.startsWith("content-length:")) {
                    contentLength = Integer.parseInt(header.substring(15).trim());
                } else if (lower.startsWith("user-agent:")) {
                    uaHdr = header.substring(11).trim();
                } else if (lower.startsWith("cookie:")) {
                    cookieHdr = header.substring(7).trim();
                } else if (lower.startsWith("upgrade:")) {
                    upgrade = header.substring(8);
                } else if (lower.startsWith("sec-websocket-key:")) {
                    wsKey = header.substring(18);
                } else if (lower.startsWith("range:")) {
                    rangeHeader = header.substring(6).trim();
                } else if (lower.startsWith("x-dp-peer:")) {
                    peerHdr = header.substring(10).trim();
                }
            }

            String path = requestLine.split(" ")[1];
            OutputStream out = socket.getOutputStream();

            // 这条连接是不是从 USB 网络共享来的：决定压图质量与放大上限。
            // 一帧 JPEG 是所有副屏共用的，所以只能取"最近主用通道"：有线进来就锁定有线，
            // 断开后 15 秒内仍有有线连接就不降级（页面每 900ms 会轮询 /api/perf，等于心跳）。
            try {
                long now = System.currentTimeMillis();
                if (isWiredPeer(socket.getInetAddress())) {
                    wiredPeer = true;
                    wiredAt = now;
                } else if (now - wiredAt > 15_000) {
                    wiredPeer = false;
                }
            } catch (Throwable ignored) {
            }

            if (path.startsWith("/ws-audio") && WsStreamer.isWebSocket(upgrade) && wsKey != null) {
                // 【0.1.325】长连接：把请求期的读超时撤掉，否则副屏静置一会儿就会被自己掐断
                try { socket.setSoTimeout(0); } catch (Throwable ignored) {}
                // 0.1.137：副屏声音。裸 PCM 二进制帧，先发一条 JSON 头说明采样率/声道。
                WsStreamer.handshake(out, wsKey);
                RemoteAudio.get().accept(out);
            } else if (path.startsWith("/ws") && WsStreamer.isWebSocket(upgrade) && wsKey != null) {
                try { socket.setSoTimeout(0); } catch (Throwable ignored) {}
                WsStreamer.handshake(out, wsKey);
                WsStreamer.pump(out, this, resolveSid(path), in);
            } else if (path.startsWith("/pick")) {
                // 【0.1.296】导航页：UA 认不出时先给这一页让用户自己点，避免「猜错就白屏」。
                // 点过的目标写进 cookie（dp_last=序号），下次再进 /pick 直接跳过去；
                // 想重新看菜单走 /pick?menu=1（pad-legacy 页脚和 rtc.html 抽屉里都挂了入口）。
                boolean forceMenu = path.indexOf("menu=1") >= 0;
                String last = cookieValue(cookieHdr, "dp_last");
                String target = pickTarget(last);
                if (!forceMenu && target != null) {
                    respondRedirect(out, target, null);
                } else {
                    serveHtml(out, "web/pick.html");
                }
            } else if (path.startsWith("/go")) {
                // 【0.1.296】导航页里每一行的出口：只认 /pick 白名单里的序号，不接任意路径（防开放重定向）。
                // p=0 表示「回到自动」：清掉 cookie 再按 UA 分一次，否则 / → /pick → / 会死循环。
                int idx = -1;
                String pv = queryParam(path, "p");
                try {
                    if (pv != null) idx = Integer.parseInt(pv);
                } catch (NumberFormatException ignored) {
                }
                if (idx < 0 || idx >= PICK_PATHS.length) idx = 0;
                String to = PICK_PATHS[idx];
                String cookie = (idx == 0)
                        ? "dp_last=; Path=/; Max-Age=0"
                        : "dp_last=" + idx + "; Path=/; Max-Age=31536000";
                respondRedirect(out, to, cookie);
            } else if (path.startsWith("/rtc-page")) {
                serveHtml(out, "web/rtc.html");
            } else if (path.startsWith("/api/rtc/offer")) {
                byte[] body = readBody(in, contentLength);
                // 0.1.138：cid 标记「同一个副屏页」，让多块副屏能同时在线；
                // 同一页切上/下屏复用 cid，只顶掉自己那一路。
                String cid = queryParam(path, "cid");
                String sdp = WebRtcBridge.answer(cid, resolveSid(path),
                        new String(body, StandardCharsets.UTF_8));
                if (sdp == null) {
                    out.write(("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 9\r\nConnection: close\r\n\r\nrtc error")
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } else {
                    respond(out, "text/plain; charset=utf-8", sdp.getBytes(StandardCharsets.UTF_8));
                }
            } else if (path.startsWith("/api/clientlog")) {
                // 【0.1.218】副屏端的事件环回传到主机日志（前缀「副屏:」），
                // 这样用户只导出主机一份日志，就能看到端上的协议选择/重连/帧到达
                byte[] body = readBody(in, contentLength);
                String txt = new String(body, StandardCharsets.UTF_8);
                if (txt.length() > 4000) txt = txt.substring(0, 4000);
                long now = System.currentTimeMillis();
                if (now - lastClientLogAt > 800) {   // 限速：端上每 10 秒一条，别让它刷屏
                    lastClientLogAt = now;
                    for (String line : txt.split("\n")) {
                        String t = line.trim();
                        if (t.isEmpty()) continue;
                        // 【0.1.219】上一版只写进 diag 内存环，而用户导出的日志只带
                        // BootTrace.stage —— 所以端上事件一条都没进日志。这里改走 stage。
                        BootTrace.stage(DualPaneApp.context(), "副屏: " + t);
                    }
                }
                respond(out, "text/plain; charset=utf-8", "ok".getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/apk")) {
                // 副屏客户端安装包的信息：页面拿来显示版本，也用来提示「主机换了新包」
                String name = apkPath == null ? "" : new java.io.File(apkPath).getName();
                long size = 0;
                if (apkPath != null) {
                    java.io.File f = new java.io.File(apkPath);
                    if (f.isFile()) size = f.length();
                }
                respond(out, "application/json", ("{\"ok\":" + (apkPath != null)
                        + ",\"name\":\"" + jsonEscape(name) + "\""
                        + ",\"ver\":\"" + jsonEscape(apkVer) + "\""
                        + ",\"code\":" + apkCode
                        + ",\"size\":" + size
                        + "}").getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/apk")) {
                serveApk(out, rangeHeader);
            } else if (path.startsWith("/asset/")) {
                // 副屏共用脚本（T10-2 的三档渲染逻辑），只放 assets/web/ 下的平铺文件名
                String name = path.substring("/asset/".length());
                int qm = name.indexOf('?');
                if (qm >= 0) name = name.substring(0, qm);
                if (!name.matches("[A-Za-z0-9._-]{1,40}")) {
                    notFound(out, "bad asset name");
                } else {
                    byte[] data = readAsset("web/" + name);
                    String ct = name.endsWith(".js")
                            ? "application/javascript; charset=utf-8"
                            : (name.endsWith(".css") ? "text/css; charset=utf-8"
                            // 【0.1.322】屏幕常亮的兜底视频：给对 type，某些浏览器拿
                            // application/octet-stream 会拒绝播放
                            : name.endsWith(".webm") ? "video/webm"
                            : name.endsWith(".mp4") ? "video/mp4"
                            : "application/octet-stream");
                    respond(out, ct, data);
                }
            } else if (path.startsWith("/__api/save-builtin") || path.startsWith("/__api/import-builtin")) {
                // 【0.1.200】这两个接口是主机 WebView 的桥接，副屏上没有实现。
                // 明确回失败，避免页面把 404 当成网络错误弹一堆提示。
                respond(out, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"副屏本地模式不提供存档\"}".getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/snap")) {
                // 【0.1.291 / P0-7 续】单帧 JPEG：老浏览器不吃 multipart MJPEG 时的兜底，
                // 页面每 N 毫秒换一次 src 就成了「幻灯片」看画面，任何浏览器都能显示。
                handleSnap(out, path);
            } else if (path.startsWith("/stream")) {
                // 【0.1.325】MJPEG 是长连接（服务端只写不读，断连靠 conn-reaper 探测），
                // 必须撤掉请求期的读超时，否则每 15 秒会被自己掐一次。
                try { socket.setSoTimeout(0); } catch (Throwable ignored) {}
                // 连流时顺手带上副屏的像素宽高（/stream?sid=..&w=..&h=..），出第一帧就是对的分辨率；
                // 0.1.192 起还带 cid，服务端据此把同一台副屏的旧流顶掉
                noteViewport(path);
                streamMjpeg(socket, out, in, resolveSid(path), queryParam(path, "cid"), streamGap(path));
            } else if (path.startsWith("/api/time")) {
                // 0.1.138：给副屏做时钟对齐（延迟标尺/音画同步都靠它）
                respond(out, "text/plain; charset=utf-8",
                        String.valueOf(android.os.SystemClock.elapsedRealtime()).getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/flash")) {
                readBody(in, contentLength);
                FlashMark.request();
                respond(out, "text/plain; charset=utf-8", "ok".getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/device/hello")) {
                String form = new String(readBody(in, contentLength), StandardCharsets.UTF_8);
                respond(out, "application/json; charset=utf-8",
                        Devices.handleHello(form).getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/device/role")) {
                String form = new String(readBody(in, contentLength), StandardCharsets.UTF_8);
                respond(out, "application/json; charset=utf-8",
                        Devices.handleRole(form).getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/device/kick")) {
                String form = new String(readBody(in, contentLength), StandardCharsets.UTF_8);
                String id = queryParam("?" + form, "id");
                respond(out, "application/json; charset=utf-8",
                        Devices.kick(id).getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/devices")) {
                respond(out, "application/json; charset=utf-8",
                        Devices.listJson().getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/pad-page")) {
                // 【0.1.315】纯手柄入口按内核分流。pad.html 是 ES6（pointer/fetch），Wii U / PSV /
                // IE 时代的内核进去就是白屏；这类 UA（含认不出的）一律给兼容版的纯手柄档。
                // 最坏情况只是少几项新特性，但一定能用——这正是老设备兜底的原则。
                // ?player= 两边同名，原样带过去。
                if (isModernBrowser(uaHdr)) {
                    serveHtml(out, "web/pad.html");
                } else {
                    String pl = queryParam(path, "player");
                    respondRedirect(out, "/pad-legacy?pad=1"
                            + (pl == null || pl.isEmpty() ? "" : "&player=" + pl), null);
                }
            } else if (path.startsWith("/help")) {
                // 【0.1.210】内置说明书：与 App 内 HelpActivity 读的同一份文件，只此一份
                serveHtml(out, "web/help.html");
            } else if (path.startsWith("/emu")) {
                // B 通道前端（T1-1）：/emu/* → assets/webemu/*
                serveEmu(out, path);
            } else if (path.startsWith("/rom/")) {
                // B 通道 ROM 下发（T1-2）：支持 Range，副屏 wasm 内核分段拉
                serveRom(out, path, rangeHeader);
            } else if (path.startsWith("/api/emu/roms")) {
                // B 通道的 ROM 清单：前端靠它列出可跑的东西
                respond(out, "application/json; charset=utf-8",
                        romsJson().getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/touch")) {
                byte[] body = readBody(in, contentLength);
                handleTouch(out, body);
            } else if (path.startsWith("/api/stick")) {
                byte[] body = readBody(in, contentLength);
                handleStick(out, body);
            } else if (path.startsWith("/api/settings")) {
                byte[] body = readBody(in, contentLength);
                handleSettings(out, body, requestLine.startsWith("POST"));
            } else if (path.startsWith("/api/caps")) {
                // C-2：DP-Stream v1 能力协商
                handleCaps(out, path);
            } else if (path.startsWith("/caps-page")) {
                // C-2：协议自测页（浏览器里把 caps → ws 帧 → 整数倍上屏 走一遍）
                serveHtml(out, "web/caps.html");
            } else if (path.startsWith("/api/perf")) {
                byte[] body = readBody(in, contentLength);
                handlePerf(out, body, requestLine.startsWith("POST"));
            } else if (path.startsWith("/api/viewport")) {
                // 副屏自报显示能力：转屏/改窗口大小时再报一次，服务端据此换放大档
                noteViewport(path);
                respond(out, "application/json; charset=utf-8", viewportJson()
                        .getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/rom/upload")) {
                // 【0.1.211】ROM 推送入库（手机/电视 → 主机），写完直接扫一次库
                handleRomUpload(out, path, in, contentLength);
            } else if (path.startsWith("/api/peer/pair")) {
                // 【0.1.319】配对：POST {"id","code"}，码对就记进白名单
                handlePeerPair(out, in, contentLength);
            } else if (path.startsWith("/api/peer/roms")) {
                // 【0.1.319】远端库清单：只有配对过的设备才给
                handlePeerRoms(out, peerHdr);
            } else if (path.startsWith("/api/peer/unpair")) {
                // 【0.1.319】解绑：换机、卖机、误配对时的出口
                handlePeerUnpair(out, in, contentLength);
            } else if (path.startsWith("/api/peer")) {
                // 【0.1.319】对等身份探针：扫描端靠它认设备名、按 id 去重，不再按 IP 列一堆
                respond(out, "application/json; charset=utf-8",
                        peerJson().getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/host/start")) {
                // 【0.1.319】遥控起主机：已配对设备请求「用这台跑某个 ROM」
                handleHostStart(out, in, contentLength, peerHdr);
            } else if (path.startsWith("/api/host/stop")) {
                handleHostStop(out, peerHdr);
            } else if (path.startsWith("/rom-send")) {
                serveHtml(out, "web/send.html");
            } else if (path.startsWith("/api/save/export")) {
                handleSaveExport(out);
            } else if (path.startsWith("/api/save/import")) {
                byte[] body = readBody(in, contentLength);
                handleSaveImport(out, body);
            } else if (path.startsWith("/api/save")) {
                // T4-1：存档真源（battery.srm + meta.json）。GET 取档 / POST 上传，seq 只增不减。
                byte[] body = requestLine.startsWith("POST") ? readBody(in, contentLength) : null;
                handleSaveStore(out, path, requestLine, body);
            } else if (path.startsWith("/api/nav")) {
                // 【0.1.208】菜单遥控：手机上的方向键/OK 走这里，由主界面翻译成 KeyEvent。
                // 与 /api/key 分开：那条是内核掩码，这条只动 UI，混在一起会"按一下游戏里也在动"。
                //
                // 【0.1.309】从 JSON 改成「meta refresh 0 的空页 + 回跳」：原来 nav.html 要 JS
                // 才能发 fetch，现在一条 <a href="/api/nav?k=up"> 就能用，老内核（S60 浏览器、
                // 电视遥控器）不跑脚本也能操作主机菜单。
                //
                // 【0.1.314】keypad.html 下线：菜单遥控已由 pad-legacy 的菜单档（XHR，不刷屏）
                // 和 pad.html 承担。这条 GET 接口保留——它不依赖任何页面，随时能当直链遥控用，
                // 回跳默认改到 /pad-page（原 /keypad 已不存在）。
                String k = queryParam(path, "k");
                NavSink ns = navSink;
                final boolean ok = ns != null && k != null && !k.isEmpty();
                if (ok) ns.onNav(k);
                String to = queryParam(path, "to");
                if (to == null || to.isEmpty() || to.charAt(0) != '/') to = "/pad-page";
                String html = "<!DOCTYPE html><meta charset=\"utf-8\">"
                        + "<meta http-equiv=\"refresh\" content=\"0;url=" + to + "\">"
                        + "<title>DualPane 菜单遥控</title>"
                        + "<style>body{background:#0D1014;color:#E6EDF3;font:16px/1.6 system-ui,sans-serif;padding:16px}"
                        + "a{color:#7CB7F5}</style>"
                        + "<p>" + (ok ? "已发送 " + k : "主机没接上遥控（或参数缺 k）")
                        + " · <a href=\"" + to + "\">回按键页</a></p>";
                respond(out, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/gamepad-probe")) {
                // 【0.1.311】手柄按键探针：Wii U / PSV 这类浏览器到底能不能拿到实体手柄，
                // 页面只做检测、不发请求，把屏幕拍照回来就能定性（Gamepad API / 键盘事件 / 触摸）。
                serveHtml(out, "web/padprobe.html");
            } else if (path.startsWith("/api/tap")) {
                // 【0.1.290 / P0-7】单发脉冲：GET 直链就能按一下（<a href> 可用），约 90ms 后自动抬起
                handleTap(out, path);
            } else if (path.startsWith("/pad-legacy")) {
                // 【#174】老浏览器副屏客户端：纯 ES5 + MJPEG，给 Wii U 浏览器 / 旧 iPad / 老安卓平板兜底。
                // 与 / 的 rtc.html 并列，不替换任何现有页面；参数见页面顶部注释（layout / pad / fps）。
                serveHtml(out, "web/pad-legacy.html");
            } else if (path.equals("/diag") || path.startsWith("/diag?") || path.startsWith("/diag/")) {
                // 【1.0.8】/diag 以前没路由，一路落到 pick.html 兜底（"选一个页面"），
                // 真机上想手敲地址看现场就永远看不到。这里直出纯文本诊断，和 /api/diag 同源。
                respond(out, "text/plain; charset=utf-8", diagText().getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/pad")) {
                // 0.1.207：中枢模式下给"本地跑游戏的那台机器"推按键（SSE，长连接）
                servePadEvents(out);
            } else if (path.startsWith("/api/key")) {
                byte[] body = readBody(in, contentLength);
                // 【0.1.325】按键链路诊断：副屏「点了没反应」时，先分清是页面没发（事件没到元素）
                // 还是服务端收了没送进内核。400ms 限速，别把 diag 环刷满。
                long kn = System.currentTimeMillis();
                if (kn - lastKeyLogAt > 400) {
                    lastKeyLogAt = kn;
                    diag("key " + new String(body, StandardCharsets.UTF_8));
                }
                handleKey(out, body);
            } else if (path.startsWith("/api/screens")) {
                respond(out, "application/json", screensJson().getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/remote")) {
                byte[] body = readBody(in, contentLength);
                handleRemote(out, body, requestLine.startsWith("POST"));
            } else if (path.startsWith("/api/adjust")) {
                byte[] body = readBody(in, contentLength);
                handleAdjust(out, body, requestLine.startsWith("POST"));
            } else if (path.startsWith("/api/diag")) {
                // 0.1.194：现场诊断（纯文本，浏览器/主机都能直接取）
                respond(out, "text/plain; charset=utf-8",
                        diagText().getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/clear-shaders")) {
                // 【0.1.272】清 3DS 着色器缓存（Android 16 上 adb 删不动 ext_data_rw，只能让 App 自己删）。
                // 冷/热启动对照就靠它：先清 → 载入拿冷数据；不清 → 再载入拿热数据。
                // ?tid=00040000000AFD00 只清这一款；不带参数或 tid=0 全清。
                String q = path.contains("?") ? path.substring(path.indexOf('?') + 1) : "";
                long tid = 0;
                for (String pair : q.split("&")) {
                    int eq = pair.indexOf('=');
                    if (eq <= 0 || !pair.startsWith("tid")) continue;
                    String v = pair.substring(eq + 1).trim();
                    try {
                        tid = v.length() > 8 ? Long.parseUnsignedLong(v, 16) : Long.parseLong(v);
                    } catch (Throwable ignored) {
                    }
                }
                respond(out, "application/json; charset=utf-8",
                        ShaderCache.clear(tid).getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/probe")) {
                // 【0.1.202】副屏硬件探测上报。副屏在本地跑 3 秒小基准，把「能不能扛」量成分数，
                // 主机只存不算。后面接 GBA/SFC 的 WASM 内核时，先看这个数决定跑不跑得动。
                java.util.Map<String, String> f = new java.util.HashMap<>();
                String text = new String(readBody(in, contentLength), StandardCharsets.UTF_8);
                for (String pair : text.split("&")) {
                    int eq = pair.indexOf('=');
                    if (eq <= 0) continue;
                    try {
                        f.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                    } catch (Exception ignored) {
                    }
                }
                String cores = f.get("cores");
                String mem = f.get("mem");
                String gl = f.get("gl");
                String canvas = f.get("canvas");
                String js = f.get("js");
                String ua = f.get("ua");
                probeJson = "{\"cores\":" + numStr(cores, "0")
                        + ",\"mem\":" + numStr(mem, "0")
                        + ",\"gl\":\"" + jsonEscape(gl == null ? "" : gl) + "\""
                        + ",\"canvas\":" + numStr(canvas, "0")
                        + ",\"js\":" + numStr(js, "0")
                        + ",\"w\":" + numStr(f.get("w"), "0")
                        + ",\"h\":" + numStr(f.get("h"), "0")
                        + ",\"dpr\":" + numStr(f.get("dpr"), "0")
                        + ",\"ua\":\"" + jsonEscape(ua == null ? "" : ua) + "\""
                        + ",\"at\":" + System.currentTimeMillis() + "}";
                probeAt = SystemClock.elapsedRealtime();
                probeSum = (cores == null ? "?" : cores) + " 核 / "
                        + (mem == null || "0".equals(mem) ? "内存未知" : mem + " GB") + " / "
                        + (gl == null || gl.isEmpty() ? "显卡未知" : gl) + " / "
                        + "基准 " + (canvas == null ? "?" : canvas) + " 次+"
                        + (js == null ? "?" : js) + "Mops";
                diag("副屏探针上报 " + probeSum);
                // 【0.1.227】再落一份到主机文件（服务端不持 Context，交给 Activity 写）：
                // 换电视/车机时，撕开机器就能翻 probe.log 对比，不用记状态栏那行。
                if (onProbe != null) {
                    try { onProbe.accept(probeSum); } catch (Throwable ignored) {}
                }
                respond(out, "application/json; charset=utf-8",
                        "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            } else if (path.startsWith("/api/state")) {
                long frameAgeMs = -1;
                long newestFrame = 0;
                for (Long v : diagFrameAt.values()) {
                    if (v != null && v > newestFrame) newestFrame = v;
                }
                if (newestFrame > 0) frameAgeMs = SystemClock.elapsedRealtime() - newestFrame;
                int audioRate = 0;
                String kernel = kernelLabel;
                if (core != null && core.isReady()) {
                    audioRate = core.audioSampleRate();
                    if (kernel.isEmpty()) kernel = core.getClass().getSimpleName();
                }
                respond(out, "application/json", ("{\"frames\":" + frameIndex.get()
                        + ",\"clients\":" + clients.get()
                        // 【0.1.282 / #171】RTC 会话数是另一套计数。副屏页拿它判断
                        // 「自己这条 WebRTC 连接还在不在」，别再用 clients 兜。
                        + ",\"rtc\":" + WebRtcBridge.count()
                        + ",\"lastTouchMs\":" + lastTouchAt.get()
                        + ",\"keyClients\":" + keyMasks.size()
                        + ",\"fps\":" + fps
                        + ",\"q\":" + jpegQuality
                        + ",\"qg\":" + qGrade
                        + ",\"kernel\":\"" + jsonEscape(kernel) + "\""
                        + ",\"rom\":\"" + jsonEscape(romLabel) + "\""
                        + ",\"hub\":" + hub                        + ",\"audio\":" + audioRate
                        + ",\"dz\":" + StickTuning.deadzone()
                        + ",\"sm\":" + StickTuning.smoothing()
                        + ",\"keys\":" + keyJson
                        + ",\"host_rev\":" + AdjustBus.version()
                        + ",\"remote_rev\":" + RemoteProfile.get().rev
                        // 0.1.194 诊断字段：emu_tick 涨不涨决定「内核有没有跑」，
                        // enc_ms / frame_age_ms 决定「推流线程有没有被饿死」
                        + ",\"emu_tick\":" + diagTicks.get()
                        + ",\"emu_gap_ms\":" + (SystemClock.elapsedRealtime() - lastTickAt)
                        + ",\"enc_ms\":" + diagEncMs
                        + ",\"enc_max_ms\":" + diagEncMaxMs
                        + ",\"enc_gap_ms\":" + diagEncGapMs
                        + ",\"frame_age_ms\":" + frameAgeMs
                        + ",\"stuck\":" + diagStuck.get()
                        + ",\"reaped\":" + diagReaped.get()
                        + ",\"ui\":" + (diagUiForeground ? 1 : 0)
                        + ",\"acks\":" + conns.size()
                        + ",\"probe\":" + probeJson
                        + "}").getBytes(StandardCharsets.UTF_8));
            } else {
                // 【0.1.134+lib6】副屏只保留一套界面（集合菜单那套 rtc.html）。
                // 以前 `/` 给 index.html（顶部一整排菜单）、`/ws-page` 给 ws.html（只剩
                // 上屏/按钮/全屏三个按钮），用户从不同入口进来看到的完全不是一套东西。
                // 现在 `/` 与 `/rtc-page` 落到 rtc.html：菜单收进 ☰，WebRTC / MJPEG / 手柄 / 全屏
                // 都在同一页里切。（【0.1.309】`/ws-page`、`/mjpeg-page` 两个历史别名已随页面合并删除。）
                //
                // 【0.1.291】但老内核（IE/EdgeHTML/WP8-10/Safari 5-6/Android 4/Wii U）跑不动
                // rtc.html 的 ES6，白屏就是"连不上"的全部真相。这类 UA 进根地址直接给兼容版，
                // 不再让用户自己猜着敲 /pad-legacy。显式访问 /rtc-page 的仍按原样给新页。
                //
                // 【0.1.296】两头都认不出（老 Chromium 电视浏览器、PSV、杂牌机顶盒……）时不再赌一把，
                // 给 /pick 导航页让用户自己点：点一次记进 cookie，下次直接进，不会每次都问。
                if (isLegacyBrowser(uaHdr)) {
                    noteClientUa(uaHdr, "兼容版");
                    serveHtml(out, "web/pad-legacy.html");
                } else if (isModernBrowser(uaHdr)) {
                    noteClientUa(uaHdr, "现代版");
                    serveHtml(out, "web/rtc.html");
                } else {
                    noteClientUa(uaHdr, "导航页");
                    String last = pickTarget(cookieValue(cookieHdr, "dp_last"));
                    if (last != null) {
                        respondRedirect(out, last, null);
                    } else {
                        serveHtml(out, "web/pick.html");
                    }
                }
            }
        } catch (java.net.SocketTimeoutException te) {
            // 【0.1.325】请求期读超时：半开/慢速连接被主动断开，留一条现场记录便于以后取证
            diag("请求读超时 " + REQ_READ_TIMEOUT_MS + "ms，断开这条连接");
        } catch (Exception ignored) {
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
            // 【0.1.325】与 accept 侧的 connCount.incrementAndGet() 配对
            try { connCount.decrementAndGet(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 0.1.144+lib26：回收死连接。
     *
     * 三条规则，任一命中就关 socket（关掉之后正在阻塞的 write 会抛异常，
     * 走到 finally 把计数减回去）：
     *  1) 卡在 write/flush 超过 8 秒 —— 半开连接，对端已经不收数据了；
     *  2) 读探测拿到 -1 —— 浏览器正常关闭页面；
     *  3) 读探测抛 IOException —— 连接被重置/断网。
     * 静止画面时服务端不写，只能靠 2/3 这条读探测发现对端没了。
     */
    private void reapConns() {
        while (running) {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            for (Conn c : conns) {
                long w = c.writingSince;
                if (w > 0 && now - w > STUCK_WRITE_MS) {
                    closeQuietly(c.socket, "写阻塞超时");
                    continue;
                }
                try {
                    // 1ms 只是为了让探测本身不占线程；有数据/断开都会立刻返回
                    c.socket.setSoTimeout(1);
                    if (c.in.read() < 0) {
                        diag("回收 对端已关闭 sid=" + c.sid + " 存活=" + (now - c.openedAt)
                                + "ms 帧=" + c.framesSent);
                        closeQuietly(c.socket, "对端已关闭");
                    } else {
                        // 读到数据说明对端还活着（顺手把这几个字节吃掉）
                        c.probeFails = 0;
                    }
                } catch (java.net.SocketTimeoutException alive) {
                    // 没数据也没断，正常
                    c.probeFails = 0;
                } catch (IOException dead) {
                    // 【0.1.213】以前这里一次异常就直接关。1ms 读探测本身会在某些机型/网络下
                    // 抛出非超时的 IOException，于是一条正在 60fps 推流的健康连接每 1.5 秒被
                    // 自己掐一次，客户端 img.onerror → 重连 → 再被掐，形成「疯狂重连」。
                    // 现在要求：连续 2 轮异常，且这 2 秒内一次都没成功写出，才认死。
                    if (now - c.lastWriteAt < 2000) {
                        c.probeFails = 0;
                    } else if (++c.probeFails >= 2) {
                        diag("回收 读异常 连续" + c.probeFails + "次 sid=" + c.sid
                                + " 存活=" + (now - c.openedAt) + "ms 帧=" + c.framesSent);
                        closeQuietly(c.socket, "读异常");
                    }
                } catch (Throwable ignored) {
                } finally {
                    // 探测完把超时复原，别把 1ms 留在 socket 上污染别的读操作
                    // 【0.1.325】复原成这条连接自己的值（以前写死 0，会把请求期的 15 秒保护一起抹掉）
                    try { c.socket.setSoTimeout(c.readTimeoutMs); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private void closeQuietly(Socket s, String why) {
        try {
            if (s != null) s.close();
        } catch (IOException ignored) {
        }
        // 0.1.194 探针：把「谁把连接回收了」记账，连不上的锅到底是不是 reaper 甩的要能看出来
        try {
            if (why != null) {
                if (why.contains("写阻塞")) diagStuck.incrementAndGet();
                else if (why.contains("对端") || why.contains("读异常")) diagReaped.incrementAndGet();
            }
            diag("回收（" + why + "）clients=" + clients.get());
        } catch (Throwable ignored) {
        }
        try {
            BootTrace.stage(DualPaneApp.context(), "conn: 回收（" + why + "）剩余=" + clients.get());
        } catch (Throwable ignored) {
        }
    }

    /** 诊断里只露前 10 位 cid，避免把长串刷满屏幕 */
    private static String shortCid(String cid) {
        if (cid == null || cid.isEmpty()) return "-";
        return cid.length() > 10 ? cid.substring(0, 10) + "…" : cid;
    }

    /** 同时在线推流的上限（主机端设置页拿它显示「N / 上限 条」）。 */
    static int maxStreamClients() {
        return MAX_STREAM_CLIENTS;
    }

    /**
     * 【0.1.192】把某台副屏占着的流连接全部关掉（踢设备时用）。
     * 只关连接不动 devices 表 —— 由 {@link Devices#kick} 负责。
     */
    static void closeStreamsForCid(String cid) {
        if (cid == null || cid.isEmpty()) return;
        MjpegServer s = instance;
        if (s == null) return;
        for (Conn c : s.conns) {
            if (cid.equals(c.cid)) s.closeQuietly(c.socket, "踢设备释放流");
        }
    }

    /** 配额满时回给副屏的那张提示图（480×270，页面按尺寸认得出来并退避重试）。 */
    private byte[] buildBusyJpeg() {
        int busy = clients.get();
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                480, 270, android.graphics.Bitmap.Config.ARGB_8888);
        try {
            android.graphics.Canvas c = new android.graphics.Canvas(bmp);
            c.drawColor(0xFF101418);
            android.graphics.Paint p = new android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG);
            p.setColor(0xFFEFF6F0);
            p.setTextSize(24f);
            c.drawText("推流连接数已满（" + busy + "/" + MAX_STREAM_CLIENTS + "）", 24, 108, p);
            p.setTextSize(19f);
            p.setColor(0xFF9FD9A8);
            c.drawText("稍后会自动重试；也可在主机端", 24, 146, p);
            c.drawText("「设备与推流」里踢掉闲置设备", 24, 174, p);
            p.setTextSize(16f);
            p.setColor(0xFF8FA0AA);
            c.drawText("DualPane 0.1.192", 24, 246, p);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 72, bos);
            return bos.toByteArray();
        } finally {
            bmp.recycle();
        }
    }

    /** `?fps=N` → 这条流的最小发包间隔（0 = 不节流）。只能往下调，超过主机总帧率等于不节流。 */
    private int streamGap(String path) {
        String f = queryParam(path, "fps");
        if (f == null) return 0;
        int want;
        try {
            want = Integer.parseInt(f.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
        if (want <= 0 || want >= fps) return 0;
        return Math.max(1, 1000 / want - 4);
    }

    private void streamMjpeg(Socket socket, OutputStream out, InputStream in, String sid,
                            String cid, int gapMs) throws Exception {
        // 【0.1.192·A】同一台副屏的同一块屏，只保留最新一条流。
        // 以前这里是「连接只进不出」：页面每次 onerror 立刻换 img.src 重连，旧 socket 在
        // 服务端还挂着（画面静止时不写数据，reaper 的读探测也读不到 EOF），于是重连一次
        // 就多占一条配额；攒满 MAX_STREAM_CLIENTS 之后，所有新流一律被拒 —— 副屏永远停在
        // 「串流中断，正在重连」，只有重启 App 能恢复。这就是「又连不上」的真正机理。
        //
        // 按 cid+sid 去重（不是纯 cid）：both 模式一台副屏会同时开上下两条流，不能互相顶掉。
        long tStart = SystemClock.elapsedRealtime();
        diag("stream 进入 sid=" + sid + " cid=" + shortCid(cid)
                + " 来自=" + (socket.getInetAddress() == null ? "?" : socket.getInetAddress().getHostAddress())
                + " clients=" + clients.get());
        if (cid != null && !cid.isEmpty()) {
            for (Conn c : conns) {
                if (cid.equals(c.cid) && sid.equals(c.sid)) {
                    diag("顶掉同 cid+sid 的旧流 sid=" + sid + " cid=" + shortCid(cid));
                    closeQuietly(c.socket, "同 cid+sid 顶掉旧流");
                }
            }
            // 被顶掉的连接是在写异常时才把计数减回去的，给它几十毫秒退出，避免刚顶完又判满
            for (int i = 0; i < 20 && clients.get() >= MAX_STREAM_CLIENTS; i++) {
                Thread.sleep(5);
            }
        }
        if (clients.get() >= MAX_STREAM_CLIENTS) {
            diag("配额满 拒流 clients=" + clients.get() + "/" + MAX_STREAM_CLIENTS + " sid=" + sid);
            // 【0.1.192·C】配额满不要回纯文本：`<img>` 解不出图就会 onerror → 立刻重连 →
            // 又占一条 → 无限风暴。回一张提示图（200 + JPEG），页面按尺寸认出来后走退避重试。
            byte[] busy = buildBusyJpeg();
            out.write(("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: image/jpeg\r\n"
                    + "Content-Length: " + busy.length + "\r\n"
                    + "Cache-Control: no-store\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.write(busy);
            out.flush();
            return;
        }
        out.write(("HTTP/1.1 200 OK\r\n"
                + "Content-Type: multipart/x-mixed-replace; boundary=dpframe\r\n"
                + "Cache-Control: no-cache, no-store\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        Conn conn = new Conn(socket, in, cid, sid, gapMs);
        conns.add(conn);
        clients.incrementAndGet();
        diag("登记 sid=" + sid + " cid=" + shortCid(cid) + " clients=" + clients.get());
        byte[] last = null;
        boolean firstSent = false;
        try {
            long waitFrom = SystemClock.elapsedRealtime();
            long lastWaitLog = 0;
            while (running) {
                byte[] frame = frameFor(sid);
                if (frame == null) {
                    // 0.1.194 探针：等帧超过 2 秒仍没东西可写，浏览器那边看到的就是「卡住」
                    long waited = SystemClock.elapsedRealtime() - waitFrom;
                    if (waited > 2000 && SystemClock.elapsedRealtime() - lastWaitLog > 5000) {
                        lastWaitLog = SystemClock.elapsedRealtime();
                        diag("等帧 " + waited + "ms 无新帧 sid=" + sid + "（帧源为空）");
                    }
                    Thread.sleep(2);
                    continue;
                }
                if (frame == last) {
                    // 【0.1.213】没有新帧：隔 HEARTBEAT_MS 把上一帧原样重写一次当心跳，
                    // 不重新编码，也不刷新「最后写帧」以外的任何状态。
                    if (SystemClock.elapsedRealtime() - conn.lastWriteAt < HEARTBEAT_MS) {
                        Thread.sleep(2);
                        continue;
                    }
                }
                // 【0.1.212】按这条流自己的间隔节流：手机看一眼 5fps 就够了，不必陪满速
                if (conn.minGapMs > 0
                        && SystemClock.elapsedRealtime() - conn.lastWriteAt < conn.minGapMs) {
                    Thread.sleep(2);
                    continue;
                }
                if (!firstSent) {
                    firstSent = true;
                    diag("首帧 " + (SystemClock.elapsedRealtime() - tStart) + "ms sid=" + sid
                            + " " + frame.length + "B");
                }
                waitFrom = SystemClock.elapsedRealtime();
                last = frame;
                conn.lastWriteAt = SystemClock.elapsedRealtime();
                conn.writingSince = conn.lastWriteAt;
                try {
                    out.write(("--dpframe\r\nContent-Type: " + mimeOf(frame) + "\r\nContent-Length: "
                            + frame.length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    out.write(frame);
                    out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    conn.framesSent++;
                } finally {
                    conn.writingSince = 0;
                }
            }
        } finally {
            conns.remove(conn);
            clients.decrementAndGet();
            diag("流结束 存活 " + (SystemClock.elapsedRealtime() - tStart) + "ms sid=" + sid
                    + " 帧数=" + conn.framesSent + " clients=" + clients.get());
        }
    }

    /**
     * 摇杆：cx / cy 取 -1..1，主机直接透给内核（NDS 无摇杆，内核自己忽略）。
     * 【0.1.307】which=l / r 选左右杆：PS1 走 DualShock 两根轴，3DS 只有一根（右杆送下去被默认实现丢掉）。
     */
    private void handleStick(OutputStream out, byte[] body) throws IOException {
        String text = new String(body, StandardCharsets.UTF_8);
        float cx = 0f, cy = 0f;
        int which = 0;
        for (String pair : text.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq);
            String v = pair.substring(eq + 1);
            try {
                if (k.equals("cx")) cx = Float.parseFloat(v);
                else if (k.equals("cy")) cy = Float.parseFloat(v);
                else if (k.equals("which")) which = ("r".equals(v) || "1".equals(v)) ? 1 : 0;
            } catch (NumberFormatException ignored) {
            }
        }
        cx = cx < -1f ? -1f : (cx > 1f ? 1f : cx);
        cy = cy < -1f ? -1f : (cy > 1f ? 1f : cy);
        float[] tuned = StickTuning.apply(cx, cy);
        if (core != null && core.isReady()) core.setStick(which, tuned[0], tuned[1]);
        respond(out, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 存档导出：把 saves/ 整棵打成 zip 让浏览器直接下载。
     * 3DS 是 sdmc/nand/sysdata，NDS 是 melonDS 那套，结构不同但都是文件树。
     */
    private void handleSaveExport(OutputStream out) throws IOException {
        if (saveRoot == null || !saveRoot.exists()) {
            respond(out, "application/json", "{\"ok\":false,\"err\":\"没有存档目录\"}"
                    .getBytes(StandardCharsets.UTF_8));
            return;
        }
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(512 * 1024);
        java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(bos);
        int count = 0;
        try {
            count = addDirToZip(zos, saveRoot, "");
        } finally {
            zos.close();
        }
        if (count == 0) {
            respond(out, "application/json", "{\"ok\":false,\"err\":\"存档目录是空的\"}"
                    .getBytes(StandardCharsets.UTF_8));
            return;
        }
        byte[] zip = bos.toByteArray();
        String name = "dualpane-saves-" + System.currentTimeMillis() + ".zip";
        out.write(("HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/zip\r\n"
                + "Content-Disposition: attachment; filename=\"" + name + "\"\r\n"
                + "Content-Length: " + zip.length + "\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(zip);
        out.flush();
    }

    private int addDirToZip(java.util.zip.ZipOutputStream zos, java.io.File dir, String prefix)
            throws IOException {
        int n = 0;
        java.io.File[] kids = dir.listFiles();
        if (kids == null) return 0;
        for (java.io.File f : kids) {
            String entry = prefix.isEmpty() ? f.getName() : prefix + "/" + f.getName();
            if (f.isDirectory()) {
                n += addDirToZip(zos, f, entry);
            } else if (f.length() > 0) {
                zos.putNextEntry(new java.util.zip.ZipEntry(entry));
                try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                    byte[] buf = new byte[64 * 1024];
                    int r;
                    while ((r = in.read(buf)) > 0) zos.write(buf, 0, r);
                }
                zos.closeEntry();
                n++;
            }
        }
        return n;
    }

    /** 存档导入：body 是 zip 原始字节；条目里的 .. 一律拒绝，别让一个压缩包写到别处去。 */
    private void handleSaveImport(OutputStream out, byte[] body) throws IOException {
        if (saveRoot == null) {
            respond(out, "application/json", "{\"ok\":false,\"err\":\"没有存档目录\"}"
                    .getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (body.length == 0) {
            respond(out, "application/json", "{\"ok\":false,\"err\":\"上传内容为空\"}"
                    .getBytes(StandardCharsets.UTF_8));
            return;
        }
        int files = 0;
        String err = "";
        try (java.util.zip.ZipInputStream zin =
                     new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(body))) {
            java.util.zip.ZipEntry entry;
            byte[] buf = new byte[64 * 1024];
            while ((entry = zin.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.isEmpty() || name.startsWith("/") || name.contains("..") || name.contains("\\")) {
                    continue;
                }
                java.io.File target = new java.io.File(saveRoot, name);
                if (entry.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.mkdirs();
                    continue;
                }
                java.io.File parent = target.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(target)) {
                    int r;
                    while ((r = zin.read(buf)) > 0) fos.write(buf, 0, r);
                }
                files++;
            }
        } catch (IOException e) {
            err = e.getMessage() == null ? e.toString() : e.getMessage();
        }
        String json = "{\"ok\":" + (err.isEmpty() && files > 0) + ",\"files\":" + files
                + ",\"err\":\"" + jsonEscape(err) + "\"}";
        respond(out, "application/json", json.getBytes(StandardCharsets.UTF_8));
    }

    /** 记录副屏上报的像素尺寸（w/h 为设备像素，即 CSS 尺寸 × devicePixelRatio）。 */
    private void noteViewport(String path) {
        String ws = queryParam(path, "w");
        String hs = queryParam(path, "h");
        if (ws == null || hs == null) return;
        try {
            int w = Integer.parseInt(ws.trim());
            int h = Integer.parseInt(hs.trim());
            if (w <= 0 || h <= 0) return;
            viewW = Math.min(w, 3840);
            viewH = Math.min(h, 2160);
            viewAt = System.currentTimeMillis();
            // 【1.0.9 / #246】再按副屏记一份。cid 是副屏页面自己的标识（同 cid+sid 只留最新一条流），
            // 老页面不带 cid 时退回用 sid 当键——总之不写进全局账就不算数。
            String cid = queryParam(path, "cid");
            if (cid == null || cid.isEmpty()) cid = queryParam(path, "sid");
            if (cid != null && !cid.isEmpty()) {
                int nowSec = (int) Math.min(Integer.MAX_VALUE / 2, SystemClock.elapsedRealtime() / 1000);
                clientView.put(cid, new int[]{viewW, viewH, nowSec});
                if (clientView.size() > CLIENT_VIEW_MAX) evictStaleView();
            }
        } catch (NumberFormatException ignored) {
        }
    }

    /** 记账表超限时按「最久没更新」淘汰一台，绝不整表清空（清空会让在线副屏一起退化）。 */
    private void evictStaleView() {
        String oldestKey = null;
        int oldestAt = Integer.MAX_VALUE;
        for (java.util.Map.Entry<String, int[]> e : clientView.entrySet()) {
            int at = e.getValue()[2];
            if (at < oldestAt) {
                oldestAt = at;
                oldestKey = e.getKey();
            }
        }
        if (oldestKey != null) clientView.remove(oldestKey);
    }

    /**
     * 【1.0.9 / #246】这块屏现在按多大编码：取「订阅它、且当前在线」的副屏里最大的目标宽度。
     *
     * 为什么取最大而不是最小：多出来的像素只是多一点带宽，副屏自己会按容器再缩；
     * 反过来取最小，平板就得跟着手机一起变糊——那正是老写法的毛病。
     * 没有在线副屏报过视口时退回全局最近一次上报（等于老行为，不会更差）。
     */
    private int targetWidthFor(String sid) {
        int max = 0;
        try {
            for (Conn c : conns) {
                if (c.cid == null || c.cid.isEmpty()) continue;
                String cs = c.sid;
                if (cs != null && !cs.isEmpty() && !"both".equals(cs)
                        && sid != null && !sid.isEmpty() && !cs.equals(sid)) continue;
                int[] v = clientView.get(c.cid);
                if (v != null && v[0] > max) max = v[0];
            }
        } catch (Throwable ignored) {
        }
        return max > 0 ? max : viewW;
    }

    private String viewportJson() {
        // 【1.0.9 / #246】把每台副屏各自的视口一并回给页面，多屏联调时不用再猜「谁把倍数带跑了」
        StringBuilder dv = new StringBuilder();
        for (java.util.Map.Entry<String, int[]> e : clientView.entrySet()) {
            if (dv.length() > 0) dv.append(',');
            dv.append('"').append(e.getKey().replace("\"", "")).append("\":\"")
                    .append(e.getValue()[0]).append('x').append(e.getValue()[1]).append('"');
        }
        return "{\"ok\":true,\"viewW\":" + viewW + ",\"viewH\":" + viewH
                + ",\"scale\":" + pickScale(400, 240)
                + ",\"fps\":" + fps + ",\"q\":" + quality()
                + ",\"wire\":" + wiredPeer
                + ",\"clients\":" + clientView.size()
                + ",\"views\":{" + dv + "}}";
    }

    /**
     * C-2：能力协商（DP-Stream v1 §3.4）。
     * 客户端报自身条件，主机回「建议怎么发帧」；默认只建议不改状态，
     * 除非带 apply=1 —— 免得一块副屏把别的副屏的参数一起改了。
     */
    private void handleCaps(OutputStream out, String path) throws IOException {
        noteViewport(path);
        String sid = resolveSid(path);
        boolean ready = core != null && core.isReady();
        int fw = ready ? core.widthOf(sid) : 400;
        int fh = ready ? core.heightOf(sid) : 240;
        if (fw <= 0) fw = 400;
        if (fh <= 0) fh = 240;

        String decoder = queryParam(path, "decoder");       // 空 = 老客户端/浏览器
        String sharp = queryParam(path, "sharp");
        String audio = queryParam(path, "audio");
        String clientMax = queryParam(path, "max_fps");
        if (clientMax == null) clientMax = queryParam(path, "maxfps");

        int wantFps = fps;
        if (clientMax != null) {
            try {
                int v = Integer.parseInt(clientMax.trim());
                if (v >= 5 && v < wantFps) wantFps = v;
            } catch (NumberFormatException ignored) {
            }
        }

        // 放大倍率按「这块屏的字面尺寸」算，而不是写死 400x240
        int scale = pickScale(fw, fh);
        // 声明了自己会解码/上屏的客户端，主机直发原生帧即可（老默认仍是 2×）
        int send = decoder != null && !decoder.isEmpty() ? 1 : sendScale;
        int q = quality();

        String mode;
        if (sharp != null && sharp.contains("fsr1")) mode = "fsr1";
        else if (sharp != null && sharp.contains("unsharp")) mode = "unsharp3x3";
        else if (decoder != null && !decoder.isEmpty() && scale >= 1) mode = "nearest";
        else mode = "bilinear";

        boolean apply = "1".equals(queryParam(path, "apply"));
        if (apply) {
            setSendScale(send);
            setPerf(wantFps, jpegQuality);
            if (onSettingsChanged != null) onSettingsChanged.run();
        }

        String json = "{\"ok\":true,\"sid\":\"" + jsonEscape(sid) + "\""
                + ",\"send\":" + send
                + ",\"scale\":" + scale
                + ",\"q\":" + q
                + ",\"fps\":" + wantFps
                + ",\"mode\":\"" + mode + "\""
                + ",\"audio\":\"" + (audio == null || audio.isEmpty() ? "" : "pcm_s16le_48k") + "\""
                + ",\"wire\":" + wiredPeer
                + ",\"vw\":" + viewW + ",\"vh\":" + viewH
                + ",\"frameW\":" + fw + ",\"frameH\":" + fh
                + ",\"applied\":" + apply + "}";
        respond(out, "application/json", json.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 推流参数：GET 读、POST 写（form: fps=5..60, q=30..95, qg=0|1|2, scale=1|2）。
     * 【0.1.288 / P0-3】新增 qg 画质档：副屏只报档位，质量/编码格式由主机决定，
     * 免得每个客户端自己猜 q 数字（老页面仍发 q=，按数值归到流畅/清晰两档）。
     */
    private void handlePerf(OutputStream out, byte[] body, boolean write) throws IOException {
        if (write) {
            int f = fps;
            int q = jpegQuality;
            int sc = sendScale;
            int g = -1;
            boolean qSeen = false;
            String text = new String(body, StandardCharsets.UTF_8);
            for (String pair : text.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String k = pair.substring(0, eq);
                String v = pair.substring(eq + 1);
                try {
                    if (k.equals("fps")) f = Integer.parseInt(v);
                    else if (k.equals("q")) { q = Integer.parseInt(v); qSeen = true; }
                    else if (k.equals("qg")) g = Integer.parseInt(v.trim());
                    else if (k.equals("scale")) sc = Integer.parseInt(v);
                } catch (NumberFormatException ignored) {
                }
            }
            if (g >= 0) setQGrade(g);
            else if (qSeen) {
                setPerf(f, q);
                qGrade = jpegQuality <= 78 ? 0 : 1;
            } else {
                setPerf(f, jpegQuality);
            }
            setSendScale(sc);
            if (onSettingsChanged != null) onSettingsChanged.run();
        }
        respond(out, "application/json",
                ("{\"fps\":" + fps + ",\"q\":" + jpegQuality + ",\"qg\":" + qGrade
                        + ",\"vw\":" + viewW + ",\"vh\":" + viewH
                        + ",\"scale\":" + pickScale(400, 240)
                        + ",\"send\":" + sendScale
                        + ",\"wire\":" + wiredPeer + ",\"qeff\":" + quality() + "}")
                        .getBytes(StandardCharsets.UTF_8));
    }

    /** T10-1：1 = 主机直发原生（副屏放大），2 = 主机先 2 倍。越界忽略。 */
    public void setSendScale(int s) {
        if (s == 1 || s == 2) sendScale = s;
    }

    public int sendScale() { return sendScale; }

    /**
     * 摇杆手感 + 画质参数：GET 读、POST 写（form: dz=0..0.4, sm=0..0.95, q=1..4, as=-1/0/1）。
     * 【0.1.224】加了 q：3DS 内部渲染倍率，跑着的时候当场下发（Emulator3DS 支持热切），
     * 目的是让「2x / 1x」这类画质 A/B 能远程切、能脚本回归，不用到游戏里点 ▣ 画质。
     * q 只对 3DS 有意义；NDS 的倍率见 EmulatorCore.setQuality（载入前设，未做入口）。
     * 同批加了 as：音频拉伸人工档（-1 自动 / 0 强制关 / 1 强制开）。as 下档后自动滞回与
     * 自动降倍率都停，POST as=-1 交回自动。
     */
    private void handleSettings(OutputStream out, byte[] body, boolean write) throws IOException {
        int q3ds = -1;
        int as = -2;
        int vk = -1;
        if (write) {
            float dz = StickTuning.deadzone();
            float sm = StickTuning.smoothing();
            String text = new String(body, StandardCharsets.UTF_8);
            for (String pair : text.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String k = pair.substring(0, eq);
                String v = pair.substring(eq + 1);
                try {
                    if (k.equals("dz")) dz = Float.parseFloat(v);
                    else if (k.equals("sm")) sm = Float.parseFloat(v);
                    else if (k.equals("q")) q3ds = Integer.parseInt(v.trim());
                    else if (k.equals("as")) as = Integer.parseInt(v.trim());
                    else if (k.equals("vk")) vk = Integer.parseInt(v.trim());
                } catch (NumberFormatException ignored) {
                }
            }
            StickTuning.set(dz, sm);
            StickTuning.reset();
            if (onSettingsChanged != null) onSettingsChanged.run();
            if (q3ds >= 1 && q3ds <= 4) {
                Emulator3DS.setQuality(q3ds);
                if (onQ3dsChanged != null) {
                    try { onQ3dsChanged.accept(q3ds); } catch (Throwable ignored) {}
                }
            }
            if (as != -2) Emulator3DS.setStretchMode(as);
            if (vk == 0 || vk == 1) {
                Emulator3DS.setVulkan(vk == 1);
                if (onVk3dsChanged != null) {
                    try { onVk3dsChanged.accept(vk == 1); } catch (Throwable ignored) {}
                }
            }
        }
        // 【0.1.239】vkn 是给调用方看的说明：换了 vk 只是写了偏好，要换 so 必须重启 App
        String json = "{\"dz\":" + StickTuning.deadzone() + ",\"sm\":" + StickTuning.smoothing()
                + ",\"q\":" + Emulator3DS.quality()
                + ",\"as\":" + (Emulator3DS.audioStretch() ? 1 : 0)
                + ",\"asm\":" + Emulator3DS.stretchMode()
                + ",\"vk\":" + (Emulator3DS.vulkan() ? 1 : 0)
                + ",\"vkn\":\"需重启 App 才换库生效\"}";
        respond(out, "application/json", json.getBytes(StandardCharsets.UTF_8));
    }

    /** 参数变化后让 Activity 落盘（服务端不持 Context）。 */
    public void setOnSettingsChanged(Runnable r) {
        this.onSettingsChanged = r;
    }

    private Runnable onSettingsChanged;

    /** 【0.1.224】q 落盘回调（服务端不持 Context，交给 MainActivity 写 dp_pref 的 q3ds）。 */
    public void setOnQ3dsChanged(java.util.function.IntConsumer c) {
        this.onQ3dsChanged = c;
    }

    private java.util.function.IntConsumer onQ3dsChanged;

    /** 【0.1.226】vk 落盘回调（dp_pref.vk3ds）；后端在载入 ROM 时定型，切完要重载。 */
    public void setOnVk3dsChanged(java.util.function.Consumer<Boolean> c) {
        this.onVk3dsChanged = c;
    }

    private java.util.function.Consumer<Boolean> onVk3dsChanged;

    /** 【0.1.227】副屏探针落盘回调：Activity 拿到摘要文本追加到 files/probe.log。 */
    public void setOnProbe(java.util.function.Consumer<String> c) {
        this.onProbe = c;
    }

    private java.util.function.Consumer<String> onProbe;

    /** JSON 字符串转义：内核名和 ROM 文件名都是用户可改的，别忘了引号和反斜杠 */
    private static String jsonEscape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private void handleKey(OutputStream out, byte[] body) throws IOException {
        String text = new String(body, StandardCharsets.UTF_8);
        int mask = -1;
        String cid = "default";
        for (String pair : text.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq);
            String v = pair.substring(eq + 1);
            if (k.equals("mask")) {
                try { mask = Integer.parseInt(v); } catch (NumberFormatException ignored) {}
            } else if (k.equals("cid")) {
                cid = v;
            }
        }
        if (mask >= 0) {
            keyMasks.put(cid, mask);
            keyTimes.put(cid, System.currentTimeMillis());
            bumpPad();
            pushUnion();
        }
        respond(out, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
    }

    /** 【0.1.290 / P0-7】单发脉冲用的假 cid：和真实按键连接分开，冲突出问题也不会卡住别人的键 */
    private static final String TAP_CID = "tap:pulse";

    /**
     * 【0.1.290 / P0-7】`GET /api/tap?m=<掩码>[&ms=90][&to=/pad-page]` —— 按一下，约 ms 毫秒后自动抬起。
     *
     * 为什么是 GET：老浏览器（S60 / 电视遥控器）只有 `<a href>` 可靠，form 提交都未必跟得上；
     * 回包里放 meta refresh 直接跳回调用页，于是「点一下 → 自动化 → 回原位」全过程零脚本。
     *
     * 已知边界：`<a>` 表达不了「按住」，动作类游戏玩不了；菜单 / 回合制 / 文字类够用。
     */
    private void handleTap(OutputStream out, String path) throws IOException {
        int mask = 0, ms = 90;
        try { mask = Integer.parseInt(String.valueOf(queryParam(path, "m")).trim()); } catch (Throwable ignored) {}
        try { ms = Integer.parseInt(String.valueOf(queryParam(path, "ms")).trim()); } catch (Throwable ignored) {}
        ms = Math.max(30, Math.min(600, ms));
        String to = queryParam(path, "to");
        // 【0.1.314】回跳默认改到 /pad-page（零 JS 的 keypad.html 已下线）
        if (to == null || to.isEmpty() || to.charAt(0) != '/') to = "/pad-page";

        // 【0.1.308】上限从 0xFFF 放到 0xFFFF：PS1 的 L2/R2/L3/R3 是 bit12–15（4096…32768），
        // 3DS 的 ZL/ZR 也在 14/15，掩码本来就是 int，放开不会影响原有位。
        final boolean ok = mask > 0 && mask <= 0xFFFF;
        if (ok) {
            final int fm = mask, fms = ms;
            keyMasks.put(TAP_CID, fm);
            keyTimes.put(TAP_CID, System.currentTimeMillis());
            bumpPad();
            pushUnion();
            Thread t = new Thread(() -> {
                try { Thread.sleep(fms); } catch (InterruptedException ignored) {}
                Integer cur = keyMasks.get(TAP_CID);
                // 只有还停在这一发脉冲上才清：连点两颗键时后一发会把前者的定时器盖掉
                if (cur != null && cur == fm) {
                    keyMasks.remove(TAP_CID);
                    bumpPad();
                    pushUnion();
                }
            }, "tap-release");
            t.setDaemon(true);
            t.start();
        }
        String html = "<!DOCTYPE html><meta charset=\"utf-8\">"
                + "<meta http-equiv=\"refresh\" content=\"0;url=" + to + "\">"
                + "<title>DualPane 按键</title>"
                + "<style>body{background:#0D1014;color:#E6EDF3;font:16px/1.6 system-ui,sans-serif;padding:16px}"
                + "a{color:#7CB7F5}</style>"
                + "<p>" + (ok ? "已按下" : "参数不对（需要 m=掩码）")
                + " · <a href=\"" + to + "\">回按键页</a></p>";
        respond(out, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 【0.1.211 / 0.1.319】ROM 推送上传的**硬上限**（防呆），真正的门是「剩余空间」——
     * 以前死卡 64MB 把 CIA/NDS 全挡在外面，现在按 `dir.getUsableSpace()` 判，这里只兜极端值。
     */
    private static final long ROM_UPLOAD_MAX = 16L * 1024 * 1024 * 1024;

    /**
     * 【0.1.211】`/api/rom/upload?name=` —— 对方把 ROM 推到主机库。
     *
     * 落盘位置与扫描器认的目录一致（`roms/<机种>/`），写完立刻 `library.scan()`，
     * 主机菜单里就能看到新条目；不整份读进内存，边收边写。
     * 扩展名决定机种，不信任客户端自报 —— 放错目录的 ROM 扫不出来，用户会以为"传失败了"。
     */
    private void handleRomUpload(OutputStream out, String path, InputStream in, long len)
            throws IOException {
        String name = queryParam(path, "name");
        if (name == null || name.trim().isEmpty()) name = "rom.bin";
        name = safeFileName(name);
        String ext = name.lastIndexOf('.') > 0
                ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.US) : "";
        String sys = sysForRomExt(ext);
        if (sys == null) {
            respond(out, "application/json; charset=utf-8",
                    ("{\"ok\":false,\"err\":\"不支持的扩展名 ." + jsonEscape(ext) + "\"}")
                            .getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (len <= 0) {
            respond(out, "application/json; charset=utf-8",
                    "{\"ok\":false,\"err\":\"空文件\"}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (len > ROM_UPLOAD_MAX) {
            respond(out, "application/json; charset=utf-8",
                    ("{\"ok\":false,\"err\":\"超过 " + (ROM_UPLOAD_MAX / 1024 / 1024 / 1024)
                            + "GB 上限\"}").getBytes(StandardCharsets.UTF_8));
            return;
        }
        Library lib = library;
        if (lib == null) {
            respond(out, "application/json; charset=utf-8",
                    "{\"ok\":false,\"err\":\"游戏库未就绪\"}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        java.io.File dir = new java.io.File(new java.io.File(lib.root(), "roms"), sys);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            respond(out, "application/json; charset=utf-8",
                    "{\"ok\":false,\"err\":\"建不了目录\"}".getBytes(StandardCharsets.UTF_8));
            return;
        }

        // 同名同大小 = 这一份已经传过：直接回成功，别再造「副本+1」白吃一倍空间
        java.io.File same = new java.io.File(dir, name);
        if (same.isFile() && same.length() == len) {
            respond(out, "application/json; charset=utf-8",
                    ("{\"ok\":true,\"skipped\":true,\"sys\":\"" + sys + "\",\"name\":\""
                            + jsonEscape(same.getName()) + "\",\"bytes\":" + len + "}")
                            .getBytes(StandardCharsets.UTF_8));
            diag("ROM 已在库中，跳过接收 " + same.getName() + " " + len + "B");
            return;
        }

        long usable = dir.getUsableSpace();
        if (usable > 0 && len + 64L * 1024 * 1024 > usable) {
            respond(out, "application/json; charset=utf-8",
                    ("{\"ok\":false,\"err\":\"空间不足：需要 " + ((len + 1048575) / 1048576)
                            + "MB，可用 " + (usable / 1048576) + "MB\"}")
                            .getBytes(StandardCharsets.UTF_8));
            return;
        }

        java.io.File f = uniqueFile(dir, name);
        // 先写 .part 再改名：直写目标名时断线会留半截文件，lib.scan() 会把它当 ROM 扫进库
        java.io.File part = new java.io.File(dir, f.getName() + ".part");
        long got = 0;
        try (java.io.FileOutputStream fo = new java.io.FileOutputStream(part)) {
            byte[] buf = new byte[65536];
            long left = len;
            long markAt = SystemClock.elapsedRealtime();
            while (left > 0) {
                int r = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (r <= 0) break;
                fo.write(buf, 0, r);
                left -= r;
                got += r;
                long now = SystemClock.elapsedRealtime();
                if (now - markAt >= 5000) {
                    diag("接收 " + f.getName() + " " + (got / 1048576) + "/"
                            + ((len + 1048575) / 1048576) + "MB");
                    markAt = now;
                }
            }
            fo.getFD().sync();
        } catch (IOException e) {
            part.delete();
            throw e;
        }
        if (got < len) {
            part.delete();
            diag("ROM 接收不完整，丢弃 " + part.getName() + " " + got + "/" + len);
            respond(out, "application/json; charset=utf-8",
                    ("{\"ok\":false,\"err\":\"只收到 " + got + " / " + len + " 字节，残包已丢弃\"}")
                            .getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (!part.renameTo(f)) {
            part.delete();
            respond(out, "application/json; charset=utf-8",
                    "{\"ok\":false,\"err\":\"改名失败，残包已丢弃\"}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        try {
            lib.scan(DualPaneApp.context());
        } catch (Throwable t) {
            diag("ROM 入库后扫描失败：" + t);
        }
        diag("ROM 入库 " + f.getName() + " " + got + "B → " + sys);
        respond(out, "application/json; charset=utf-8",
                ("{\"ok\":true,\"sys\":\"" + sys + "\",\"name\":\"" + jsonEscape(f.getName())
                        + "\",\"bytes\":" + got + "}").getBytes(StandardCharsets.UTF_8));
    }

    /** 只留文件名本身：路径分隔符、控制字符、Windows 非法字符一律清掉 */
    private static String safeFileName(String raw) {
        String n = raw.trim();
        int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        if (slash >= 0) n = n.substring(slash + 1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n.length() && sb.length() < 120; i++) {
            char c = n.charAt(i);
            if (c < 0x20 || "<>:\"|?*".indexOf(c) >= 0) continue;
            sb.append(c);
        }
        String s = sb.toString().trim();
        return s.isEmpty() ? "rom.bin" : s;
    }

    /** 扩展名 → SystemDef.id（与扫描器认的目录名一致）；不认识返回 null */
    private static String sysForRomExt(String ext) {
        switch (ext) {
            case "nes": return SystemDef.NES.id;
            case "nds": return SystemDef.NDS.id;
            case "3ds":
            // 【0.1.319】CIA 属 3DS 安装包：以前这里没有它，GB 级的包会被当「不支持扩展名」直接拒
            case "cia":
            case "cci":
                return SystemDef.S3DS.id;
            case "gba": return SystemDef.GBA.id;
            case "gb": return SystemDef.GB.id;
            case "gbc": return SystemDef.GBC.id;
            case "sfc":
            case "smc": return SystemDef.SNES.id;
            case "md":
            case "gen": return SystemDef.MD.id;
            case "gg": return SystemDef.GG.id;
            case "sms": return SystemDef.SMS.id;
            case "pce": return SystemDef.PCE.id;
            case "zip": return SystemDef.ARCADE.id;
            default: return null;
        }
    }

    /** 同名不覆盖：a.nes → a (2).nes，避免把别人刚传的档顶掉 */
    private static java.io.File uniqueFile(java.io.File dir, String name) {
        java.io.File f = new java.io.File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String tail = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; i < 100; i++) {
            java.io.File alt = new java.io.File(dir, base + " (" + i + ")" + tail);
            if (!alt.exists()) return alt;
        }
        return f;
    }

    /** 各席位当前掩码，给 SSE 订阅端用：{"m":[0,p1,p2,p3,p4]}
     *  P1 与 pushUnion 同口径：主机自己的按键 + 副屏页按键 + pad1 席位合在一起，
     *  这样中枢模式下主机本人也能当 1P，不必再开一个手柄页。 */
    private String padJson() {
        StringBuilder sb = new StringBuilder("{\"m\":[0");
        for (int slot = 1; slot <= Devices.MAX_SLOT; slot++) {
            Integer v = keyMasks.get("pad" + slot);
            int m = v == null ? 0 : v.intValue();
            if (slot == 1) m |= hostMask | rtcMask;
            sb.append(',').append(m);
        }
        return sb.append("],\"hub\":").append(hub).append('}').toString();
    }

    /**
     * 【0.1.207】`/api/pad` —— SSE 下发 pad 掩码。
     *
     * 电视/副屏在本地跑内核时，画面不过网，但输入要过来：它订阅这条流，
     * 主机这边任何一路（主机按键、pad 页、P1~P4 席位）变了就推一帧。
     * 没有变化时每 10 秒一个心跳注释，防止中间设备把空闲连接掐掉。
     * 写失败即视为对端断开，退出即可 —— 订阅端自己会重连。
     */
    private void servePadEvents(OutputStream out) throws IOException {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\n"
                + "Cache-Control: no-store\r\nConnection: keep-alive\r\n"
                + "Access-Control-Allow-Origin: *\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        long seq;
        synchronized (padLock) {
            seq = padSeq;
        }
        out.write(("data: " + padJson() + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        long last = seq;
        long lastHb = SystemClock.elapsedRealtime();
        diag("pad SSE 订阅开始");
        while (running) {
            synchronized (padLock) {
                if (padSeq == last) {
                    try {
                        padLock.wait(150);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                seq = padSeq;
            }
            if (seq != last) {
                last = seq;
                out.write(("data: " + padJson() + "\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                lastHb = SystemClock.elapsedRealtime();
            } else if (SystemClock.elapsedRealtime() - lastHb > 10000) {
                out.write(": hb\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                lastHb = SystemClock.elapsedRealtime();
            }
        }
    }

    /**
     * 副屏独立布局：GET 读 RemoteProfile，POST 写 RemoteProfile。     * 主机本机布局仍走 /api/adjust（AdjustBus），两者互不覆盖。
     */
    private void handleRemote(OutputStream out, byte[] body, boolean isPost) throws IOException {
        if (isPost) {
            java.util.Map<String, String> f = new java.util.HashMap<>();
            String text = new String(body, StandardCharsets.UTF_8);
            for (String pair : text.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                try {
                    f.put(pair.substring(0, eq),
                            URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
                } catch (Exception ignored) {
                }
            }
            RemoteProfile p = RemoteProfile.get();
            boolean reportOnly = "1".equals(f.get("report"));
            String src = f.get("src");
            boolean priority = "remote".equals(src)
                    && (System.currentTimeMillis() - p.lastHostMs) < 500L;
            String sid = f.get("sid");
            if (sid != null && !RemoteProfile.SID_TOP.equals(sid)
                    && !RemoteProfile.SID_BOTTOM.equals(sid)
                    && !RemoteProfile.SID_BOTH.equals(sid)) sid = null;
            p.applyRemote(sid, intOrNull(f.get("layout")), boolOrNull(f.get("main_bottom")),
                    intOrNull(f.get("scale")), boolOrNull(f.get("mirror")),
                    boolOrNull(f.get("keys")), intOrNull(f.get("dev_w")),
                    intOrNull(f.get("dev_h")), reportOnly, priority);
        }
        respond(out, "application/json",
                RemoteProfile.get().toJson().getBytes(StandardCharsets.UTF_8));
    }

    private static Integer intOrNull(String s) {
        if (s == null || s.isEmpty()) return null;
        try { return Integer.valueOf(s); } catch (NumberFormatException e) { return null; }
    }

    private static Boolean boolOrNull(String s) {
        if (s == null || s.isEmpty()) return null;
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    /**
     * 主机本机画面调整（0.1.63，上游同构）：GET 读、POST 写。
     * 0.1.73 起副屏网页不再用这个接口：它改读/写 /api/remote。
     */
    private void handleAdjust(OutputStream out, byte[] body, boolean isPost) throws IOException {
        if (isPost) {
            String text = new String(body, StandardCharsets.UTF_8);
            String sid = "top";
            for (String pair : text.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String k = pair.substring(0, eq);
                String v = pair.substring(eq + 1);
                if (k.equals("sid")) sid = v;
            }
            int s = "bot".equals(sid) ? AdjustBus.BOTTOM : AdjustBus.TOP;
            for (String pair : text.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String k = pair.substring(0, eq);
                String v = pair.substring(eq + 1);
                try {
                    switch (k) {
                        case "mode": {
                            int m = Integer.parseInt(v);
                            if (m >= 0 && m <= 3) AdjustBus.mode = m;
                            break;
                        }
                        case "gap":
                            AdjustBus.setGap(Integer.parseInt(v));
                            break;
                        case "aspect":
                            AdjustBus.setAspect(Integer.parseInt(v));
                            break;
                        case "upright":
                            AdjustBus.setUpright("1".equals(v) || "true".equals(v));
                            break;
                        case "x":
                            AdjustBus.setX(s, Integer.parseInt(v));
                            break;
                        case "y":
                            AdjustBus.setY(s, Integer.parseInt(v));
                            break;
                        case "w":
                            AdjustBus.setW(s, Integer.parseInt(v));
                            break;
                        case "h":
                            AdjustBus.setH(s, Integer.parseInt(v));
                            break;
                        case "rot":
                            AdjustBus.setRot(s, Integer.parseInt(v));
                            break;
                        case "flip":
                            AdjustBus.setFlip(s, "1".equals(v) || "true".equals(v));
                            break;
                        default:
                            break;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            // 副屏改完参数，主机要重排：让 EmulatorActivity 的版本号比对发现变化
            AdjustBus.bump();
        }
        float cw = AdjustBus.upright ? AdjustBus.LOGIC_H : AdjustBus.LOGIC_W;
        float ch = AdjustBus.upright ? AdjustBus.LOGIC_W : AdjustBus.LOGIC_H;
        StringBuilder sb = new StringBuilder("{\"mode\":").append(AdjustBus.mode)
                .append(",\"cw\":").append(cw)
                .append(",\"ch\":").append(ch)
                .append(",\"gap\":").append(AdjustBus.gap)
                .append(",\"aspect\":").append(AdjustBus.aspect)
                .append(",\"aspectName\":\"").append(AdjustBus.aspectName(AdjustBus.aspect))
                .append("\",\"upright\":").append(AdjustBus.upright ? 1 : 0)
                .append(",\"top\":").append(screenAdjustJson(AdjustBus.TOP))
                .append(",\"bot\":").append(screenAdjustJson(AdjustBus.BOTTOM))
                .append('}');
        respond(out, "application/json", sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String screenAdjustJson(int sid) {
        return "{\"x\":" + AdjustBus.rx[sid]
                + ",\"y\":" + AdjustBus.ry[sid]
                + ",\"w\":" + AdjustBus.rw[sid]
                + ",\"h\":" + AdjustBus.rh[sid]
                + ",\"rot\":" + AdjustBus.rot[sid]
                + ",\"flip\":" + (AdjustBus.flip[sid] ? 1 : 0) + "}";
    }

    private String screensJson() {
        if (core == null || !core.isReady()) {
            // 【0.1.213】带 stub 标记：客户端收到它就知道"主机还没载 ROM，这不是真的屏幕清单"，
            // 不能拿它去判断"只有一个屏"，否则先开副屏、后载 ROM 时会一直卡在切不了下屏。
            return "{\"stub\":true,\"screens\":[{\"sid\":\"test\",\"w\":400,\"h\":240,\"name\":\"测试图案\"}]}";
        }
        StringBuilder sb = new StringBuilder("{\"screens\":[");
        String[] sids = core.sids();
        for (int i = 0; i < sids.length; i++) {
            String sid = sids[i];
            if (i > 0) sb.append(',');
            boolean touch = core.touchable(sid);
            String label = touch ? "下屏" : "上屏";
            sb.append("{\"sid\":\"").append(sid)
              .append("\",\"w\":").append(core.widthOf(sid))
              .append(",\"h\":").append(core.heightOf(sid))
              .append(",\"name\":\"").append(label)
              .append("\",\"touch\":").append(touch).append('}');
        }
        return sb.append("]}").toString();
    }

    /** 并集：只算 10 秒内有心跳的副屏，掉线的设备不会把键卡住。
     *  slot = 0 表示普通副屏页（不含虚拟手柄席位）；1~4 只算对应席位的 padN。 */
    private int unionFor(int slot) {
        long now = System.currentTimeMillis();
        int out = 0;
        for (Map.Entry<String, Integer> e : keyMasks.entrySet()) {
            String k = e.getKey();
            boolean isPad = k.startsWith("pad");
            if (slot == 0) {
                if (isPad) continue;                 // 普通副屏
            } else {
                if (!("pad" + slot).equals(k)) continue;   // 只认本席位
            }
            Long t = keyTimes.get(k);
            if (t != null && now - t < 10_000) out |= e.getValue();
        }
        return out;
    }

    private static String sidOf(String path) {
        int q = path.indexOf("sid=");
        if (q < 0) return null;   // 由调用方按当前内核的主屏兜底
        String v = path.substring(q + 4);
        int amp = v.indexOf('&');
        return amp < 0 ? v : v.substring(0, amp);
    }

    /**
     * 【0.1.296】`/pick` 导航页的固定选项：序号即链接里的 `p`，也是 cookie `dp_last` 的值。
     * 只认这张表，别的一律按 0 处理——既省得解析 URL 编码，也顺手堵掉开放重定向。
     *
     * 【0.1.315】收到 4 条：完整 / 兼容 / 纯手柄 / 传文件。
     * 下标 0 空着是给「回到自动判断」留位（pickTarget 只认 i > 0）。
     * 「纯手柄」只留一条 /pad-page：服务端按 UA 分给 pad.html 或 pad-legacy?pad=1，
     * 用户不用知道自己那台算新的还是老的（0.1.314 曾并列两条，功能完全重复）。
     * pad-legacy 的慢速档不单列：菜单球里一键切，另有 3 秒没出图的自动降级。
     */
    private static final String[] PICK_PATHS = {
            "/", "/rtc-page", "/pad-legacy", "/pad-page", "/rom-send"
    };

    /** cookie 里取一个键；没有返回 null */
    private static String cookieValue(String cookieHdr, String name) {
        if (cookieHdr == null || cookieHdr.isEmpty()) return null;
        for (String part : cookieHdr.split(";")) {
            String s = part.trim();
            if (s.startsWith(name + "=")) return s.substring(name.length() + 1).trim();
        }
        return null;
    }

    /** cookie 里的序号 → 目标路径；0（回到自动）或非法值返回 null（= 老实显示菜单） */
    private static String pickTarget(String v) {
        if (v == null) return null;
        try {
            int i = Integer.parseInt(v);
            return (i > 0 && i < PICK_PATHS.length) ? PICK_PATHS[i] : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 【0.1.297】白屏逃生条：每个副屏 HTML 页面顶部注入一条可点的「换一个页面」。
     * 场景是"页面渲染出来了但一片白/按钮没反应"——这时页脚、抽屉里的入口都点不到，
     * 只有 fixed 定位、纯内联样式、不依赖任何框架的这一条能浮在最上面。正常页面 1.6s 后自己收掉。
     */
    private static final String ESC_BAR = "<div id=\"escbar\" style='position:fixed;left:0;right:0;top:0;z-index:2147483647;background:#241a06;border-bottom:1px solid #6a4f12;color:#ffd479;font:13px/1.6 sans-serif;padding:6px 10px;text-align:center;cursor:pointer'><span id=\"escTip\">画面白屏或按钮没反应？</span> <a href=\"/pick?menu=1\" style='color:#8FD3FF;text-decoration:underline'>换一个页面</a></div>";

    /** 配合 ESC_BAR 的 ES5 保命脚本：捕获任何未处理错误就把条重新亮出来 */
    private static final String ESC_JS = ""
            + "<script>(function(){"
            + "var bar=document.getElementById('escbar');if(!bar)return;"
            + "var tip=document.getElementById('escTip');"
            + "function show(m){try{if(m&&tip)tip.textContent=m;bar.style.display='block';bar.setAttribute('data-warn','1');}catch(e){}}"
            + "try{"
            + "window.addEventListener('error',function(e){var m=(e&&e.message)?String(e.message):'';"
            + "show(m?('脚本出错：'+m):'脚本出错，这台设备的浏览器可能太老');},false);"
            + "window.addEventListener('unhandledrejection',function(){show('连接或网络出错，这一页可能用不了');},false);"
            + "setTimeout(function(){try{if(bar.getAttribute('data-warn'))return;"
            + "if(window.__dpBoot){bar.style.display='none';}"
            + "else{show('这一页的脚本没能跑起来，这台设备可能太老');}}catch(e){}},1600);"
            + "}catch(e){}})();</script>";

    /** 往 HTML 里塞逃生条；已经塞过、或没有 body 的原样返回 */
    private static byte[] injectEscapeBar(byte[] raw) {
        try {
            String html = new String(raw, "UTF-8");
            if (html.indexOf("id=\"escbar\"") >= 0) return raw;
            int b = html.indexOf("<body");
            if (b < 0) return raw;
            int bodyEnd = html.indexOf('>', b);
            if (bodyEnd < 0) return raw;
            int e = html.lastIndexOf("</body>");
            StringBuilder sb = new StringBuilder(html.length() + 1400);
            sb.append(html, 0, bodyEnd + 1).append(ESC_BAR);
            if (e > bodyEnd) {
                sb.append(html, bodyEnd + 1, e).append(ESC_JS).append(html, e, html.length());
            } else {
                sb.append(html, bodyEnd + 1, html.length());
            }
            return sb.toString().getBytes("UTF-8");
        } catch (Exception ex) {
            return raw;
        }
    }

    /** 输出一个 web/ 下的页面，顺带注入白屏逃生条（`/pick` 自己就是菜单，不注入） */
    private void serveHtml(OutputStream out, String asset) throws IOException {
        byte[] raw = readAsset(asset);
        if (asset.endsWith("pick.html")) {
            respond(out, "text/html; charset=utf-8", raw);
        } else {
            respond(out, "text/html; charset=utf-8", injectEscapeBar(raw));
        }
    }

    /** 302 跳转；setCookie 为 null 表示不写 cookie */
    private static void respondRedirect(OutputStream out, String location, String setCookie)
            throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 302 Found\r\nLocation: ").append(location).append("\r\n");
        if (setCookie != null) sb.append("Set-Cookie: ").append(setCookie).append("\r\n");
        sb.append("Content-Length: 0\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /**
     * 【0.1.296】现代内核白名单：能跑 rtc.html 的那一类。
     *
     * 只看「有没有 chrome/」不够——老的 Chromium 电视浏览器、安卓 4 上的 Chrome 2x 也有这个词，
     * 但 ES6 缺得厉害。所以按主版本号卡：Chrome/Chromium 系 >= 88、Firefox >= 90、Safari >= 15。
     * 【1.1.1】阈值从 51/45/9 提到 88/90/15：rtc.html 的布局靠 inset / flex gap / clamp / min / max，
     * 版本不够时不是白屏而是**布局错位**（按键挤一团压住 HUD），比白屏更难判断，索性统一交给兼容版。
     * 卡不进来的既不判老也不判新，交给 `/pick` 让用户自己选（多点一下，不会白屏）。
     */
    private static boolean isModernBrowser(String ua) {
        if (ua == null || ua.isEmpty()) return false;
        String u = ua.toLowerCase(Locale.US);
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("(chrome|crios|edg|opr|samsungbrowser)/(\\d+)").matcher(u);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(2)) >= 88;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        m = java.util.regex.Pattern.compile("(firefox|fxios)/(\\d+)").matcher(u);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(2)) >= 90;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        if (u.contains("safari/")) {
            m = java.util.regex.Pattern.compile("version/(\\d+)").matcher(u);
            if (m.find()) {
                try {
                    return Integer.parseInt(m.group(1)) >= 15;
                } catch (NumberFormatException ignored) {
                    return false;
                }
            }
        }
        return false;
    }

    /** 请求里没带 sid 时，落到当前内核的主屏。
     *  另支持别名：sid=bottom/touch → 可触摸屏，sid=top/main → 主屏（C-2 单屏模式）。 */
    /**
     * 【0.1.291】老内核识别：这些 UA 跑不动 rtc.html 的 ES6，进根地址必须给兼容版。
     *
     * 注意 EdgeHTML 是 `Edge/`，Chromium Edge 是 `Edg/`（少一个 e），别写成一样。
     * Wii U / 3DS 浏览器 UA 里带 `Nintendo`，一并归进来。
     */
    private static boolean isLegacyBrowser(String ua) {
        if (ua == null || ua.isEmpty()) return false;
        String u = ua.toLowerCase(Locale.US);
        if (u.contains("msie ")) return true;          // IE 10 及以下
        if (u.contains("trident/")) return true;       // IE 11
        if (u.contains("edge/")) return true;          // EdgeHTML（WP10 移动版也在内）
        if (u.contains("windows phone")) return true;
        if (u.contains("android 4.")) return true;
        // 【1.1.1】Chromium 系再按主版本卡 CSS 能力，不只看「有没有 Chrome」。
        // rtc.html 用了 inset(87) / flex gap(84) / clamp·min·max(79)，低于 88 的内核这些声明
        // 是整条失效、页面**不白屏**——表现是按键挤成一团压住左上 HUD（用户车机现场照）。
        // 车机、电视盒正好落在这个区间（Chrome/6x~8x），UA 里带 Chrome 就被上面当成现代页放进去了。
        java.util.regex.Matcher chr =
                java.util.regex.Pattern.compile("(chrome|crios|edg|opr|samsungbrowser)/(\\d+)").matcher(u);
        if (chr.find()) {
            try {
                if (Integer.parseInt(chr.group(2)) < 88) return true;
            } catch (NumberFormatException ignored) {
            }
        }
        // 【0.1.301】Switch 上的 chromium-nx 是**完整 Chromium**，它的 UA 里既有 `Nintendo` 也有
        // `Chrome/1xx`。以前一行 `contains("nintendo")` 把它和 Wii U / 3DS 的 NintendoBrowser
        // 一起打进了兼容版，等于「Switch 一进根地址就只配拿到 pad-legacy」——P0-6 W1 卡在这。
        // 判据改成「带 Nintendo 且**没有** Chrome」：真老内核（Wii U / 3DS / Switch 系统浏览器）
        // 的 UA 都无 Chrome，chromium-nx 有。宁可让新内核走现代页再自动降级，也不要一上来就砍功能。
        if (u.contains("nintendo") && !u.contains("chrome/") && !u.contains("cros/")) return true;
        // 真 Safari 5/6 才拦。注意别用 contains("safari/5")：Chrome 的 UA 里都有
        // "Safari/537.36"，那样会把所有安卓 Chrome 一起打成老内核（0.1.291 第一次编出来就踩了）。
        if (!u.contains("chrome/") && !u.contains("crios/")) {
            java.util.regex.Matcher m =
                    java.util.regex.Pattern.compile("safari/(\\d+)").matcher(u);
            if (m.find()) {
                try {
                    if (Integer.parseInt(m.group(1)) < 7) return true;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return false;
    }

    /**
     * 【0.1.291】`GET /snap?sid=top|bottom|<sid>` —— 单帧图（JPEG 或无损档下的 PNG）。
     *
     * 存在的意义：IE/EdgeHTML 那代浏览器对 `multipart/x-mixed-replace` 支持很差，
     * MJPEG 的 `<img>` 永远不出图。页面每 600ms 把 `src` 换成一个带时间戳的 /snap 地址，
     * 就变成 1.7fps 的幻灯片 —— 看菜单、看剧情文字够用，动作类认命。
     * 直接读编码缓存，不加锁、不再压一遍，对推流线程零打扰。
     */
    private void handleSnap(OutputStream out, String path) throws IOException {
        String sid = resolveSid(path);
        byte[] f = latestBySid.get(sid);
        if (f == null && core != null && core.isReady()) {
            try {
                android.graphics.Bitmap b = core.frame(sid);
                if (b != null) f = compressForStream(b, sid);
            } catch (Throwable ignored) {
            }
        }
        if (f == null) {
            respond(out, "text/plain; charset=utf-8",
                    "no frame yet".getBytes(StandardCharsets.UTF_8));
            return;
        }
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + mimeOf(f)
                + "\r\nContent-Length: " + f.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(f);
        out.flush();
    }

    private String resolveSid(String path) {        String sid = sidOf(path);
        boolean ready = core != null && core.isReady();
        if (sid != null) {
            if ("bottom".equals(sid) || "touch".equals(sid)) {
                return ready ? core.touchSid() : "nds.bottom";
            }
            if ("top".equals(sid) || "main".equals(sid)) {
                return ready ? core.primarySid() : "nds.top";
            }
            return sid;
        }
        return ready ? core.primarySid() : "nds.top";
    }

    /** 从 query 里取一个参数（没有就返回 null）。 */
    private static String queryParam(String path, String key) {
        int q = path.indexOf('?');
        if (q < 0) return null;
        for (String pair : path.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            if (!pair.substring(0, eq).equals(key)) continue;
            try {
                return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private void handleTouch(OutputStream out, byte[] body) throws IOException {
        String text = new String(body, StandardCharsets.UTF_8);
        float x = -1f, y = -1f;
        String action = "move";
        String sid = null;
        for (String pair : text.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq);
            String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
            if (k.equals("x")) x = Float.parseFloat(v);
            else if (k.equals("y")) y = Float.parseFloat(v);
            else if (k.equals("action")) action = v;
            else if (k.equals("sid")) sid = v;
        }
        InputPolicy policy = InputPolicy.get();
        // 副机接管默认关闭；开启后仍受 60ms 去重窗口约束（本机刚碰过就让本机）。
        if (!policy.remoteTouch || policy.remoteShouldDrop()) {
            // 0.1.194 探针：副屏「点不动」最常见的原因就是这个开关没开，限频记一条
            long nowDiag = SystemClock.elapsedRealtime();
            if (nowDiag - diagLastTouchLog > 5000) {
                diagLastTouchLog = nowDiag;
                diag("touch 被丢弃 " + (policy.remoteTouch ? "（本机刚碰过，60ms 去重）"
                        : "（主机设置「副机接管下屏」未开）"));
            }
            respond(out, "application/json", "{\"ok\":true,\"skipped\":1}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        policy.noteRemoteTouch();
        final boolean ready = core != null && core.isReady();
        if (ready) {
            final String touchSid = sid != null ? sid : core.touchSid();
            if (core.touchable(touchSid)) {
                if (x >= 0 && y >= 0) {
                    lastTouchX = x;
                    lastTouchY = y;
                    lastTouchAt.set(System.currentTimeMillis());
                    if ("up".equals(action)) core.releaseTouch();
                    else core.touch(touchSid, x, y);
                } else if ("up".equals(action)) {
                    core.releaseTouch();
                }
            }
        }
        respond(out, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
    }

    private void respond(OutputStream out, String type, byte[] body) throws IOException {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + type
                + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    /**
     * 0.1.193：`/apk` —— 把主机自己这份安装包直接发给副屏。
     *
     * 60MB 不读内存，边读边写；带 Content-Disposition（浏览器会存成 DualPane-版本.apk），
     * 支持 `Range: bytes=a-b`（下载器重试、断点续传都会带这个头）。
     */
    private void serveApk(OutputStream out, String rangeHeader) throws IOException {
        String p = apkPath;
        if (p == null || p.isEmpty()) {
            notFound(out, "apk not ready");
            return;
        }
        java.io.File f = new java.io.File(p);
        if (!f.isFile()) {
            notFound(out, "apk missing");
            return;
        }
        String fileName = "DualPane-" + (apkVer.isEmpty() ? "client" : apkVer.replace('+', '-')) + ".apk";
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long total = raf.length();
            long start = 0;
            long end = total - 1;
            boolean partial = false;
            if (rangeHeader != null && rangeHeader.toLowerCase(Locale.ROOT).startsWith("bytes=")) {
                String spec = rangeHeader.substring(6).trim();
                int dash = spec.indexOf('-');
                if (dash > 0) {
                    String a = spec.substring(0, dash).trim();
                    String b = spec.substring(dash + 1).trim();
                    try {
                        start = a.isEmpty() ? 0 : Long.parseLong(a);
                        end = b.isEmpty() ? total - 1 : Long.parseLong(b);
                    } catch (NumberFormatException nfe) {
                        notFound(out, "bad range");
                        return;
                    }
                    partial = true;
                }
            }
            if (start < 0) start = 0;
            if (end >= total) end = total - 1;
            if (start > end || start >= total) {
                out.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */"
                        + total + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
                return;
            }
            long len = end - start + 1;
            StringBuilder head = new StringBuilder();
            head.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
            head.append("Content-Type: application/vnd.android.package-archive\r\n");
            head.append("Content-Disposition: attachment; filename=\"").append(fileName).append("\"\r\n");
            head.append("Content-Length: ").append(len).append("\r\n");
            head.append("Accept-Ranges: bytes\r\n");
            if (partial) {
                head.append("Content-Range: bytes ").append(start).append('-').append(end)
                        .append('/').append(total).append("\r\n");
            }
            head.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n");
            out.write(head.toString().getBytes(StandardCharsets.UTF_8));
            raf.seek(start);
            copy(raf, out, len);
            out.flush();
        }
    }

    // ---------------- B 通道：前端与 ROM（T1-1 / T1-2） ----------------

    private static final String EMU_ASSET_ROOT = "webemu/";

    /**
     * /emu、/emu/、/emu/js/app.js?v=152 → assets/webemu/…
     * 只在这里挂 COOP/COEP：wasm 线程版内核要 SharedArrayBuffer，别的页面别跟着受影响。
     */
    private void serveEmu(OutputStream out, String rawPath) throws IOException {
        String p = rawPath;
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        if (p.equals("/emu") || p.equals("/emu/")) p = "/emu/index.html";
        String rel = p.substring("/emu".length());
        if (rel.startsWith("/")) rel = rel.substring(1);
        if (rel.isEmpty()) rel = "index.html";
        if (rel.contains("..")) {
            notFound(out, "bad path");
            return;
        }
        byte[] body;
        try {
            body = readAsset(EMU_ASSET_ROOT + rel);
        } catch (IOException e) {
            notFound(out, "no such asset: " + rel);
            return;
        }
        boolean html = rel.endsWith(".html");
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + mimeOf(rel)
                + "\r\nContent-Length: " + body.length
                + "\r\nCross-Origin-Opener-Policy: same-origin"
                + "\r\nCross-Origin-Embedder-Policy: require-corp"
                + "\r\nCross-Origin-Resource-Policy: cross-origin"
                + "\r\nCache-Control: " + (html ? "no-store" : "max-age=3600")
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    /**
     * /rom/<romId>：只按库里的 id 找文件，路径参数一律进不来。
     * 支持 `Range: bytes=a-b`（wasm 内核会分段拉），SAF 条目没有定位能力，整份下发。
     */
    private void serveRom(OutputStream out, String rawPath, String rangeHeader) throws IOException {
        String id = rawPath.substring("/rom/".length());
        int q = id.indexOf('?');
        if (q >= 0) id = id.substring(0, q);
        if (id.isEmpty()) {
            notFound(out, "missing romId");
            return;
        }
        Library lib = library;
        RomEntry e = lib == null ? null : lib.byRomId(id);
        if (e == null) {
            notFound(out, "unknown romId");
            return;
        }
        if (e.missing) {
            notFound(out, "rom is missing on disk");
            return;
        }
        String type = mimeOf(e.name == null ? "" : e.name);
        if (e.path != null) {
            File f = new File(e.path);
            if (!f.isFile()) {
                notFound(out, "file not found");
                return;
            }
            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                long total = raf.length();
                long start = 0;
                long end = total - 1;
                boolean partial = false;
                if (rangeHeader != null && rangeHeader.toLowerCase(Locale.ROOT).startsWith("bytes=")) {
                    String spec = rangeHeader.substring(6).trim();
                    int dash = spec.indexOf('-');
                    if (dash > 0) {
                        String a = spec.substring(0, dash).trim();
                        String b = spec.substring(dash + 1).trim();
                        try {
                            start = a.isEmpty() ? 0 : Long.parseLong(a);
                            end = b.isEmpty() ? total - 1 : Long.parseLong(b);
                        } catch (NumberFormatException nfe) {
                            notFound(out, "bad range");
                            return;
                        }
                        partial = true;
                    }
                }
                if (start < 0) start = 0;
                if (end >= total) end = total - 1;
                if (start > end || start >= total) {
                    out.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */"
                            + total + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    return;
                }
                long len = end - start + 1;
                StringBuilder head = new StringBuilder();
                head.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
                head.append("Content-Type: ").append(type).append("\r\n");
                head.append("Content-Length: ").append(len).append("\r\n");
                head.append("Accept-Ranges: bytes\r\n");
                if (partial) {
                    head.append("Content-Range: bytes ").append(start).append('-').append(end)
                            .append('/').append(total).append("\r\n");
                }
                head.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n");
                out.write(head.toString().getBytes(StandardCharsets.UTF_8));
                raf.seek(start);
                copy(raf, out, len);
                out.flush();
            } catch (SecurityException se) {
                notFound(out, "no permission to read rom");
            }
            return;
        }
        if (e.uri != null) {
            // SAF：ContentResolver 的流不支持定位，只能整份给（T1-2 的已知局限）
            try (InputStream in = lib.openStream(e)) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                byte[] body = bos.toByteArray();
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + type
                        + "\r\nContent-Length: " + body.length
                        + "\r\nAccept-Ranges: none"
                        + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
            }
        } else {
            notFound(out, "entry has no location");
        }
    }

    // ---------------- 存档真源（T4-1） ----------------

    /**
     * `/api/save?sys=<system>&id=<romId>[&seq=n][&src=dev]`
     *  - GET  → 200 battery.srm（ETag: s<seq>-<size>，没有档就是 0 字节 + ETag s0-0）
     *  - POST → body 即存档字节；seq 旧于已存值返回 409 + latestSeq，不覆盖
     * `/api/save/meta?sys=&id=` 只回 meta（seq / size / at / source / etag）。
     */
    private void handleSaveStore(OutputStream out, String path, String requestLine,
                                 byte[] body) throws IOException {
        SaveStore store = saveStore;
        if (store == null) {
            notFound(out, "library not ready");
            return;
        }
        String sys = queryParam(path, "sys");
        String id = queryParam(path, "id");
        if (sys == null || id == null || sys.isEmpty() || id.isEmpty()) {
            notFound(out, "need sys and id");
            return;
        }
        boolean post = requestLine.startsWith("POST") || requestLine.startsWith("PUT");

        // T4-3 会话锁：同一 romId 同时只让一台设备写
        if (path.startsWith("/api/session")) {
            String dev = queryParam(path, "dev");
            String op = queryParam(path, "op");
            if ("close".equals(op)) {
                store.release(sys, id, dev);
                respond(out, "application/json; charset=utf-8",
                        "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            } else if ("touch".equals(op)) {
                store.touch(sys, id, dev);
                respond(out, "application/json; charset=utf-8",
                        "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            } else {
                respond(out, "application/json; charset=utf-8",
                        store.acquire(sys, id, dev).getBytes(StandardCharsets.UTF_8));
            }
            return;
        }

        // T4-5 存档槽清单
        if (path.startsWith("/api/save/slots")) {
            respond(out, "application/json; charset=utf-8",
                    store.slotsJson(sys, id).getBytes(StandardCharsets.UTF_8));
            return;
        }

        // 单个存档槽：GET 读槽、POST 写槽 / use=1 用此槽覆盖当前档 / save=1 把当前档存进此槽
        if (path.startsWith("/api/save/slot")) {
            int n = (int) longParam(path, "slot");
            if (n < 1 || n > SaveStore.MAX_SLOTS) {
                notFound(out, "slot out of range (1.." + SaveStore.MAX_SLOTS + ")");
                return;
            }
            if (!post) {
                byte[] slotData = store.readSlot(sys, id, n);
                if (slotData == null) {
                    notFound(out, "empty slot");
                    return;
                }
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream"
                        + "\r\nContent-Length: " + slotData.length
                        + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.write(slotData);
                out.flush();
                return;
            }
            boolean ok;
            if ("1".equals(queryParam(path, "use"))) {
                ok = store.useSlot(sys, id, n);
            } else if ("1".equals(queryParam(path, "save"))) {
                ok = store.saveCurrentToSlot(sys, id, n);
            } else {
                ok = body != null && body.length > 0 && store.writeSlot(sys, id, n, body);
            }
            respond(out, "application/json; charset=utf-8",
                    ("{\"ok\":" + ok + "}").getBytes(StandardCharsets.UTF_8));
            return;
        }

        if (path.startsWith("/api/save/meta")) {
            respond(out, "application/json; charset=utf-8",
                    store.metaJson(sys, id).getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (post) {
            if (body == null || body.length == 0) {
                respond(out, "application/json; charset=utf-8",
                        "{\"ok\":false,\"err\":\"empty body\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            // 撞档：客户端拿着「打开时那份 ETag」回来，对不上说明这期间别人写过
            String ifMatch = queryParam(path, "ifmatch");
            String latest = store.etagOf(sys, id);
            if (ifMatch != null && !ifMatch.isEmpty() && !ifMatch.equals(latest)) {
                long latestSeq = store.seq(sys, id);
                respond(out, "application/json; charset=utf-8",
                        ("{\"ok\":false,\"err\":\"conflict\",\"latestEtag\":\"" + latest
                                + "\",\"latestSeq\":" + latestSeq + "}")
                                .getBytes(StandardCharsets.UTF_8));
                return;
            }
            long seq = longParam(path, "seq");
            String src = queryParam(path, "src");
            long next = store.write(sys, id, body, seq, src);
            if (next <= 0) {
                long latestSeq = store.seq(sys, id);
                respond(out, "application/json; charset=utf-8",
                        ("{\"ok\":false,\"err\":\"stale seq\"," + "\"latestSeq\":" + latestSeq + "}")
                                .getBytes(StandardCharsets.UTF_8));
                return;
            }
            store.touch(sys, id, src);
            respond(out, "application/json; charset=utf-8",
                    ("{\"ok\":true,\"seq\":" + next + ",\"size\":" + body.length
                            + ",\"etag\":\"" + store.etagOf(sys, id) + "\"}")
                            .getBytes(StandardCharsets.UTF_8));
            return;
        }
        byte[] data = store.read(sys, id);
        if (data == null) data = new byte[0];
        long seq = store.seq(sys, id);
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream"
                + "\r\nContent-Length: " + data.length
                + "\r\nETag: \"" + SaveStore.etag(seq, data.length) + "\""
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.flush();
    }

    private static long longParam(String path, String key) {
        String v = queryParam(path, key);
        if (v == null || v.isEmpty()) return 0;
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static void copy(RandomAccessFile in, OutputStream out, long len) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long left = len;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n <= 0) break;
            out.write(buf, 0, n);
            left -= n;
        }
    }

    private static void copy(InputStream in, OutputStream out, long len) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long left = len;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n <= 0) break;
            out.write(buf, 0, n);
            left -= n;
        }
    }

    private void notFound(OutputStream out, String why) throws IOException {
        byte[] body = ("404 " + (why == null ? "" : why)).getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.1 404 Not Found\r\nContent-Type: text/plain; charset=utf-8"
                + "\r\nContent-Length: " + body.length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    /** ROM 清单 JSON：前端用来列条目，也用来判断哪些机种还没接入。 */
    private static String romsJson() {
        org.json.JSONArray arr = new org.json.JSONArray();
        Library lib = library;
        if (lib != null) {
            for (RomEntry e : lib.all()) {
                try {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("id", e.romId);
                    o.put("name", e.name == null ? "" : e.name);
                    o.put("sys", e.system == null ? "" : e.system);
                    o.put("size", e.size);
                    o.put("missing", e.missing);
                    SystemDef d = e.def();
                    o.put("runnable", d != null && d.runnable());
                    o.put("mode", d == null ? "" : d.mode);
                    arr.put(o);
                } catch (Throwable ignored) {
                }
            }
        }
        return "{\"items\":" + arr.toString() + "}";
    }

    /**
     * 【0.1.319】`GET /api/peer` —— 对等身份，扫描端靠它认出「谁是谁」。
     *
     * id 用来去重（同一台设备两个网卡地址只留一条），name 直接给人看，
     * port 报实际监听端口（PORT 运行时可改，写死会让改过端口的机器连不上）。
     * 老版本没有这个接口，扫描端退回 /api/time 200 并标「旧版」。
     */
    private String peerJson() {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            android.content.Context ctx = DualPaneApp.context();
            o.put("ok", true);
            o.put("proto", PEER_PROTO);
            o.put("id", PeerId.get(ctx));
            o.put("name", PeerId.name());
            o.put("ver", PeerId.versionName(ctx));
            o.put("vc", PeerId.versionCode(ctx));
            o.put("port", PORT);
            Library lib = library;
            o.put("lib", lib == null ? 0 : lib.all().size());
            o.put("streaming", clients.get() > 0);
        } catch (Throwable ignored) {
            // 身份接口挂了不该影响推流：宁可变空对象，也不抛
        }
        return o.toString();
    }

    private void respondJson(OutputStream out, String json) throws IOException {
        respond(out, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    /** 没配对时的统一应答：只报「我是谁」，配对码不出门 —— 出了等于没锁。 */
    private void needPair(OutputStream out) throws IOException {
        respondJson(out, "{\"ok\":false,\"needPair\":true,\"name\":\"" + jsonEscape(PeerId.name())
                + "\",\"id\":\"" + PeerId.get(DualPaneApp.context()) + "\",\"port\":" + PORT + "}");
    }

    /** 【0.1.319】配对：POST {"id","code"}，码对就记进白名单。 */
    private void handlePeerPair(OutputStream out, InputStream in, int len) throws IOException {
        String body = len > 0 ? new String(readBody(in, len), StandardCharsets.UTF_8) : "";
        String id = "";
        String code = "";
        try {
            org.json.JSONObject o = new org.json.JSONObject(body);
            id = o.optString("id", "");
            code = o.optString("code", "");
        } catch (Throwable ignored) {
        }
        android.content.Context ctx = DualPaneApp.context();
        if (id == null || id.trim().isEmpty()) {
            respondJson(out, "{\"ok\":false,\"err\":\"缺少设备 ID\"}");
            return;
        }
        if (!PeerAuth.code(ctx).equals(code == null ? "" : code.trim())) {
            diag("配对被拒：码不对 " + id);
            respondJson(out, "{\"ok\":false,\"err\":\"配对码不对\"}");
            return;
        }
        PeerAuth.pair(ctx, id.trim());
        diag("已配对 " + id.trim());
        respondJson(out, "{\"ok\":true,\"paired\":" + PeerAuth.count(ctx) + "}");
    }

    /** 【0.1.319】远端库清单：已配对设备才给，结构沿用 /api/emu/roms 便于复用解析。 */
    private void handlePeerRoms(OutputStream out, String peerHdr) throws IOException {
        android.content.Context ctx = DualPaneApp.context();
        if (!PeerAuth.isPaired(ctx, peerHdr)) {
            needPair(out);
            return;
        }
        respondJson(out, "{\"ok\":true,\"name\":\"" + jsonEscape(PeerId.name())
                + "\",\"port\":" + PORT + ",\"roms\":" + romsJson() + "}");
    }

    /** 【0.1.319】遥控起主机：交给前台界面确认后载入 + 起副屏，回带 padUrl 的 JSON。 */
    private void handleHostStart(OutputStream out, InputStream in, int len, String peerHdr) throws IOException {
        android.content.Context ctx = DualPaneApp.context();
        if (!PeerAuth.isPaired(ctx, peerHdr)) {
            needPair(out);
            return;
        }
        String body = len > 0 ? new String(readBody(in, len), StandardCharsets.UTF_8) : "";
        String romId = "";
        try {
            romId = new org.json.JSONObject(body).optString("romId", "");
        } catch (Throwable ignored) {
        }
        if (romId == null || romId.trim().isEmpty()) {
            respondJson(out, "{\"ok\":false,\"err\":\"缺少 romId\"}");
            return;
        }
        diag("远端请求起主机 romId=" + romId);
        respondJson(out, HostCommand.start(romId.trim()));
    }

    private void handleHostStop(OutputStream out, String peerHdr) throws IOException {
        android.content.Context ctx = DualPaneApp.context();
        if (!PeerAuth.isPaired(ctx, peerHdr)) {
            needPair(out);
            return;
        }
        // 不因远端一句请求就杀游戏：远端掉线不该掀掉主机玩家正在玩的进度。
        respondJson(out, "{\"ok\":true,\"note\":\"主机不会因远端请求退出游戏\"}");
    }

    /** 【0.1.319】解绑：POST {"id"}；不带 id 就是全部解绑（换机、卖机的出口）。 */
    private void handlePeerUnpair(OutputStream out, InputStream in, int len) throws IOException {
        String body = len > 0 ? new String(readBody(in, len), StandardCharsets.UTF_8) : "";
        String id = "";
        try {
            id = new org.json.JSONObject(body).optString("id", "");
        } catch (Throwable ignored) {
        }
        android.content.Context ctx = DualPaneApp.context();
        if (id == null || id.trim().isEmpty()) {
            for (String s : PeerAuth.paired(ctx)) PeerAuth.unpair(ctx, s);
        } else {
            PeerAuth.unpair(ctx, id.trim());
        }
        respondJson(out, "{\"ok\":true,\"paired\":" + PeerAuth.count(ctx) + "}");
    }

    private static String mimeOf(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".html")) return "text/html; charset=utf-8";
        if (n.endsWith(".js") || n.endsWith(".mjs")) return "application/javascript; charset=utf-8";
        if (n.endsWith(".wasm")) return "application/wasm";
        if (n.endsWith(".css")) return "text/css; charset=utf-8";
        if (n.endsWith(".json")) return "application/json; charset=utf-8";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".svg")) return "image/svg+xml";
        return "application/octet-stream";
    }

    private byte[] readAsset(String name) throws IOException {
        try (InputStream is = assets.open(name)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') bos.write(c);
        }
        if (c == -1 && bos.size() == 0) return null;
        return bos.toString("UTF-8");
    }

    private static byte[] readBody(InputStream in, int length) throws IOException {
        byte[] body = new byte[Math.max(length, 0)];
        int read = 0;
        while (read < length) {
            int n = in.read(body, read, length - read);
            if (n <= 0) break;
            read += n;
        }
        return body;
    }
}

