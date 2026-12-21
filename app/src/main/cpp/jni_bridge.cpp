// DualPane: melonDS JNI 桥（M0 第二半）
// 闭环：载入 ROM → 逐帧运行 → 取上/下屏像素交给 Java 编码推流。
// 音频、存档、金手指、固件选择留到后续阶段。

#include <jni.h>

#include <memory>
#include <string>
#include <fstream>
#include <vector>
#include <atomic>
#include <unistd.h>
#include <errno.h>
#include <signal.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <dlfcn.h>
#include <unwind.h>
#include <ucontext.h>
#include <android/log.h>
#include <sys/system_properties.h>   // 【0.1.250】探针总开关读系统属性
#include <new>
#include <exception>
#include <mutex>
#include <chrono>
#include <thread>
#include <vector>
#include <array>

#include "NDS.h"
#include "ARDatabaseDAT.h"   // 【0.1.267】usrcheat.dat 金手指库（按游戏码取那一段）
#include "ARMJIT.h"   // 【0.1.223-dev】dump JIT 块用
#include "Platform.h"
#include "NDSCart.h"
#include "GPU.h"
#include "GPU_Soft.h"
#include "SPI_Firmware.h"
#include "Savestate.h"
#include "gl_context_nds.h"

#if defined(OGLRENDERER_ENABLED)
#include "GPU_OpenGL.h"
#include <GLES3/gl3.h>
#define DP_HAS_GL 1
#else
#define DP_HAS_GL 0
#endif

#define DP_TAG "DualPaneNDS"

using melonDS::u8;

// 【0.1.181】给 GPU3D_OpenGL.cpp 用的开关：多边形 attr bit14（深度相等测试）
// 走严格 GL_EQUAL 还是上游的 GL_LEQUAL。声明在 melonDS 命名空间里，定义也必须在这里。
namespace melonDS { bool gDualPaneDepthEqStrict = false; }
// 【0.1.182】雾效 / 边缘标记的 A/B 开关，定义同上（声明在 GPU3D_OpenGL.cpp）。
namespace melonDS { bool gDualPaneNoFog = false; }
namespace melonDS { int gDualPaneFogDebug = 0; }
namespace melonDS { int gDualPaneUvDbg = 0; }    // 【0.1.274-D】贴图/UV 诊断档：0 关 1 UV小数 2 贴图色 3 纯几何 4 放大倍数 5 顶点色
namespace melonDS { int gDualPaneAffine = 1; }   // 【0.1.274-C】1=仿射插值（NDS 硬件语义）
namespace melonDS { int gDualPaneBigPoly = 0; }   // 【0.1.274-C 诊断】大面片贴图探针开关
namespace melonDS { int gDualPaneBigPolyLines = 0; }
namespace melonDS { bool gDualPaneNoEdge = false; }
// 【0.1.250】诊断探针总开关：默认 0 = 全部不跑（每帧 glReadPixels 会强制管线同步，
// 实测把 NDS 内核耗时从 ~10ms 抬到 30~40ms）。需要时 `adb shell setprop debug.dualpane.ndsprobe 1`。
namespace melonDS { int gDualPaneProbe = 0; }
// 【0.1.250】贴图缓存校验档次：0=旧行为 1=每帧全丢 2=逐条重算哈希（默认 2，修复串图/白云变形）
// `adb shell setprop debug.dualpane.ndstexflush 0|1|2`
namespace melonDS { int gDualPaneTexFlush = 2; }
using melonDS::u32;
using melonDS::u16;
using melonDS::s16;

namespace melonDS::Platform { void DualPaneSetSavePath(const char* path); }

static std::unique_ptr<melonDS::NDS> gNds;
static std::string gSaveDir;
static std::string gLastError;
static u32 gFrame = 0;
// 【0.1.151】ARM9 PC 轨迹统计（每帧对比，用来区分「真卡死」和「JIT 下 PC 读数不刷新」）
static std::atomic<u32> gPc9Changes{0};
static std::atomic<u32> gPc9Min{0xFFFFFFFFu};
static std::atomic<u32> gPc9Max{0};
// 【0.1.154】ARM9 PC 环形缓冲：黑屏现场 PC 永远停在同一个值，单看当前值分不出
// 「在几个地址之间打转」还是「一步都没动」，最近 8 帧的取值最能说明问题。
static u32 gPc9Ring[8] {};
static u32 gPc9RingAt = 0;

// 【0.1.188】NDS 帧级卡死看门狗。
// 病根：以前所有探针都写在「执行出口」（一次 RunFrame 返回后才落盘），
// 一旦某次 RunFrame 自己卡进去（FF3 片头 CG、塞尔达放船动画这类），出口永远到不了，
// 日志里就什么都捞不到。这里改成由另一条独立线程盯着「帧有没有推进」，
// 卡住期间照样每 2 秒吐一行现场，PC / SPI / 帧号都能看到。
static std::atomic<uint64_t> gDogProgMs{0};     // 最近一次出帧的墙钟（毫秒）
static std::atomic<uint64_t> gDogProgFrame{0};  // 最近一次出帧的帧号
static std::atomic<bool> gDogStarted{false};
// gNds 被销毁时先关这个闸，避免看门狗线程踩到已释放的 NDS 对象（那条线程读 ARM9/SPI 寄存器）
static std::atomic<bool> gDogActive{false};

// 【0.1.190】看门狗扩到「整次跑帧」。
// FF3 的现场（crash_11）给了一个反例：stage=emu-slow、单次 stepFrame 12667ms、fps 还有 60、
// 内核 3.7ms —— 说明内核帧一直在推进，卡的是 RunFrame 之外的那一段（回拷 / 回传 / 收尾），
// 而 0.1.188 的看门狗只盯「RunFrame 有没有返回」，所以一行现场都没吐出来。
// 这里改记「nativeRunFrame 入口墙钟 + 当前阶段」，并给整帧分段计时。
//   阶段：0 入口 / 1 内核循环(RunFrame) / 2 回拷(readPixels) / 3 回传(SetIntArrayRegion) / 4 收尾
static std::atomic<uint64_t> gDogStepMs{0};   // 本次 nativeRunFrame 入口墙钟（0 = 不在帧内）
static std::atomic<int> gDogPhase{0};
static const char* const kDogPhaseName[5] = {"入口", "内核循环", "回拷", "回传", "收尾"};

static const char* dogPhaseName(int p)
{
    return (p >= 0 && p < 5) ? kDogPhaseName[p] : "未知";
}

static uint64_t dogNowMs()
{
    return static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::milliseconds>(
                                     std::chrono::steady_clock::now().time_since_epoch())
                                     .count());
}

extern "C" void dp_stage_line(const char* line);

static void dogTick()
{
    if (!gNds || !gDogActive.load(std::memory_order_acquire)) return;
    const uint64_t now = dogNowMs();
    const uint64_t lastMs = gDogProgMs.load(std::memory_order_relaxed);
    const uint64_t stepMs = gDogStepMs.load(std::memory_order_relaxed);
    // 【0.1.190】两个口径取大者：
    //   gap     = RunFrame 多久没返回过（抓「内核跑帧里面卡住」）
    //   inFrame = 本次 nativeRunFrame 已经卡了多久（抓「跑帧之外卡住」，FF3 那种）
    const uint64_t gap = (lastMs == 0) ? 0 : now - lastMs;
    const uint64_t inFrame = (stepMs == 0) ? 0 : now - stepMs;
    const uint64_t worst = gap > inFrame ? gap : inFrame;
    if (lastMs == 0 && stepMs == 0) return;   // 还没跑过帧，不算卡
    if (worst < 3000) return;
    static uint64_t lastDump = 0;
    if (lastDump != 0 && now - lastDump < 2000) return;   // 卡死期间每 2 秒一行
    lastDump = now;

    char ring[48] = {};
    int o = 0;
    for (int i = 0; i < 4 && o < 44; i++) {
        const u32 v = gPc9Ring[(gPc9RingAt + 7 - i) & 7];
        o += std::snprintf(ring + o, sizeof(ring) - o, "%08X%s", v, i < 3 ? ">" : "");
    }
    char b[360];
    std::snprintf(b, sizeof(b),
                  "NDS 卡死现场：帧=%llu 整帧已卡=%llums 阶段=%s RunFrame无进展=%llums "
                  "PC=%08X PC变化=%u SPI=%04X 环=%s",
                  static_cast<unsigned long long>(gDogProgFrame.load(std::memory_order_relaxed)),
                  static_cast<unsigned long long>(inFrame), dogPhaseName(gDogPhase.load(std::memory_order_relaxed)),
                  static_cast<unsigned long long>(gap),
                  static_cast<unsigned>((u32)gNds->ARM9.R[15]),
                  static_cast<unsigned>(gPc9Changes.load(std::memory_order_relaxed)),
                  static_cast<unsigned>(gNds->SPI.ReadCnt()), ring);
    dp_stage_line(b);
}

static void dogEnsureStarted()
{
    if (gDogStarted.exchange(true)) return;
    std::thread([]() {
        while (true) {
            std::this_thread::sleep_for(std::chrono::milliseconds(500));
            try {
                dogTick();
            } catch (...) {
            }
        }
    }).detach();
}

/// 【0.1.188】统一销毁入口：先关看门狗闸门，再释放内核对象。
static void ndsDrop()
{
    gDogActive.store(false, std::memory_order_release);
    gDogProgMs.store(0);
    gDogStepMs.store(0);
    gNds.reset();
}

// 【0.1.190】看门狗扩到「整次跑帧」的现场口径，相关状态见文件前面的 gDogStepMs 一节。

/// 进/出整帧的 RAII 标记：任何一条 return（含出错提前返回）都会把「在帧内」清掉，
/// 否则看门狗会把「正常空闲」误判成卡死。
struct DogStepScope {
    DogStepScope() { gDogStepMs.store(dogNowMs(), std::memory_order_relaxed); }
    ~DogStepScope() {
        gDogStepMs.store(0, std::memory_order_relaxed);
        gDogPhase.store(0, std::memory_order_relaxed);
    }
};

/// 整帧分段计时：只在慢帧（≥100ms）落一行，正常 60fps 一行都不产生。
/// 时间戳由调用方在阶段切换处打（t1 = 内核循环结束，t2 = 回拷结束）。
struct FrameSegReporter {
    uint64_t t0 = dogNowMs();
    uint64_t t1 = 0;
    uint64_t t2 = 0;
    uint32_t frame = 0;
    ~FrameSegReporter() {
        const uint64_t t3 = dogNowMs();
        const uint64_t total = t3 - t0;
        if (total < 100) return;
        static thread_local uint64_t lastLog = 0;
        if (lastLog != 0 && t3 - lastLog < 500) return;
        lastLog = t3;
        const uint64_t kernelMs = t1 ? t1 - t0 : 0;
        const uint64_t readMs = (t1 && t2) ? t2 - t1 : 0;
        const uint64_t restMs = t3 - (t2 ? t2 : (t1 ? t1 : t0));
        char b[256];
        std::snprintf(b, sizeof(b),
                      "NDS 帧分段：总=%llums 内核=%llu 回拷=%llu 其余=%llu 内核帧=%u",
                      static_cast<unsigned long long>(total),
                      static_cast<unsigned long long>(kernelMs),
                      static_cast<unsigned long long>(readMs),
                      static_cast<unsigned long long>(restMs), static_cast<unsigned>(frame));
        dp_stage_line(b);
    }
};

/** 给别的编译单元（platform_android.cpp 的 SignalStop）落一行阶段日志用。 */
extern "C" void dp_stage_line(const char* line);

namespace {
/// 冻结值回写（0.1.115）：定义在文件后部的内存扫描器小节里，这里先声明。
void ApplyFrozen();
} // namespace

// 【0.1.154】NDS 兼容模式：关掉 JIT 走解释器。必须在 nativeInit 之前调（bootFromData 里生效）。
static bool gWantJit = true;   // 【0.1.223-dev】运行时改由 /sdcard/DualPane/dpjit.txt 选变体

// ---- 渲染器选择 -----------------------------------------------------------
// GL 渲染器是 NDS 侧唯一能吃 RendererSettings（ScaleFactor/HiresCoordinates/
// BetterPolygons）的路径；软渲染器输出恒为 256×192。
// EGL 起不来、或 GL 渲染器 Init 失败，GPU::SetRenderer 自己会退回软渲染，
// 这里再用 dynamic_cast 复核一次，保证 gGl 与实际渲染器一致。
static bool gGl = false;
static int gQuality = 2;     // 内部倍率 1~4，载入前设置
// 【0.1.175】3D 兼容渲染：关掉 GL 渲染器的 HiresCoordinates / BetterPolygons。
// 这两个是 melonDS 的「优化」，部分游戏（如塞尔达 PH 的上屏）在这两项打开时会出几何破碎。
static bool g3DCompat = false;
// 【0.1.274-E】诊断：3D 走 melonDS 的 compute(逐扫描线) 光栅，A/B 用
// （GL 的三角形光栅会把「大面片 + 屏幕线性 UV」放大成扇形拉丝，compute 与软渲染同口径）
static bool gNdsCompute = false;
    // 【0.1.274-F】诊断：关掉 BetterPolygons（quad 加中心顶点扇形拆分），看拉丝是否随之变形
    static bool gFlatPoly = false;
// 【F3】BetterPolygons 默认关闭。melonDS 这个「quad/pentagon 加中心顶点再扇形拆分」的优化
// 在 2x 放大下会拆坏中等尺寸面片的 UV：宝可梦的树冠/屋顶出现斜向拉丝、屋内墙面出现黑色缺块。
// 真机对照（宝可梦白2 同一场景）：开着时左下树簇是一团斜条纹、右上树丛是色块堆；
// 关掉后树冠圆润、边缘干净，内核耗时 10.0→10.6ms、帧率仍 60，没有性能代价。
// 需要对比或追求三角形边缘锐利时，可用 debug.dualpane.ndspoly=1 开回。
static bool gBetterPoly = false;
// 【0.1.180】验证用：按 ROM 强制走 melonDS 官方 CPU 软渲染（输出恒 256×192）。
// 目的不是日常玩，是给「上屏色块/贴图错」这类画面错误做 A/B：软渲染绕开我们这套
// GL 路径，画面干净就说明错在 GL 侧（alpha test / 深度 / 纹理），
// 依旧花就说明错在 3D 核心或 GPU 状态解释层。
static bool gNdsSoft = false;
static u32 gReadFbo = 0;     // GL 读回用的 FBO（懒创建）

// 加速倍率（1=原速，2/3=一次 tick 跑多帧）。
// 实现要点：中间帧照样 RunFrame（游戏逻辑必须逐帧推进，跳帧会跑坏时序），
// 但只有最后一帧做 GL 回读 —— 回读是这条路径上最贵的一步，省掉 N-1 次就是加速的主要收益。
// 音频在 turbo 期间排空并静音：不排空会在缓冲区里越积越多，退出加速时一次放出变成爆炸音。
static std::atomic<int> gTurbo{1};

// 内核对象被两个线程同时碰：主线程载入/释放，编码线程逐帧取画面。
// 不加锁的话，释放时正有一帧在 RunFrame 里跑 → use-after-free，
// 堆被写坏后进程 abort（用户机上第三次重载就是这么崩的）。
static std::mutex gNdsLock;

// 【0.1.156】跑帧线程可能永远留在 RunFrame() 里（游戏里自旋等硬件标志，halt 不掉），
// 这时它一直占着 gNdsLock，Java 侧的「存档 / 释放 / 换 ROM」就会无限阻塞在 lock_guard 上，
// 表现就是：✕ 按了没反应、画面停在最后一帧、音频线程继续嗡嗡响。
// gNdsDead 记住「有一个内核线程已经放弃回收」，此后拒绝再建新内核（只能重启应用），
// 否则新内核会和那个卡死线程抢同一个全局指针 gNds。
static std::atomic<bool> gNdsDead{false};
static std::atomic<bool> gNdsReleaseTimedOut{false};

// 【0.1.250-e2】退出前急停：Java 侧点 ✕ 会先置这个标志，
// nativeRunFrame 直接返回 0（不推进帧、也不抢锁），于是紧接着的存档能立刻拿到锁，
// 不会再出现「存档把整帧冻住 800ms」以及「人已回到主页、游戏还在后台跑」。
static std::atomic<bool> gNdsHoldFrames{false};

// 带超时的抢锁：等不到就返回 false，绝不无限等。
// std::mutex 没有 try_lock_for，这里用 try_lock + 短睡眠轮询实现。
static bool lockNdsTimed(std::unique_lock<std::mutex>& lk, int ms)
{
    lk = std::unique_lock<std::mutex>(gNdsLock, std::defer_lock);
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(ms);
    while (std::chrono::steady_clock::now() < deadline)
    {
        if (lk.try_lock()) return true;
        std::this_thread::sleep_for(std::chrono::milliseconds(4));
    }
    return lk.try_lock();
}

// ---- 诊断：阶段日志 + 原生崩溃快照 --------------------------------------
// 内核是原生代码，段错误直接杀进程，Java 侧连栈都拿不到。这里做两件事：
// 1) 每个关键步骤往 native-stage.txt 追加一行（open/write/close，立刻落盘）
// 2) 装 SIGSEGV/SIGBUS/SIGABRT 处理器，把信号、地址、回溯 PC 写进 native-crash.txt
// 两个文件都放在 <外部私有目录>/ 下（gSaveDir 的上一级），Java 的导出按钮会一起打包。

static std::string diagPath(const char* name)
{
    if (gSaveDir.empty()) return std::string(name);
    std::string p = gSaveDir;
    const std::string suffix = "/saves";
    if (p.size() >= suffix.size() && p.compare(p.size() - suffix.size(), suffix.size(), suffix) == 0)
        p = p.substr(0, p.size() - suffix.size());
    return p + "/" + name;
}

static void nstage(const char* msg)
{
    int fd = ::open(diagPath("native-stage.txt").c_str(), O_CREAT | O_WRONLY | O_APPEND, 0644);
    if (fd < 0) return;
    char line[512];
    int n = snprintf(line, sizeof(line), "%s\n", msg);
    // 【0.1.152 真机 SIGABRT 根因】以前这里直接 ::write(fd, line, n)。
    // snprintf 的返回值是「本该写入的长度」，行被截断时 n > sizeof(line)；
    // bionic 把 write 换成了 __write_chk(fd, buf, n, bos)，count > bos 直接 abort。
    // 0.1.151 我把 rom-info 加了四个字段，行一下超过 256 字节 → 每次载入 NDS 都在这里
    // abort，表现就是「NDS 全部闪退、连 rom-info 都打不出来」。必须按实际长度截断。
    if (n > 0) {
        size_t len = static_cast<size_t>(n);
        if (len > sizeof(line) - 1) len = sizeof(line) - 1;
        ssize_t w = ::write(fd, line, len);
        (void)w;
    }
    ::fsync(fd);
    ::close(fd);
    __android_log_print(ANDROID_LOG_INFO, DP_TAG, "%s", msg);
}

static std::string gError;

extern "C" void dp_stage_line(const char* line)
{
    if (line) nstage(line);
}

/** 【0.1.187】给 Java 侧留一条写阶段日志的路（布局自检用）。
 *  以前 Java 想记现场只能 CrashLog.note，那会每写一次就落一份完整崩溃包，太重。 */
extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeStageNote(JNIEnv* env, jclass, jstring jmsg)
{
    if (!jmsg) return;
    const char* s = env->GetStringUTFChars(jmsg, nullptr);
    if (s) {
        nstage(s);
        env->ReleaseStringUTFChars(jmsg, s);
    }
}

static void setError(const char* msg)
{
    gError = msg ? msg : "";
    __android_log_print(ANDROID_LOG_ERROR, DP_TAG, "%s", gError.c_str());
}

// dladdr 在信号处理里不严格异步安全，但实测可用；拿不到模块名就只记裸地址。
static int collectFrames(void** frames, int max)
{
    struct Ctx { void** out; int max; int n; } ctx{frames, max, 0};
    _Unwind_Backtrace([](struct _Unwind_Context* c, void* arg) -> _Unwind_Reason_Code {
        auto* ctx = (Ctx*)arg;
        void* ip = (void*)_Unwind_GetIP(c);
        if (ip && ctx->n < ctx->max) ctx->out[ctx->n++] = ip;
        return ctx->n >= ctx->max ? _URC_END_OF_STACK : _URC_NO_REASON;
    }, &ctx);
    return ctx.n;
}

static void nativeCrashHandler(int sig, siginfo_t* info, void* ucv)
{
    int fd = ::open(diagPath("native-crash.txt").c_str(), O_CREAT | O_WRONLY | O_APPEND, 0644);
    if (fd >= 0)
    {
        char line[256];
        // 真正的故障现场在 ucontext 里。信号处理器跑在独立栈上，
        // _Unwind_Backtrace 只能从上到下卷出处理器的栈，拿不到挨着故障的那一帧。
        ucontext_t* uc = (ucontext_t*)ucv;
        uintptr_t pc = uc ? (uintptr_t)uc->uc_mcontext.pc : 0;
        uintptr_t lr = uc ? (uintptr_t)uc->uc_mcontext.regs[30] : 0;
        uintptr_t fp = uc ? (uintptr_t)uc->uc_mcontext.regs[29] : 0;

        int n = snprintf(line, sizeof(line), "signal=%d addr=%p tid=%d pc=%p lr=%p\n",
                        sig, info ? info->si_addr : nullptr, (int)gettid(),
                        (void*)pc, (void*)lr);
        if (n > 0) ::write(fd, line, (size_t)n);

        // 沿帧指针往上走（AArch64 的标准帧链：*(fp)=上一帧 fp，*(fp+8)=返回地址）
        int idx = 0;
        for (uintptr_t f = fp; f && idx < 24; idx++)
        {
            uintptr_t next = 0, ret = 0;
            // 简单范围校验，避免读到不可访问内存把处理器再搞崩
            if (f < 0x1000 || f > 0x0000FFFFFFFFFFFFULL) break;
            next = *(uintptr_t*)f;
            ret = *(uintptr_t*)(f + 8);
            Dl_info dli{};
            if (dladdr((void*)ret, &dli) && dli.dli_fname)
            {
                n = snprintf(line, sizeof(line), "  #%02d %p %s+0x%tx\n", idx, (void*)ret,
                             dli.dli_fname, (ptrdiff_t)((char*)ret - (char*)dli.dli_fbase));
            }
            else
            {
                n = snprintf(line, sizeof(line), "  #%02d %p\n", idx, (void*)ret);
            }
            if (n > 0) ::write(fd, line, (size_t)n);
            if (next <= f) break;
            f = next;
        }
        ::fsync(fd);
        ::close(fd);
    }
    signal(sig, SIG_DFL);
    raise(sig);
}

static void installCrashHandler()
{
    static bool done = false;
    if (done) return;
    done = true;
    struct sigaction sa{};
    sa.sa_sigaction = nativeCrashHandler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&sa.sa_mask);
    for (int s : {SIGSEGV, SIGBUS, SIGABRT, SIGILL, SIGFPE}) sigaction(s, &sa, nullptr);
}

/** 【0.1.143】melonDS 的 PadToPowerOf2 对非 2 的幂会再分配一块并整份 memcpy。
 *  ROM 动辄 128~512MB，那样峰值等于 2 份。这里先把目标长度算好、直接读进补齐后的
 *  缓冲区，ParseROM 拿到的就是 2 的幂 → 零拷贝。（补齐区保持 0，和上游行为一致） */
static uint32_t padLen(uint64_t size)
{
    u32 n = 1;
    while ((uint64_t)n < size && n < (1u << 30)) n <<= 1;
    return n;
}

/** 读文件并补齐到 2 的幂；*outLen 回真实长度，*outPad 回补齐后长度。 */
static uint8_t* readAllPadded(const std::string& path, uint32_t* outLen, uint32_t* outPad)
{
    std::ifstream in(path, std::ios::binary);
    if (!in) return nullptr;
    in.seekg(0, std::ios::end);
    std::streamoff size = in.tellg();
    if (size <= 0 || size > (1024LL << 20)) return nullptr;
    in.seekg(0, std::ios::beg);
    const u32 pad = padLen((uint64_t)size);
    u8* data = new (std::nothrow) u8[(size_t)pad];
    if (!data) return nullptr;
    memset(data, 0, pad);
    if (!in.read((char*)data, size)) { delete[] data; return nullptr; }
    *outLen = (u32)size;
    *outPad = pad;
    return data;
}

/** 【0.1.143】ROM 头逐项体检：返回空串=通过，否则是中文原因。
 *  与 melonDS::NDSCart::ValidateROM 同规则，但带上具体数值，方便用户/日志定位。 */
static std::string headerProblem(const uint8_t* data, uint32_t realLen)
{
    if (data == nullptr) return "数据为空";
    if (realLen < 0x170) return "文件小于 0x170 字节，连 NDS 头都不完整";
    melonDS::NDSHeader h{};
    memcpy(&h, data, sizeof(h));
    char buf[256];
    if (h.ARM9ROMOffset < 0x200)
    {
        snprintf(buf, sizeof(buf), "ARM9 偏移异常（0x%X < 0x200）", h.ARM9ROMOffset);
        return buf;
    }
    if ((uint64_t)h.ARM9ROMOffset + h.ARM9Size > realLen)
    {
        snprintf(buf, sizeof(buf), "ARM9 段越界（0x%X + 0x%X > 文件 0x%X）",
                 h.ARM9ROMOffset, h.ARM9Size, realLen);
        return buf;
    }
    if (h.ARM7ROMOffset < 0x200)
    {
        snprintf(buf, sizeof(buf), "ARM7 偏移异常（0x%X < 0x200）", h.ARM7ROMOffset);
        return buf;
    }
    if ((uint64_t)h.ARM7ROMOffset + h.ARM7Size > realLen)
    {
        snprintf(buf, sizeof(buf), "ARM7 段越界（0x%X + 0x%X > 文件 0x%X）",
                 h.ARM7ROMOffset, h.ARM7Size, realLen);
        return buf;
    }
    return "";
}

/** 存档路径：<存档目录>/<ROM 名>.sav，存在就先灌进卡带再 Reset。 */static void applySave(const std::string& name)
{
    if (gSaveDir.empty()) { melonDS::Platform::DualPaneSetSavePath(nullptr); return; }

    std::string path = gSaveDir + "/" + name + ".sav";
    melonDS::Platform::DualPaneSetSavePath(path.c_str());

    u32 savelen = gNds->GetNDSSaveLength();
    if (savelen == 0) return;

    std::ifstream in(path, std::ios::binary);
    if (!in) return;

    // 【0.1.161】擦除态必须是 0xFF，不是 0x00。
    // 以前这里用 0 填充：只要 .sav 比卡带短一截（上次落盘被中断、或早期把 64KB 存档写进了
    // 512KB 的卡带），后半段就是一片 0x00。NDS 的 FLASH 擦除态是 0xFF，游戏读到 0x00
    // 会判定「存档芯片异常 / 备份功能故障」，宝可梦白2 正好就停在那个弹窗上。
    std::vector<u8> savedata(savelen, 0xFF);
    in.seekg(0, std::ios::end);
    const long long fileLen = (long long)in.tellg();
    in.seekg(0, std::ios::beg);
    in.read((char*)savedata.data(), (std::streamsize)savelen);
    const std::streamsize got = in.gcount();
    {
        char b[220];
        std::snprintf(b, sizeof(b), "存档注入 文件=%lldB 卡带=%uB 实读=%lldB%s",
                      fileLen, (unsigned)savelen, (long long)got,
                      (fileLen != (long long)savelen) ? "（长度不符，尾部按 0xFF 擦除态补齐）" : "");
        nstage(b);
    }
    if (got > 0) gNds->SetNDSSave(savedata.data(), savelen);
}

// ---- GL 路径：把 FPOutputTex 的某一层读回成 Java 的 int 像素 --------------
// melonDS 的 GL 渲染器把两屏画进同一张 TEXTURE_2D_ARRAY 的 layer 0/1，
// GetFramebuffers() 返回的就是这个纹理句柄。要拿像素只能自己挂 FBO + glReadPixels。
// glReadPixels 行序自下而上，写 int 数组时顺手翻转；字节是 RGBA，Java 要 0xAARRGGBB。
#if DP_HAS_GL
static bool readGlScreen(GLuint tex, int layer, int w, int h, jint* out, size_t outLen)
{
    if (outLen < static_cast<size_t>(w) * h) return false;

    if (gReadFbo == 0) {
        glGenFramebuffers(1, &gReadFbo);
    }
    glBindFramebuffer(GL_FRAMEBUFFER, gReadFbo);
    glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, tex, 0, layer);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        return false;
    }

    static thread_local std::vector<u8> tmp;
    tmp.resize(static_cast<size_t>(w) * h * 4);
    glPixelStorei(GL_PACK_ALIGNMENT, 1);
    glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, tmp.data());
    glBindFramebuffer(GL_FRAMEBUFFER, 0);

    const u8* src = tmp.data();
    for (int y = 0; y < h; y++) {
        const u8* row = src + static_cast<size_t>(h - 1 - y) * w * 4;
        jint* dst = out + static_cast<size_t>(y) * w;
        for (int x = 0; x < w; x++) {
            dst[x] = (static_cast<jint>(row[x*4+3]) << 24)
                   | (static_cast<jint>(row[x*4+0]) << 16)
                   | (static_cast<jint>(row[x*4+1]) << 8)
                   |  static_cast<jint>(row[x*4+2]);
        }
    }
    return true;
}
#endif

// ---- 【0.1.269】异步回读：PBO 双缓冲 + BGRA 直出 int 像素 -------------------
// 0.1.268 每帧两次 glReadPixels 直写 CPU 缓冲：驱动必须等这条管线跑完才返回，
// 3x 实测内核 23~27ms 里绝大部分是这一下同步（GPU 本身填 768×576×2 只要几毫秒）。
// 改成：本帧读进 PBO（GL_PIXEL_PACK_BUFFER，不阻塞）→ 下一帧 map 出来，此时
// 传输早已完成，只剩按行 memcpy。代价是画面延后一帧（16.7ms），换掉的是「渲染 +
// 回读」串行等待。
// 另外格式直接要 GL_BGRA：字节序正好等于 Java 的 0xAARRGGBB，原来逐像素拆包
// 的循环整个删掉，只剩按行 memcpy（顺手把 GL 自下而上的行序翻回来）。
#if DP_HAS_GL
namespace {

constexpr int kPboLayers = 2;   // 上屏 / 下屏
constexpr int kPboBufs   = 2;   // 双缓冲

// GLES3 头里没有 GL_BGRA（那是桌面 GL / EXT_texture_format_BGRA8888 的名字），
// 但 Android 驱动普遍支持按 BGRA 回读；不支持时 glGetError 会报错，下面会自动
// 退回 RGBA + 逐点换序（只慢这一条路径，功能不受影响）。
#ifndef DP_GL_BGRA
#define DP_GL_BGRA 0x80E1
#endif

struct AsyncReadState {
    GLuint pbo[kPboLayers][kPboBufs] = {{0, 0}, {0, 0}};
    size_t bytes = 0;
    int w = 0, h = 0;
    int writeIdx = 0;
    int readyIdx = -1;    // 已读进 PBO、可 map 的缓冲下标（-1 = 无）
    bool bgra = false;    // 首次读成功才置 true；失败走 RGBA + 换序
    bool fmtDecided = false;
};

AsyncReadState gAsync;

void asyncDrop()
{
    for (int s = 0; s < kPboLayers; s++)
        for (int b = 0; b < kPboBufs; b++) {
            if (gAsync.pbo[s][b]) glDeleteBuffers(1, &gAsync.pbo[s][b]);
        }
    gAsync = AsyncReadState{};
}

bool asyncEnsure(int w, int h)
{
    if (gAsync.pbo[0][0] && gAsync.w == w && gAsync.h == h) return true;
    const bool keepBgra = gAsync.bgra;
    const bool keepDecided = gAsync.fmtDecided;
    asyncDrop();
    gAsync.bgra = keepBgra;
    gAsync.fmtDecided = keepDecided;
    gAsync.w = w;
    gAsync.h = h;
    gAsync.bytes = static_cast<size_t>(w) * h * 4;
    for (int s = 0; s < kPboLayers; s++)
        for (int b = 0; b < kPboBufs; b++) {
            glGenBuffers(1, &gAsync.pbo[s][b]);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, gAsync.pbo[s][b]);
            glBufferData(GL_PIXEL_PACK_BUFFER, static_cast<GLsizeiptr>(gAsync.bytes), nullptr,
                         GL_STREAM_READ);
        }
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    return gAsync.pbo[0][0] && gAsync.pbo[1][0];
}

/// 取上一帧已读进 PBO 的像素；没有可取的（首帧 / 尺寸刚变）返回 false。
bool asyncConsume(jint* top, jint* bottom)
{
    if (gAsync.readyIdx < 0) return false;
    const int idx = gAsync.readyIdx;
    gAsync.readyIdx = -1;
    const size_t rb = static_cast<size_t>(gAsync.w) * 4;
    bool ok = true;
    for (int s = 0; s < kPboLayers && ok; s++) {
        glBindBuffer(GL_PIXEL_PACK_BUFFER, gAsync.pbo[s][idx]);
        const void* p = glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0,
                                         static_cast<GLsizeiptr>(gAsync.bytes), GL_MAP_READ_BIT);
        if (!p) { ok = false; break; }
        const u8* src = static_cast<const u8*>(p);
        jint* dst = (s == 0) ? top : bottom;
        if (gAsync.bgra) {
            // BGRA 的字节序（小端）就是 0xAARRGGBB，整行搬，只翻行序
            for (int y = 0; y < gAsync.h; y++) {
                std::memcpy(dst + static_cast<size_t>(y) * gAsync.w,
                            src + rb * static_cast<size_t>(gAsync.h - 1 - y), rb);
            }
        } else {
            // 驱动不吃 BGRA：RGBA 读回来逐点换序（和 readGlScreen 同一套）
            for (int y = 0; y < gAsync.h; y++) {
                const u8* row = src + rb * static_cast<size_t>(gAsync.h - 1 - y);
                jint* d = dst + static_cast<size_t>(y) * gAsync.w;
                for (int x = 0; x < gAsync.w; x++) {
                    d[x] = (static_cast<jint>(row[x * 4 + 3]) << 24)
                         | (static_cast<jint>(row[x * 4 + 0]) << 16)
                         | (static_cast<jint>(row[x * 4 + 1]) << 8)
                         |  static_cast<jint>(row[x * 4 + 2]);
                }
            }
        }
        glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
    }
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    return ok;
}

/// 用一个格式把两屏读进 PBO[idx]；false = FBO 建不起来（格式是否被驱动接受另判）。
bool asyncIssuePair(GLuint tex, int w, int h, int idx, GLenum fmt)
{
    if (gReadFbo == 0) glGenFramebuffers(1, &gReadFbo);
    glBindFramebuffer(GL_FRAMEBUFFER, gReadFbo);
    glPixelStorei(GL_PACK_ALIGNMENT, 1);
    bool ok = true;
    for (int s = 0; s < kPboLayers; s++) {
        glFramebufferTextureLayer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, tex, 0, s);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) { ok = false; break; }
        glBindBuffer(GL_PIXEL_PACK_BUFFER, gAsync.pbo[s][idx]);
        glReadPixels(0, 0, w, h, fmt, GL_UNSIGNED_BYTE, nullptr);
    }
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    return ok;
}

/// 发起本帧回读（异步）：两屏各读进当前写缓冲，下一帧 consume。
void asyncIssue(GLuint tex, int w, int h)
{
    if (!asyncEnsure(w, h)) return;
    const int idx = gAsync.writeIdx;
    if (gAsync.readyIdx == idx) gAsync.readyIdx = -1;   // 上一帧的还没取走，直接作废

    if (!gAsync.fmtDecided) {
        // 首帧试 BGRA：字节序就是 Java 的 0xAARRGGBB，整行 memcpy 即可。
        glGetError();
        const bool okBgra = asyncIssuePair(tex, w, h, idx, DP_GL_BGRA) && glGetError() == GL_NO_ERROR;
        gAsync.fmtDecided = true;
        gAsync.bgra = okBgra;
        if (!okBgra) {
            glGetError();
            nstage("NDS 回读：驱动不支持 BGRA，改走 RGBA 换序（略慢）");
            asyncIssuePair(tex, w, h, idx, GL_RGBA);
        }
    } else {
        asyncIssuePair(tex, w, h, idx, gAsync.bgra ? DP_GL_BGRA : GL_RGBA);
    }
    gAsync.readyIdx = idx;
    gAsync.writeIdx = idx ^ 1;
    glFlush();   // 让驱动尽快把 PBO 填完，下一帧 map 才不会白等
}

} // namespace
#endif

/// GL 渲染器的两屏尺寸（内部倍率 × 原生）
static int glScreenW() { return 256 * gQuality; }
static int glScreenH() { return 192 * gQuality; }

// ---- 【0.1.149】真 BIOS / 固件（可选） ---------------------------------
// FreeBIOS 覆盖了绝大多数 ROM，但个别中文版（最终幻想3、牧场物语 双子村）会卡在启动握手：
// 帧率 60、画面全黑、两个核都在入口附近打转。这种 ROM 通常要真 BIOS 提供 SWI 实现。
// 约定：把 bios9.bin(4KB) / bios7.bin(16KB) / firmware.bin(128KB 或 256KB) 放进
//   外部私有目录的 bios/ 子目录（即 Android/data/io.dualpane.app/files/bios/）
// 注意：不是 /storage/emulated/0/DualPane/bios/ —— 那两个目录容易搞混，2026-12-11 踩过。
// 有就整组换掉 FreeBIOS，没有就保持现状（不是必需项，不影响其它 ROM）。
static bool readExactFile(const std::string& path, u8* dst, size_t want)
{
    int fd = ::open(path.c_str(), O_RDONLY);
    if (fd < 0) return false;
    size_t got = 0;
    while (got < want)
    {
        ssize_t n = ::read(fd, dst + got, want - got);
        if (n <= 0) break;
        got += (size_t)n;
    }
    ::close(fd);
    return got == want;
}

static std::string biosDir()
{
    // diagPath 给的是 <外部私有目录>/xxx，BIOS 放在它旁边的 bios/
    std::string p = diagPath("bios");
    return p;
}

static void tryLoadRealBIOS(melonDS::NDS& nds)
{
    const std::string dir = biosDir();
    std::string b9 = dir + "/bios9.bin";
    std::string b7 = dir + "/bios7.bin";
    std::string fw = dir + "/firmware.bin";
    if (::access(b9.c_str(), R_OK) != 0 || ::access(b7.c_str(), R_OK) != 0)
    {
        nstage("BIOS：FreeBIOS（未找到 files/bios/bios9.bin+bios7.bin）");
        return;
    }
    std::array<u8, melonDS::ARM9BIOSSize> ab9{};
    std::array<u8, melonDS::ARM7BIOSSize> ab7{};
    if (!readExactFile(b9, ab9.data(), ab9.size()) || !readExactFile(b7, ab7.data(), ab7.size()))
    {
        nstage("BIOS：文件大小不对（bios9 要 4096B，bios7 要 16384B），仍用 FreeBIOS");
        return;
    }
    nds.SetARM9BIOS(ab9);
    nds.SetARM7BIOS(ab7);
    nstage("BIOS：已装真 bios9/bios7");

    if (::access(fw.c_str(), R_OK) == 0)
    {
        // 固件长度 128KB/256KB 都收，读多少算多少
        u8 buf[0x40000];
        int fd = ::open(fw.c_str(), O_RDONLY);
        if (fd >= 0)
        {
            ssize_t n = ::read(fd, buf, sizeof(buf));
            ::close(fd);
            if (n == 0x20000 || n == 0x40000)
            {
                nds.SetFirmware(melonDS::Firmware(buf, (u32)n));
                nstage(n == 0x40000 ? "BIOS：固件 256KB 已装入" : "BIOS：固件 128KB 已装入");
            }
            else
            {
                nstage("BIOS：firmware.bin 大小不是 128K/256K，忽略");
            }
        }
    }
    else
    {
        nstage("BIOS：无 firmware.bin，用内核合成的固件");
    }
}

static bool bootFromData(u8* data, u32 len, const std::string& name, u32 realLen = 0)
{
    if (!data || len == 0) { delete[] data; return false; }
    if (realLen == 0 || realLen > len) realLen = len;
    if (gNdsDead.load())
    {
        // 上一个内核的跑帧线程还没退出 RunFrame()，它随时会读全局 gNds。
        // 这里再建新内核 = 两个线程踩同一个对象，只能让用户重启应用。
        setError("上一个游戏的内核线程已卡死，请结束应用后重新打开");
        nstage("boot: 拒绝新建内核（上一个内核线程卡死，需重启应用）");
        delete[] data;
        return false;
    }
    std::unique_lock<std::mutex> lock;
    if (!lockNdsTimed(lock, 4000))
    {
        gNdsDead.store(true);
        setError("上一个游戏的内核线程已卡死，请结束应用后重新打开");
        nstage("boot: 抢 gNdsLock 超时（跑帧线程卡在 RunFrame），标记需重启");
        delete[] data;
        return false;
    }
    gError.clear();
    // 【0.1.250-e2】新建内核一定解除急停：上一次退出置的 hold 不能带进下一次载入。
    gNdsHoldFrames.store(false, std::memory_order_relaxed);
    // 新内核建之前先把旧的放掉：旧对象里还压着整份 ROM（改动后 128MB 起步），
    // 连续重载几次就会把内存吃干净
    ndsDrop();

    try
    {
        nstage("parse-rom 开始");
        if (realLen < 0x1000)
        {
            setError(("文件太小（" + std::to_string(realLen) + " 字节，NDS ROM 至少 4KB），可能不是 ROM").c_str());
            delete[] data;
            return false;
        }
        if (realLen > 512u * 1024u * 1024u)
        {
            setError(("文件太大（" + std::to_string((long long)realLen >> 20) + "MB，NDS ROM 上限 512MB）").c_str());
            delete[] data;
            return false;
        }

        // 【0.1.143】先按 ValidateROM 的规则逐项查，报具体越界数值；
        // 开了「强制载入」就只记一条 warn，交给 ParseROM 继续。
        {
            std::string hp = headerProblem(data, realLen);
            if (!hp.empty())
            {
                if (!melonDS::NDSCart::gForceLoad)
                {
                    setError(("ROM 头校验不过：" + hp).c_str());
                    nstage(("parse-rom 头部异常 " + hp).c_str());
                    delete[] data;
                    return false;
                }
                nstage(("强制载入：忽略头部异常 " + hp).c_str());
            }
        }

        auto cart = melonDS::NDSCart::ParseROM(std::unique_ptr<u8[]>(data), len);
        if (!cart)
        {
            setError("ROM 解析失败：内核拒绝了这份镜像（头结构不合法或版本不受支持）");
            nstage("parse-rom 失败");
            return false;
        }
        nstage("parse-rom 完成");

        gNds = std::make_unique<melonDS::NDS>();
        // 【0.1.188】内核对象就绪：打开看门狗闸门并起监视线程（只起一次）。
        gDogActive.store(true, std::memory_order_release);
        gDogProgMs.store(0);
        gDogProgFrame.store(0);
        dogEnsureStarted();
        nstage("NDS 对象创建完成");
        // 【0.1.154】兼容模式：关掉 JIT。放到 Reset 之前，后面所有执行都走解释器。
        if (!gWantJit) {
            gNds->SetJITArgs(std::nullopt);
            nstage(gNds->IsJITEnabled() ? "兼容模式：关 JIT 失败（仍开着）" : "兼容模式：JIT 已关闭，走解释器");
        } else {
            // 【0.1.223】NDS 的 JIT 块上限固定为 8（不再用 melonDS 默认的 32）。
            // 依据（真机实测，FF3 片头 CG，同一 ROM 同一套点按）：
            //   块上限 32 / 16 / 12 / 10 → 必卡死在 0206E5EC 那个「等空位」自旋（c4 冻在 0x32C）
            //   块上限 9 / 8            → 片头全程走完、进标题，50~60fps
            // 卡死机制：ARM9 侧解码把音频环填到「恰好满」（已填 = 容量 210），游戏进等待分支后
            // 只在寄存器里比大小、不重读内存，于是永不出来（r1=r2=0，而内存余量已 1.2 万块）。
            // 块粒度放粗会让 ARM9 在同样的模拟时间里跑更多解码、余量从 ~23 块被压到 0；
            // 块上限收紧到 8 后余量稳定在 20 块以上，不再撞满。
            // 试验台：读 /storage/emulated/0/DualPane/dpjit.txt 首行，可覆盖成别的变体
            //   off→解释器 boff→关分支优化 lit→关字面量优化 fmem→关快速内存 maxN→块上限 N
            melonDS::JITArgs args;
            args.MaxBlockSize = 8;
            std::string var = "max8";
            if (FILE* f = fopen("/storage/emulated/0/DualPane/dpjit.txt", "rb"))
            {
                char buf[32] = {0};
                if (fread(buf, 1, 31, f) > 0) { std::string s(buf); size_t p = s.find_first_of("\r\n"); if (p != std::string::npos) s.resize(p); var = s; }
                fclose(f);
            }
            if (var == "off") { gNds->SetJITArgs(std::nullopt); }
            else
            {
                if (var == "boff") args.BranchOptimizations = false;
                else if (var == "lit") args.LiteralOptimizations = false;
                else if (var == "fmem") args.FastMemory = false;
                else if (var == "full" || var == "max32") args.MaxBlockSize = 32;
                else if (var.size() > 3 && var.compare(0, 3, "max") == 0)
                {
                    int n = atoi(var.c_str() + 3);
                    if (n >= 1 && n <= 64) args.MaxBlockSize = (unsigned)n;
                }
                gNds->SetJITArgs(args);
            }
            // 日志里的块上限要打实际值：写死「块上限 8」时，dpjit.txt 填 full 也会显示 8，看日志会误判变体
            unsigned bs = gNds->IsJITEnabled() ? 8 : 0;
            if (var == "full" || var == "max32") bs = 32;
            else if (var.size() > 3 && var.compare(0, 3, "max") == 0) { int n = atoi(var.c_str() + 3); if (n >= 1 && n <= 64) bs = (unsigned)n; }
            nstage((std::string("JIT 变体: ") + var + (gNds->IsJITEnabled() ? "（JIT 开，块上限 " + std::to_string(bs) + "）" : "（JIT 关）")).c_str());
        }
        tryLoadRealBIOS(*gNds);

        gNds->SetRenderer(std::make_unique<melonDS::SoftRenderer>(*gNds));
        nstage("软渲染器就绪");

#if DP_HAS_GL
        // 有 EGL 上下文就换 GL 渲染器：软渲染器的输出尺寸写死 256×192，
        // 只有 GL 渲染器能真正按倍率出画面。
        bool wantGl = false;
        gGl = false;
        {
            // 【0.1.274-E】诊断：debug.dualpane.ndscompute=1 → 3D 走 compute(逐扫描线) 光栅
            char cv[16] = {0};
            __system_property_get("debug.dualpane.ndscompute", cv);
            gNdsCompute = (cv[0] == '1');
            if (gNdsCompute) nstage("3D 光栅：compute（诊断）");
        }
        if (gNdsSoft) {
            // 【0.1.180】A/B 用：不建 GL 渲染器，保留上面的软渲染器。
            nstage("软渲染：按 ROM 强制（1x，仅用于判画面错误归属）");
        } else if (dualpane_nds::InitGL()) {
            gNds->SetRenderer(std::make_unique<melonDS::GLRenderer>(*gNds, gNdsCompute));
            // GPU::SetRenderer 在 Init 失败时会自己退回软渲染，这里复核实际类型
            gGl = dynamic_cast<melonDS::GLRenderer*>(&gNds->GPU.GetRenderer()) != nullptr;
            wantGl = gGl;
            nstage(gGl ? "GL 渲染器就绪" : "GL 渲染器 Init 失败，已退回软渲染");
        } else {
            nstage("EGL 不可用，软渲染");
        }

        if (wantGl) {
            melonDS::RendererSettings rs{};
            rs.ScaleFactor = gQuality;
            rs.Threaded = false;
            rs.HiresCoordinates = !g3DCompat;   // 高分辨率顶点坐标：放大后多边形不抖
            rs.BetterPolygons = false;     // 【F3】默认关，下面读点会覆盖
            // 【F3】诊断读点（都在 loadRom 时读一次）：
            //   debug.dualpane.ndspoly=1     → 开回改进多边形切分（对照用）
            //   debug.dualpane.ndsflatpoly=1 → 强制关，优先级最高
            {
                char pv[16] = {0};
                __system_property_get("debug.dualpane.ndspoly", pv);
                char fv[16] = {0};
                __system_property_get("debug.dualpane.ndsflatpoly", fv);
                gBetterPoly = (pv[0] == '1');
                gFlatPoly = (fv[0] == '1');
                rs.BetterPolygons = !g3DCompat && gBetterPoly && !gFlatPoly;
                if (rs.BetterPolygons) nstage("多边形切分：开（debug.dualpane.ndspoly=1）");
                else nstage("多边形切分：关（默认）");
            }
            gNds->GPU.GetRenderer().SetRenderSettings(rs);
            nstage((std::string("渲染：GL x") + std::to_string(gQuality) +
                    (g3DCompat ? "（3D 兼容：关高分辨率坐标/改进多边形）" : "")).c_str());
        } else {
            nstage("渲染：软 256×192");
        }
#else
        gGl = false;
#endif

        gNds->SetNDSCart(std::move(cart));
        nstage("卡带已挂载");

        gNds->Reset();
        nstage("Reset #1 完成");

        applySave(name);
        nstage("存档注入完成");

        gNds->Reset();
        nstage("Reset #2 完成");

        gNds->SetupDirectBoot(name);
        nstage("DirectBoot 完成");

        // 【0.1.155 根因】必须调 Start()。melonDS 的 NDS::Running 只有 Start() 会置真，
        // 而 RunFrame() 的主循环是 while (Running) —— 少这一步，一帧都不执行，
        // 但 NumFrames 照样自增、PC 停在入口附近、halt=0，看起来就像「黑屏死机」。
        // 之前能跑纯属 Running 这个未初始化 bool 恰好读到非零（UB），
        // 0.1.154 起读到的就是 0，于是三个 NDS ROM 全部黑屏。
        gNds->Start();
        nstage(gNds->IsRunning() ? "内核已启动（Running=1）" : "警告：内核未启动（Running=0）");

        // 【0.1.147】把 ROM 头与存档长度落到阶段日志：黑屏排查第一步就是确认
        // 「内核认的是哪份 ROM、按几 MB 的卡带挂的、存档到底给了多大」。
        // 【0.1.149】再加三项：安全区处理结果（0~4）、入口处的 ROM 原始指令、ARM9 BIOS 来源。
        // 黑屏时这三项能直接分出「安全区被补丁改过」「入口代码是别的架构」「缺真 BIOS」。
        {
            char b[512];
            const auto* cart = gNds->GetNDSCart();
            const auto& hdr = cart->GetHeader();
            const u8* rom = cart->GetROM();
            u32 entryOff = 0;
            if (hdr.ARM9EntryAddress >= hdr.ARM9RAMAddress)
                entryOff = hdr.ARM9ROMOffset + (hdr.ARM9EntryAddress - hdr.ARM9RAMAddress);
            u32 w0 = 0, w1 = 0;
            if (entryOff + 8 <= len) {
                w0 = *(const u32*)&rom[entryOff];
                w1 = *(const u32*)&rom[entryOff + 4];
            }
            u32 w2 = 0, w3 = 0;
            if (entryOff + 16 <= len) {
                w2 = *(const u32*)&rom[entryOff + 8];
                w3 = *(const u32*)&rom[entryOff + 12];
            }
            // 【0.1.151】ARM7 入口处的指令：黑屏时 ARM7 停在入口+4，需要看它第二条是不是 SWI/等待
            u32 a7w0 = 0, a7w1 = 0;
            if (hdr.ARM7ROMOffset + 8 <= len) {
                a7w0 = *(const u32*)&rom[hdr.ARM7ROMOffset];
                a7w1 = *(const u32*)&rom[hdr.ARM7ROMOffset + 4];
            }
            // 【0.1.151】二进制越界判定：改版/汉化工具常把头部尺寸字段改坏，
            // ARM9ROMOffset+ARM9Size 超过文件长度时，拷进 RAM 的后半段是垃圾 → 一执行就飞。
            const bool oob = (unsigned long long)hdr.ARM9ROMOffset + hdr.ARM9Size
                             > (unsigned long long)len;
            std::snprintf(b, sizeof(b),
                          "rom-info GameCode=%08X 头声明=%uMB 实际=%uMB ARM9=0x%08X@0x%08X "
                          "ARM7=0x%08X@0x%08X 存档=%uB 安全区=%d 入口字=%08X,%08X BIOS=%s "
                          "ARM9尺寸=%u ARM7尺寸=%u 越界=%d 入口4字=%08X,%08X ARM7入口=%08X,%08X",
                          (unsigned)cart->ID(), (unsigned)(hdr.ROMSize >> 20),
                          (unsigned)(len >> 20), (unsigned)hdr.ARM9EntryAddress,
                          (unsigned)hdr.ARM9ROMOffset, (unsigned)hdr.ARM7EntryAddress,
                          (unsigned)hdr.ARM7ROMOffset, (unsigned)gNds->GetNDSSaveLength(),
                          melonDS::NDSCart::gSecureAreaState, (unsigned)w0, (unsigned)w1,
                          gNds->IsLoadedARM9BIOSKnownNative() ? "真" : "FreeBIOS",
                          (unsigned)hdr.ARM9Size, (unsigned)hdr.ARM7Size, oob ? 1 : 0,
                          (unsigned)w2, (unsigned)w3, (unsigned)a7w0, (unsigned)a7w1);
            nstage(b);
        }

#if DP_HAS_GL
        // 关键：GL 主上下文是给「抓帧线程」用的，载入线程用完必须解绑。
        // 漏了这一步的后果不是变慢，是**全黑**：抓帧线程每帧 eglMakeCurrent 都会拿到
        // EGL_BAD_ACCESS（上下文已在载入线程 current），nativeRunFrame 返回 -1，
        // Java 侧永远拿不到位图。
        // 以前只有 nativeInitFd（SAF 选文件）解绑，nativeInit（按路径直读）没解绑，
        // 于是「文件路径载入」的 ROM 全部黑屏，而 SAF 载入的同一批 ROM 正常。
        // 放在 bootFromData 里一次覆盖两条入口。
        dualpane_nds::UnbindCurrent();
        nstage("GL 上下文已解绑（交给抓帧线程）");
#endif

        gFrame = 0;
        gPc9Changes.store(0);
        gPc9Min.store(0xFFFFFFFFu);
        gPc9Max.store(0);
        return true;
    }
    catch (const std::bad_alloc&)
    {
        setError("内存不足：ROM 解压/补齐到 2 的幂时分配失败");
        nstage("异常 bad_alloc");
    }
    catch (const std::exception& e)
    {
        setError((std::string("内核初始化抛出异常：") + e.what()).c_str());
        nstage("异常 std::exception");
    }
    catch (...)
    {
        setError("内核初始化抛出未知异常");
        nstage("异常 unknown");
    }
    ndsDrop();
    return false;
}

/** 从文件描述符读整份 ROM：用于 SAF 选中的文件（不需要真实路径）。 */
static bool bootFromFd(int fd, long long size, const std::string& name)
{
    if (fd < 0) return false;
    if (size <= 0 || size > (1024LL << 20)) return false;

    // 整段兜住异常：0.1.17 有一次在真机上停在 bootFromData 的异常清理路径
    // （_Unwind_Resume 前后），说明有异常从读盘/分配这段飞出来没人接。
    // 这里不许异常穿过 JNI 边界——穿过去就是 std::terminate。
    try
    {
        nstage((std::string("读取 ROM 开始 size=") + std::to_string(size)).c_str());
        const u32 pad = padLen((uint64_t)size);
        u8* data = new (std::nothrow) u8[(size_t)pad];
        if (!data)
        {
            setError(("内存不足：给 ROM 分配缓冲区失败（ROM 约 " +
                      std::to_string((long long)size >> 20) + "MB）").c_str());
            nstage("分配 ROM 缓冲失败");
            return false;
        }
        memset(data, 0, pad);
        ssize_t total = 0;
        while (total < (ssize_t)size)
        {
            ssize_t n = ::read(fd, data + total, (size_t)(size - total));
            if (n < 0)
            {
                if (errno == EINTR) continue;
                delete[] data;
                setError((std::string("读 ROM 失败 errno=") + std::to_string(errno)).c_str());
                nstage("读 ROM 失败");
                return false;
            }
            if (n == 0) break;
            total += n;
        }
        if (total <= 0)
        {
            delete[] data;
            setError("读 ROM 得到 0 字节");
            nstage("读 ROM 为空");
            return false;
        }
        nstage((std::string("读取 ROM 完成 实际=") + std::to_string((long long)total)
                + " 补齐后=" + std::to_string((long long)pad)).c_str());
        return bootFromData(data, pad, name, (u32)total);
    }
    catch (const std::bad_alloc&)
    {
        setError("内存不足：读 ROM 或建内核时分配失败");
        nstage("异常 bad_alloc(fd)");
    }
    catch (const std::exception& e)
    {
        setError((std::string("载入抛出异常：") + e.what()).c_str());
        nstage("异常 std::exception(fd)");
    }
    catch (...)
    {
        setError("载入抛出未知异常");
        nstage("异常 unknown(fd)");
    }
    return false;
}

extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetSaveDir(JNIEnv* env, jobject, jstring jDir)
{
    gSaveDir = "";
    if (jDir == nullptr) return;
    const char* p = env->GetStringUTFChars(jDir, nullptr);
    if (p) gSaveDir = p;
    env->ReleaseStringUTFChars(jDir, p);
    installCrashHandler();
    nstage((std::string("存档目录已设置 ") + gSaveDir).c_str());
}

/** 上一轮内核失败的中文原因（没有就是空串）。 */
extern "C" JNIEXPORT jstring JNICALL
Java_io_dualpane_app_EmulatorCore_nativeLastError(JNIEnv* env, jobject)
{
    return env->NewStringUTF(gError.c_str());
}

extern "C" jint JNI_OnLoad(JavaVM*, void*)
{
    installCrashHandler();
    // C++ 异常穿过 JNI 边界、或者 catch 处理里再抛，最终都会走到 terminate。
    // 这一步至少留一行证据，方便下次区分「段错误」和「没人接的异常」。
    std::set_terminate([] {
        int fd = ::open(diagPath("native-crash.txt").c_str(), O_CREAT | O_WRONLY | O_APPEND, 0644);
        if (fd >= 0)
        {
            const char* line = "terminate: 未捕获的 C++ 异常（std::terminate）\n";
            ::write(fd, line, strlen(line));
            ::fsync(fd);
            ::close(fd);
        }
        abort();
    });
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_dualpane_app_EmulatorCore_nativeInitFd(JNIEnv* env, jobject, jint fd, jlong size, jstring jName)
{
    std::string name = "rom.nds";
    if (jName != nullptr)
    {
        const char* p = env->GetStringUTFChars(jName, nullptr);
        if (p) name = p;
        env->ReleaseStringUTFChars(jName, p);
    }
    nstage((std::string("nativeInitFd 进入 name=") + name).c_str());
    bool ok = bootFromFd(fd, (long long)size, name);
#if DP_HAS_GL
    if (ok && gGl) {
        // GLRenderer::Init 在本线程建好纹理/FBO 后主动解绑：
        // 让 emu-clock 线程能绑到同一个主上下文做渲染 + 抓帧，避免跨上下文读回全黑。
        dualpane_nds::UnbindCurrent();
    }
#endif
    nstage(ok ? "nativeInitFd 成功" : "nativeInitFd 失败");
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_dualpane_app_EmulatorCore_nativeInit(JNIEnv* env, jobject, jstring jRomPath)
{
    if (jRomPath == nullptr) return JNI_FALSE;
    // 【0.1.167】每次启动内核前把上一轮的阶段日志挪成 .prev：以前是跨运行无限追加，
    // 崩溃包里混着好几个版本、好几次运行的内容（0.1.165 前就把 0.1.163 的旧环形缓冲
    // 误读成 FF3 的新现场）。导出包只保留本轮，判读不会被历史污染。
    {
        const std::string cur = diagPath("native-stage.txt");
        const std::string prev = diagPath("native-stage.prev.txt");
        ::rename(cur.c_str(), prev.c_str());   // 失败无所谓（第一次就没有文件）
    }
    // 【0.1.250】诊断探针总开关（默认 0）。开启方式：adb shell setprop debug.dualpane.ndsprobe 1
    {
        char pv[16] = {0};
        __system_property_get("debug.dualpane.ndsprobe", pv);
        melonDS::gDualPaneProbe = (pv[0] == '1') ? 1 : 0;
        if (melonDS::gDualPaneProbe) {
            // 【0.1.250-e6】这个属性会一直留到手机重启，App 重启清不掉。以前开完忘了关，
            // 所有 NDS 就莫名其妙掉到十几帧（77ms/帧），排查时容易误判成「又变卡了」。
            nstage("诊断探针：已开启（每帧 glReadPixels，NDS 会掉到十几帧；"
                   "关闭 = adb shell setprop debug.dualpane.ndsprobe 0 后重启 App）");
        }
    }
    // 【0.1.250】贴图缓存校验档次：默认 2 = 每帧对每条缓存条目重算哈希，内容变了就丢。
    // 这是 0.1.250 的正式行为：修复「右 1/4 串图 / 白云变形」（VRAM 贴图已变但 dirty 位没报，缓存取到旧图）。
    // 诊断用：setprop debug.dualpane.ndstexflush 0（回到旧行为）/ 1（每帧全丢）。
    {
        char pv[16] = {0};
        __system_property_get("debug.dualpane.ndstexflush", pv);
        melonDS::gDualPaneTexFlush = 2;
        if (pv[0] >= '0' && pv[0] <= '2') melonDS::gDualPaneTexFlush = pv[0] - '0';
        char b[96];
        std::snprintf(b, sizeof(b), "贴图缓存校验: %s", melonDS::gDualPaneTexFlush ? "开（逐条哈希）" : "关（旧行为）");
        nstage(b);
    }
    // 【0.1.274-C】#163 顶点属性插值口径：默认 1 = 仿射（NDS 硬件 / 软渲染语义）。
    // 诊断用：setprop debug.dualpane.ndsaffine 0 回到上游的透视校正写法，做同机 A/B。
    {
        char pv[16] = {0};
        __system_property_get("debug.dualpane.ndsaffine", pv);
        melonDS::gDualPaneAffine = 1;
        if (pv[0] == '0') melonDS::gDualPaneAffine = 0;
        nstage(melonDS::gDualPaneAffine ? "属性插值: 仿射（屏幕线性，匹配 NDS 硬件）"
                                        : "属性插值: 透视校正（上游写法，A/B 用）");
    }
    // 【0.1.274-C 诊断】大面片贴图探针：setprop debug.dualpane.ndsbigpoly 1
    {
        char pv[16] = {0};
        __system_property_get("debug.dualpane.ndsbigpoly", pv);
        melonDS::gDualPaneBigPoly = (pv[0] == '1') ? 1 : 0;
        melonDS::gDualPaneBigPolyLines = 0;
        if (melonDS::gDualPaneBigPoly) nstage("大面片贴图探针：已开启");
    }
    // 【0.1.274-D 诊断】贴图/UV 诊断档（同样走 setprop，开机即生效）
    {
        char pv[16] = {0};
        __system_property_get("debug.dualpane.ndsuvdbg", pv);
        melonDS::gDualPaneUvDbg = (pv[0] >= '0' && pv[0] <= '7') ? (pv[0] - '0') : 0;
        if (melonDS::gDualPaneUvDbg)
            nstage((std::string("贴图诊断档: ") + std::to_string(melonDS::gDualPaneUvDbg)).c_str());
    }
    const char* p = env->GetStringUTFChars(jRomPath, nullptr);
    std::string path(p ? p : "");
    env->ReleaseStringUTFChars(jRomPath, p);
    if (path.empty()) return JNI_FALSE;

    u32 len = 0, pad = 0;
    nstage((std::string("nativeInit 进入 path=") + path).c_str());
    u8* data = readAllPadded(path, &len, &pad);
    if (!data)
    {
        setError("读 ROM 文件失败（路径不可读或超过 1GB）");
        nstage("nativeInit 读文件失败");
        return JNI_FALSE;
    }

    // 用文件名推断标题，直启模式下只影响存档命名
    std::string name = path.substr(path.find_last_of('/') + 1);
    return bootFromData(data, pad, name, len) ? JNI_TRUE : JNI_FALSE;
}

/**
 * 【0.1.147】黑屏现场取样：帧 300 / 600 / 1200 / 2400 / 4000 各记一条 CPU 现场。
 *
 * 「上屏亮点」是全黑判据（每 61 个像素抽一个，共 482 个采样点）；
 * 两个 PC 加 Halted 足以区分三类黑屏：
 *   ① halted 等 IRQ —— 中断没来（卡带/SPI/定时器卡死，典型的是存档命令没回）
 *   ② PC 在 0x00000000~0x0000FFFF（BIOS/异常向量）打转 —— SWI 或数据中止
 *   ③ 不 halt 但亮点为 0 —— 画面层被关掉，是渲染问题不是死机
 */
// 【0.1.161】存档芯片活动计数（定义在 melonds_src/NDSCart/CartRetail.cpp）
namespace melonDS { namespace NDSCart {
extern u32 gDpFlashPageWrites;
extern u32 gDpFlashErases;
extern u32 gDpFlashWe;
extern u32 gDpFlashRejected;
// 【0.1.163】SPI 流量环与分命令计数
extern u16 gDpSpiRing[64];
extern u32 gDpSpiRingAt;
extern u32 gDpSpiCmdCnt[256];
extern u32 gDpSpiBytes;
extern u32 gDpSpiSel;
// 【0.1.163】红外层第一字节分类
extern u32 gDpIrPassThru;
extern u32 gDpIrIdAsk;
extern u32 gDpIrSwallowed;
extern u32 gDpIrLastCmd;
// 【0.1.165】直通兜底计数（CartRetailIR.cpp）
extern u32 gDpIrForwarded;
// 【0.1.164】SPI 收发成对记录 + 被吞事务前 4 字节
struct DpSpiTxn
{
    u8 cmd;
    u8 len;
    u8 tx[8];
    u8 rx[8];
};
extern DpSpiTxn gDpSpiTxn[16];
extern u32 gDpSpiTxnSeq;
extern u8 gDpIrSwallow[8][4];
extern u8 gDpIrSwallowBad[8];
extern u32 gDpIrTxn;
} }

static void ndsCpuProbe(const jint* top, u32 frame, bool force = false)
{
    if (!gNds) return;
    // 【0.1.275】周期性 6 行 cpu-probe（0.1.161 起的 FF3 取证残留）改为 ndsprobe 门控：
    // 每 600 帧无条件落 6 行，一局下来 native-stage 尾部窗口全是它，真发现场反而读不到。
    // force=true（Java 侧单帧超时强制抓现场）不受门控，那条真的是要现场的时候才来。
    if (!force && !melonDS::gDualPaneProbe) return;
    static u32 nextAt = 300;
    if (!force && frame < nextAt) return;

    // 【0.1.161】帧率实测：探针每次都在固定帧数被叫到，两次之间的墙钟差就能算出
    // 真实 fps 和单帧耗时。之前只有底栏的瞬时值，导出日志里看不到，没法判断
    // 「CG 卡顿是模拟器跑不满 60」还是「游戏自己在等」。
    static uint64_t lastUs = 0;
    static u32 lastFrame = 0;
    const uint64_t nowUs = melonDS::Platform::GetUSCount();
    double probeFps = 0.0, probeFrameMs = 0.0;
    if (lastUs && nowUs > lastUs && frame > lastFrame) {
        const double secs = (nowUs - lastUs) / 1000000.0;
        probeFps = (double)(frame - lastFrame) / secs;
        probeFrameMs = secs * 1000.0 / (double)(frame - lastFrame);
    }
    lastUs = nowUs;
    lastFrame = frame;

    int lit = -1;
    if (top) {
        lit = 0;
        for (int i = 0; i < 256 * 192; i += 61)
            if ((top[i] & 0x00FFFFFF) != 0) lit++;
    }
    char b[520];
    std::snprintf(b, sizeof(b),
                  "cpu-probe 帧=%u fps=%.1f 帧时=%.2fms 上屏亮点=%d/806 ARM9 pc=0x%08X cpsr=0x%08X halt=%u "
                  "字=%08X,%08X,%08X ARM7 pc=0x%08X halt=%u 存档len=%u "
                  "PC动=%u 范围=0x%08X~0x%08X",
                  (unsigned)frame, probeFps, probeFrameMs, lit, (unsigned)gNds->ARM9.R[15],
                  (unsigned)gNds->ARM9.CPSR, (unsigned)gNds->ARM9.Halted,
                  (unsigned)gNds->ARM9Read32(gNds->ARM9.R[15]),
                  (unsigned)gNds->ARM9Read32(gNds->ARM9.R[15] + 4),
                  (unsigned)gNds->ARM9Read32(gNds->ARM9.R[15] + 8),
                  (unsigned)gNds->ARM7.R[15], (unsigned)gNds->ARM7.Halted,
                  (unsigned)gNds->GetNDSSaveLength(),
                  (unsigned)gPc9Changes.load(), (unsigned)gPc9Min.load(),
                  (unsigned)gPc9Max.load());
    nstage(b);

    // 【0.1.154】第二行：把「到底是哪一类停摆」直接判出来。
    // 黑屏现场只有 PC 是 0x02000804 这一个信息，分不清下面四种截然不同的原因：
    //   存活=0            → 内核自己被 NDS::Stop 停掉了（看紧随其后的 signal-stop 行）
    //   核帧 不涨         → RunFrame 的 while(Running) 根本没进循环
    //   idle=1            → 卡在「跳到自己」的空转等待（等中断/等 ARM7）
    //   异常基 / 下一      → 走过异常向量（SWI/数据中止），需求真 BIOS 或某条指令未实现
    {
        char b2[512];
        std::snprintf(b2, sizeof(b2),
                      "cpu-probe2 帧=%u 存活=%d 核帧=%u idle9=%u irq9=%u 当前9=%08X "
                      "下一9=%08X,%08X 异常基9=0x%08X cpsr7=0x%08X idle7=%u 异常基7=0x%08X "
                      "环=%08X,%08X,%08X,%08X,%08X,%08X,%08X,%08X",
                      (unsigned)frame, gNds->IsRunning() ? 1 : 0,
                      (unsigned)gNds->NumFrames,
                      (unsigned)gNds->ARM9.IdleLoop, (unsigned)gNds->ARM9.IRQ,
                      (unsigned)gNds->ARM9.CurInstr,
                      (unsigned)gNds->ARM9.NextInstr[0], (unsigned)gNds->ARM9.NextInstr[1],
                      (unsigned)gNds->ARM9.ExceptionBase,
                      (unsigned)gNds->ARM7.CPSR,
                      (unsigned)gNds->ARM7.IdleLoop,
                      (unsigned)gNds->ARM7.ExceptionBase,
                      (unsigned)gPc9Ring[(gPc9RingAt + 0) & 7], (unsigned)gPc9Ring[(gPc9RingAt + 1) & 7],
                      (unsigned)gPc9Ring[(gPc9RingAt + 2) & 7], (unsigned)gPc9Ring[(gPc9RingAt + 3) & 7],
                      (unsigned)gPc9Ring[(gPc9RingAt + 4) & 7], (unsigned)gPc9Ring[(gPc9RingAt + 5) & 7],
                      (unsigned)gPc9Ring[(gPc9RingAt + 6) & 7], (unsigned)gPc9Ring[(gPc9RingAt + 7) & 7]);
        nstage(b2);
    }
    // 【0.1.157】第三行：卡在「等标志」的循环里时，光有 PC 判断不出在等什么。
    // 把 r0~r3/r12、[r1] 附近的内存、以及中断三件套（IME / IE / IF）+ VCOUNT 一起落下来：
    //   IF 有位置 1 但 irq9=0 → 中断没被受理（IME/IE 或 CPSR 的 I 位）
    //   IF 全 0 且 [r1] 一直不变 → 等的是内存里的游戏自己的标志，得看是谁该写它
    {
        char b3[460];
        const u32 r1 = (u32)gNds->ARM9.R[1];
        std::snprintf(b3, sizeof(b3),
                      "cpu-probe3 帧=%u r0=%08X r1=%08X r2=%08X r3=%08X r12=%08X "
                      "[r1]=%08X,%08X,%08X IME=%04X IE=%04X IF=%04X VCOUNT=%u",
                      (unsigned)frame, (unsigned)gNds->ARM9.R[0], (unsigned)r1,
                      (unsigned)gNds->ARM9.R[2], (unsigned)gNds->ARM9.R[3],
                      (unsigned)gNds->ARM9.R[12],
                      (unsigned)gNds->ARM9Read32(r1), (unsigned)gNds->ARM9Read32(r1 + 4),
                      (unsigned)gNds->ARM9Read32(r1 + 8),
                      (unsigned)(gNds->ARM9Read32(0x04000208) & 0xFFFF),
                      (unsigned)(gNds->ARM9Read32(0x04000210) & 0xFFFF),
                      (unsigned)(gNds->ARM9Read32(0x04000214) & 0xFFFF),
                      (unsigned)(gNds->ARM9Read32(0x04000006) & 0x1FF));
        nstage(b3);
    }
    // 【0.1.159】第四行：ARM7 那边的中断状态。
    // ARM7 从 HALT 里被叫醒的条件是 IF[1] & IE[1]（melonDS ARM.cpp:744 的 HaltInterrupted(1)），
    // 所以「halt=1 一直不动」只有三种可能：
    //   IF[1]==0            → 该发的事件根本没发（定时器 / IPC / 声音 DMA）
    //   IF[1]&IE[1]==0      → 事件来了但被 IE 屏蔽
    //   IF[1]&IE[1]!=0      → 中断备好了却没被处理（Halted 清位/CPSR 的 I 位问题）
    // 同时记 ARM7 的 CPSR：I 位（0x80）为 1 时它本来就不收 IRQ。
    {
        char b4[520];
        std::snprintf(b4, sizeof(b4),
                      "cpu-probe4 帧=%u ARM7 IME=%u IE=%04X IF=%04X irq7=%u halt7=%u "
                      "cpsr7=%08X I位=%u pc7=%08X 可唤醒=%u 存档芯片=%u 写=%u 擦=%u WE=%u 被拒=%u",
                      (unsigned)frame, (unsigned)(gNds->IME[1] & 0x1),
                      (unsigned)(gNds->IE[1] & 0xFFFF), (unsigned)(gNds->IF[1] & 0xFFFF),
                      (unsigned)gNds->ARM7.IRQ, (unsigned)gNds->ARM7.Halted,
                      (unsigned)gNds->ARM7.CPSR,
                      (unsigned)((gNds->ARM7.CPSR >> 7) & 0x1),
                      (unsigned)gNds->ARM7.R[15],
                      (unsigned)((gNds->IF[1] & gNds->IE[1]) ? 1 : 0),
                      (unsigned)gNds->GetNDSSaveLength(),
                      (unsigned)melonDS::NDSCart::gDpFlashPageWrites,
                      (unsigned)melonDS::NDSCart::gDpFlashErases,
                      (unsigned)melonDS::NDSCart::gDpFlashWe,
                      (unsigned)melonDS::NDSCart::gDpFlashRejected);
        nstage(b4);
    }
    // 【0.1.163】第五行：SPI 总线记账。白2 是红外卡带，存档命令要先发 0x00 前缀才能到芯片，
    // 所以这一行要能回答「游戏到底发了什么」：
    //   直通>0 且 02/0A 有计数 → 命令确实到芯片了，问题在芯片应答或游戏校验；
    //   被吞>0（吞的首字节是 06/02/9F 之类） → IR 层把存档命令吃掉了，芯片一个字节都没收到；
    //   全为 0 → 游戏连 SPI 都没碰，卡在更前面（比如卡带挂载/存档类型判定）。
    {
        char ring[240]; int p = 0; ring[0] = 0;
        {
            u32 n = melonDS::NDSCart::gDpSpiRingAt;
            if (n > 32) n = 32;
            for (u32 i = 0; i < n && p < (int)sizeof(ring) - 6; i++)
            {
                u32 idx = (melonDS::NDSCart::gDpSpiRingAt - n + i) & 63;
                u16 e = melonDS::NDSCart::gDpSpiRing[idx];
                p += std::snprintf(ring + p, sizeof(ring) - p,
                                   (e & 0x100) ? "*%02X " : "%02X ", (unsigned)(e & 0xFF));
            }
        }
        char b5[820];
        std::snprintf(b5, sizeof(b5),
                      "cpu-probe5 帧=%u SPI选择=%u 字节=%u IR直通=%u IR查ID=%u IR被吞=%u 直通兜底=%u 吞的首字节=%02X "
                      "命令 00=%u 02=%u 03=%u 04=%u 05=%u 06=%u 0A=%u 0B=%u 9F=%u D8=%u DB=%u 环(%s)",
                      (unsigned)frame,
                      (unsigned)melonDS::NDSCart::gDpSpiSel,
                      (unsigned)melonDS::NDSCart::gDpSpiBytes,
                      (unsigned)melonDS::NDSCart::gDpIrPassThru,
                      (unsigned)melonDS::NDSCart::gDpIrIdAsk,
                      (unsigned)melonDS::NDSCart::gDpIrSwallowed,
                      (unsigned)melonDS::NDSCart::gDpIrForwarded,
                      (unsigned)melonDS::NDSCart::gDpIrLastCmd,
                      (unsigned)melonDS::NDSCart::gDpSpiCmdCnt[0x00],
                      (unsigned)melonDS::NDSCart::gDpSpiCmdCnt[0x02],
                      (unsigned)melonDS::NDSCart::gDpSpiCmdCnt[0x03],
                      (unsigned)melonDS::NDSCart::gDpSpiCmdCnt[0x04],
                      (unsigned)melonDS::NDSCart::gDpSpiCmdCnt[0x05],
                      (unsigned)melonDS::NDSCart::gDpSpiCmdCnt[0x06],
                      (unsigned)melonDS::NDSCart::gDpSpiCmdCnt[0x0A],
                      (unsigned)melonDS::NDSCart::gDpSpiCmdCnt[0x0B],
                      (unsigned)melonDS::NDSCart::gDpSpiCmdCnt[0x9F],
                      (unsigned)melonDS::NDSCart::gDpSpiCmdCnt[0xD8],
                      (unsigned)melonDS::NDSCart::gDpSpiCmdCnt[0xDB],
                      ring);
        nstage(b5);
    }
    // 【0.1.164】第六行：SPI 收发成对 + 被吞事务前 4 字节。判读口径：
    //   05 n=1 且返回 0x00 → 状态寄存器读回「空闲」，游戏若要求 WIP/BP 位就不认；
    //   03 读回来全是 FF → 地址越界或没落到 SRAM，游戏读到空数据即判「备份故障」；
    //   被吞事务形如 03 00 0A 3C 且 0x000A3C < 存档长 → 那是存档读，IR 层判错，要改直通。
    {
        char b6[900]; int p = 0; b6[0] = 0;
        u32 seq = melonDS::NDSCart::gDpSpiTxnSeq;
        u32 show = seq < 5 ? seq : 5;
        p += std::snprintf(b6 + p, sizeof(b6) - p,
                           "cpu-probe6 事务总数=%u 最近%u条(旧→新)", (unsigned)seq, (unsigned)show);
        for (u32 i = 0; i < show && p < (int)sizeof(b6) - 140; i++)
        {
            u32 idx = (seq - show + i) & 15;
            const melonDS::NDSCart::DpSpiTxn& t = melonDS::NDSCart::gDpSpiTxn[idx];
            p += std::snprintf(b6 + p, sizeof(b6) - p, " [%02X n=%u", (unsigned)t.cmd, (unsigned)t.len);
            u32 m = t.len < 8 ? t.len : 8;
            for (u32 k = 0; k < m && p < (int)sizeof(b6) - 16; k++)
                p += std::snprintf(b6 + p, sizeof(b6) - p, " %02X>%02X",
                                   (unsigned)t.tx[k], (unsigned)t.rx[k]);
            p += std::snprintf(b6 + p, sizeof(b6) - p, "]");
        }
        if (p < (int)sizeof(b6) - 24)
            p += std::snprintf(b6 + p, sizeof(b6) - p, " 被吞前4字节:");
        u32 it = melonDS::NDSCart::gDpIrTxn;
        u32 seen = 0;
        for (u32 i = 0; i < 8 && seen < 3 && p < (int)sizeof(b6) - 16; i++)
        {
            u32 idx = (it - i) & 7;
            if (!melonDS::NDSCart::gDpIrSwallowBad[idx]) continue;
            seen++;
            p += std::snprintf(b6 + p, sizeof(b6) - p, " %02X%02X%02X%02X",
                               (unsigned)melonDS::NDSCart::gDpIrSwallow[idx][0],
                               (unsigned)melonDS::NDSCart::gDpIrSwallow[idx][1],
                               (unsigned)melonDS::NDSCart::gDpIrSwallow[idx][2],
                               (unsigned)melonDS::NDSCart::gDpIrSwallow[idx][3]);
        }
        if (p >= (int)sizeof(b6)) p = (int)sizeof(b6) - 1;
        b6[p] = 0;
        nstage(b6);
    }
    // 【0.1.160】采样节奏改成「前 6000 帧每 600 帧一次，之后每 3000 帧一次」。
    // 以前是 300/600/1200/2400 翻倍然后停，测不同 ROM 时卡在第 3000 帧就什么都抓不到。
    if (!force)
        nextAt = (frame < 6000) ? (nextAt + 600) : (nextAt + 3000);
}

// 【0.1.162】ARM7 HALT 计数（定义在 melonds_src/ARM.cpp）
// 【0.1.163】ARM9 中断投递计数（同文件）：taken=真进 handler，masked=被 I 位挡掉
namespace melonDS {
extern u32 gDpArm7Wake; extern u32 gDpArm7HaltTick;
extern u32 gDpArm9IrqTaken; extern u32 gDpArm9IrqMasked;
// 【0.1.164】JIT 块派发计数（同在 ARM.cpp）
extern u32 gDpJitDispatch; extern u32 gDpJitCompile;
extern u32 gDpJitRing[32]; extern u32 gDpJitRingAt;
// 【0.1.223】FF3 CG 专项：ARM7 中断来源 / 块入口环 / 两个关键地址命中
extern u32 gDpArm7IrqTaken; extern u32 gDpArm7IrqSleep;
extern u32 gDpArm7IrqBits[16]; extern u32 gDpArm7IrqRing[16]; extern u32 gDpArm7IrqRingAt;
extern u32 gDpJitRing7[16]; extern u32 gDpJitRing7At;
extern u32 gDpHitSndCb9; extern u32 gDpHitSndCb7;
extern u32 gDpHitSpin9; extern u32 gDpHitSpin7;
extern u32 gDpSpinEnter9; extern u32 gDpSpinZero9; extern u32 gDpSpinNonZero9; extern u32 gDpSpinNonZeroMin9;
extern u32 gDpSpinZeroC4; extern u32 gDpSpinZeroC8; extern u32 gDpSpinZeroCC;
}

/**
 * 【0.1.162】卡死触发式抓包。
 *
 * 之前的探针是按帧数定时采的，而采到的相位永远是 VCOUNT≈10，那里的 ARM7 本来就该
 * halt 等 VBlank、IF 本来就该是 0，所以「IF=0 / 可唤醒=0」既不能证明死锁也不能排除。
 *
 * 这里换判据：只有「上屏连续 120 帧像素完全一致（画面真的不动）+ 这 120 帧里 ARM9
 * 的 PC 几乎不变」才落现场，并且把当时的 VCOUNT 一起记下来 —— 有了 VCOUNT 就能判断
 * 这次采样有没有又踩到「等 VBlank」的正常相位。
 *
 * 同时落 ARM7 的两个计数在本窗口内的增量：
 *   唤醒增量为 0 且 haltTick 猛涨 → ARM7 整个窗口没被叫醒（死锁方向）
 *   唤醒增量约等于帧数         → ARM7 在正常轮转（负载/等同步方向）
 */
static void dpFreezeWatch(const jint* top, u32 frame)
{
    if (!top) return;

    static u32 lastHash = 0x12345678u;
    static u32 sameFrames = 0;
    static u32 winFrame = 0, winPc = 0;
    static u32 lastDumpFrame = 0x80000000u;
    static u32 lastWake = 0, lastHalt = 0;
    static u32 lastIrqTaken = 0, lastIrqMasked = 0;   // 【0.1.163】

    u32 h = 2166136261u;
    for (int i = 0; i < 256 * 192; i += 97)
        h = (h ^ (u32)top[i]) * 16777619u;
    if (h == lastHash) sameFrames++; else { lastHash = h; sameFrames = 0; }

    // 【0.1.223】心跳：每 600 帧一条累计读数，放在所有 early return 之前，不受冻结判据约束。
    // 冻结现场4 只有「画面静止 + PC 不动」同时成立才打，而 FF3 这次自旋时 PC 仍在动
    // （dPc>40），所以必须有一条不看判据的常驻读数：
    //   c8回调 累计长期停在同一个数 → 回调从装机起就没被执行过；
    //   自旋9 不涨而游戏在跑 → 自旋不是热路径，只在缓冲写满时进；
    //   块环只有 0x00001xxx → ARM7 醒着也只跑 BIOS 的 halt/idle 环，没进 SND 库。
    {
        static u32 nextHb = 0;
        static u32 hbCalls = 0;
        hbCalls++;
        if (nextHb == 0) nextHb = frame + 600;
        // 双条件：帧号到了（正常运行）或调用次数到了（帧号卡住 = 已经冻死，靠这条才采得到现场）。
        if (frame >= nextHb || hbCalls >= 300)
        {
            nextHb = frame + 300;
            hbCalls = 0;
            char r7h[200]; int k7h = 0; r7h[0] = 0;
            for (int i = 7; i >= 0 && k7h <= (int)sizeof(r7h) - 12; i--)
                k7h += std::snprintf(r7h + k7h, sizeof(r7h) - k7h, "%08X ",
                    (unsigned)melonDS::gDpJitRing7[(melonDS::gDpJitRing7At + i) & 15]);
            char bh[900];
            const u32 r10h = (u32)gNds->ARM9.R[10];
            u32 hc4 = 0, hc8 = 0, hcc = 0;
            if (r10h >= 0x02000000u && r10h < 0x03000000u)
            {
                hc4 = (u32)gNds->ARM9Read32(r10h + 0xc4);
                hc8 = (u32)gNds->ARM9Read32(r10h + 0xc8);
                hcc = (u32)gNds->ARM9Read32(r10h + 0xcc);
            }
            std::snprintf(bh, sizeof(bh),
                          "探针7 心跳 帧=%u 静止=%u帧 PC变化=%u c8回调 9=%u 7=%u 自旋9=%u 7=%u "
                          "ARM7中断=%u 睡整片=%u IE7=%04X IF7=%04X pc7=%08X pc9=%08X "
                          "r10=%08X c4=%08X c8=%08X cc=%08X 余=%08X r1=%08X r2=%08X 块环=%s",
                          (unsigned)frame, (unsigned)sameFrames, (unsigned)gPc9Changes.load(),
                          (unsigned)melonDS::gDpHitSndCb9, (unsigned)melonDS::gDpHitSndCb7,
                          (unsigned)melonDS::gDpHitSpin9, (unsigned)melonDS::gDpHitSpin7,
                          (unsigned)melonDS::gDpArm7IrqTaken, (unsigned)melonDS::gDpArm7IrqSleep,
                          (unsigned)(gNds->IE[1] & 0xFFFF), (unsigned)(gNds->IF[1] & 0xFFFF),
                          (unsigned)gNds->ARM7.R[15], (unsigned)gNds->ARM9.R[15],
                          (unsigned)r10h, (unsigned)hc4, (unsigned)hc8, (unsigned)hcc,
                          (unsigned)(hcc - (hc4 - hc8)),
                          (unsigned)gNds->ARM9.R[1], (unsigned)gNds->ARM9.R[2], r7h);
            // 【0.1.275】心跳/音频环两条改为 ndsprobe 门控：FF3 自旋归因已收口（#77），
            // 常驻每 5 秒一行只会把 native-stage 尾部窗口刷满，排查别的 ROM 时反而盖掉现场。
            if (melonDS::gDualPaneProbe) nstage(bh);
            {
                char sh2[220];
                std::snprintf(sh2, sizeof(sh2),
                              "音频环统计 进环=%u 余0=%u 非0=%u 非0最小余=%08X 末次余0:c4=%08X c8=%08X cc=%08X",
                              (unsigned)melonDS::gDpSpinEnter9, (unsigned)melonDS::gDpSpinZero9,
                              (unsigned)melonDS::gDpSpinNonZero9, (unsigned)melonDS::gDpSpinNonZeroMin9,
                              (unsigned)melonDS::gDpSpinZeroC4, (unsigned)melonDS::gDpSpinZeroC8,
                              (unsigned)melonDS::gDpSpinZeroCC);
                if (melonDS::gDualPaneProbe) nstage(sh2);
            }

            // 【0.1.223-dev】一次性把 FF3 自旋附近的 JIT 块（native 代码）落盘，供离线反汇编定位编错的那条
            {
                static bool jitDumped = false;
                const u32 pc9h = (u32)gNds->ARM9.R[15];
                if (melonDS::gDualPaneProbe && !jitDumped && pc9h >= 0x0206E000u && pc9h < 0x0206E800u)
                {
                    jitDumped = true;
                    if (FILE* f = fopen("/storage/emulated/0/DualPane/jitblock.bin", "wb"))
                    {
                        for (auto& kv : gNds->JIT.JitBlocks9)
                        {
                            if (kv.first < 0x0206E500u || kv.first > 0x0206E700u) continue;
                            melonDS::JitBlock* b = kv.second;
                            if (!b) continue;
                            const unsigned char* code = (const unsigned char*)b->EntryPoint;
                            // 头：guest起始地址 / 指令条数 / 长度 / 入口地址
                            u32 hdr[4] = { (u32)kv.first, (u32)b->Num, 512u, (u32)(uintptr_t)b->EntryPoint };
                            fwrite(hdr, 4, 4, f);
                            fwrite(code, 1, 512, f);
                            char lh[160];
                            std::snprintf(lh, sizeof(lh), "JIT块 起始=%08X 指令=%u 入口=%08X 前8字节=%02X%02X%02X%02X %02X%02X%02X%02X",
                                          (unsigned)kv.first, (unsigned)b->Num, (unsigned)(uintptr_t)b->EntryPoint,
                                          code[0], code[1], code[2], code[3], code[4], code[5], code[6], code[7]);
                            nstage(lh);
                        }
                        fclose(f);
                        nstage("JIT块 dump 完成 → /sdcard/DualPane/jitblock.bin");
                    }
                }
            }
        }
    }

    const u32 pcChanges = gPc9Changes.load();
    if (frame - winFrame < 120) return;
    const u32 dPc = pcChanges - winPc;
    const u32 dFrames = frame - winFrame;
    winFrame = frame;
    winPc = pcChanges;

    if (sameFrames < 120) return;                     // 画面还在动，不算卡
    // 【0.1.223】FF3 的自旋会让 ARM9 的 PC 在同一块里小幅摆动（dPc 常 >40），
    // 老判据「dPc<=40」会把这种真卡死漏掉，所以停卡只看「画面静止」，PC 变化只记不判。
    if (frame - lastDumpFrame < 3000) return;         // 同一个卡点只抓一次

    int lit = 0;
    for (int i = 0; i < 256 * 192; i += 61)
        if ((top[i] & 0x00FFFFFF) != 0) lit++;

    const u32 wake = melonDS::gDpArm7Wake, halt = melonDS::gDpArm7HaltTick;
    char b[560];
    std::snprintf(b, sizeof(b),
                  "冻结现场 帧=%u 画面静止=%u帧 PC变化=%u/%u帧 VCOUNT=%u 亮点=%d/806 "
                  "ARM9 pc=0x%08X cpsr=0x%08X halt9=%u ARM7 pc=0x%08X halt7=%u 唤醒+%u haltTick+%u "
                  "IME7=%u IE7=%04X IF7=%04X",
                  (unsigned)frame, (unsigned)sameFrames, (unsigned)dPc, (unsigned)dFrames,
                  (unsigned)(gNds->ARM9Read32(0x04000006) & 0x1FF), lit,
                  (unsigned)gNds->ARM9.R[15], (unsigned)gNds->ARM9.CPSR,
                  (unsigned)gNds->ARM9.Halted,
                  (unsigned)gNds->ARM7.R[15], (unsigned)gNds->ARM7.Halted,
                  (unsigned)(wake - lastWake), (unsigned)(halt - lastHalt),
                  (unsigned)(gNds->IME[1] & 0x1), (unsigned)(gNds->IE[1] & 0xFFFF),
                  (unsigned)(gNds->IF[1] & 0xFFFF));
    nstage(b);
    lastWake = wake;
    lastHalt = halt;

    {
        const u32 r1 = (u32)gNds->ARM9.R[1];
        char b2[420];
        std::snprintf(b2, sizeof(b2),
                      "冻结现场2 r0=%08X r1=%08X r2=%08X r3=%08X r12=%08X "
                      "[r1]=%08X,%08X,%08X 循环=%08X,%08X,%08X,%08X",
                      (unsigned)gNds->ARM9.R[0], (unsigned)r1,
                      (unsigned)gNds->ARM9.R[2], (unsigned)gNds->ARM9.R[3],
                      (unsigned)gNds->ARM9.R[12],
                      (unsigned)gNds->ARM9Read32(r1), (unsigned)gNds->ARM9Read32(r1 + 4),
                      (unsigned)gNds->ARM9Read32(r1 + 8),
                      (unsigned)gPc9Ring[(gPc9RingAt + 0) & 7],
                      (unsigned)gPc9Ring[(gPc9RingAt + 1) & 7],
                      (unsigned)gPc9Ring[(gPc9RingAt + 2) & 7],
                      (unsigned)gPc9Ring[(gPc9RingAt + 3) & 7]);
        nstage(b2);
    }

    // 【0.1.163】第三行：FF3 的 CG 卡在「音频缓冲等空间」的自旋里（ROM 0x0206E5F0：
    // 空间 = [ctx+0xcc] - ([ctx+0xc4] - [ctx+0xc8])，等于 0 就原地等）。
    // 这里把 r10（=sl，音频上下文指针）附近 dump 出来，直接看 c4/c8/cc 三个值到底动不动；
    // 同时落 ARM9 的中断投递增量：taken 为 0 而 masked 涨 → 回调根本没机会执行。
    {
        const u32 taken = melonDS::gDpArm9IrqTaken, masked = melonDS::gDpArm9IrqMasked;
        // 【0.1.164】JIT 块派发/编译增量：见 ARM.cpp 里的说明
        static u32 lastJitDispatch = 0, lastJitCompile = 0;
        const u32 jitDisp = melonDS::gDpJitDispatch, jitComp = melonDS::gDpJitCompile;
        const u32 r10 = (u32)gNds->ARM9.R[10];
        char ctx[400]; int p = 0; ctx[0] = 0;
        int space = -1;
        if (r10 >= 0x02000000u && r10 < 0x03000000u)
        {
            for (u32 off = 0x90; off <= 0xd8 && p < (int)sizeof(ctx) - 12; off += 4)
                p += std::snprintf(ctx + p, sizeof(ctx) - p, "%08X ",
                                   (unsigned)gNds->ARM9Read32(r10 + off));
            const u32 c4 = (u32)gNds->ARM9Read32(r10 + 0xc4);
            const u32 c8 = (u32)gNds->ARM9Read32(r10 + 0xc8);
            const u32 cc = (u32)gNds->ARM9Read32(r10 + 0xcc);
            space = (int)(cc - (c4 - c8));
        }
        else
        {
            std::snprintf(ctx, sizeof(ctx), "（r10 不在 RAM，非音频路径）");
        }
        char b3[1180]; int q = 0; char ring[300]; ring[0] = 0;
        // 【0.1.166】块级入口环：帧级 PC 采样会锁相到同一条指令上，看不出循环宽度。
        for (int i = 28; i >= 0; i -= 4)
        {
            // 只打最近 4 个块入口（每 4 个点一次，够看出「几个地址来回跳」）
            ring[q] = 0;
            q += std::snprintf(ring + q, sizeof(ring) - q, "%08X ",
                               (unsigned)melonDS::gDpJitRing[(melonDS::gDpJitRingAt + i) & 31]);
            if (q > (int)sizeof(ring) - 12) break;
        }
        std::snprintf(b3, sizeof(b3),
                      "冻结现场3 r9=%08X r10=%08X sp=%08X lr=%08X 剩余空间=%d "
                      "ARM9中断 进入+%u 被I位挡+%u JIT派发+%u JIT编译+%u "
                      "DIVCNT=%08X SQRTCNT=%08X JIT环≈%s ctx[90..d8]=%s",
                      (unsigned)gNds->ARM9.R[9], (unsigned)r10,
                      (unsigned)gNds->ARM9.R[13], (unsigned)gNds->ARM9.R[14],
                      space, (unsigned)(taken - lastIrqTaken), (unsigned)(masked - lastIrqMasked),
                      (unsigned)(jitDisp - lastJitDispatch), (unsigned)(jitComp - lastJitCompile),
                      (unsigned)gNds->ARM9Read32(0x04000280),
                      (unsigned)gNds->ARM9Read32(0x040002B0),
                      ring, ctx);
        nstage(b3);
        lastIrqTaken = taken;
        lastIrqMasked = masked;
        lastJitDispatch = jitDisp;
        lastJitCompile = jitComp;
    }

    // 【0.1.223】第四行：直接回答「c8++ 回调有没有人跑过」「ARM7 被谁叫醒」「醒着在跑什么」。
    // 判读口径：
    //   c8回调命中 长期 +0（两个 CPU 都没有）→ 回调从来没执行 → 缓冲必然写满；
    //   自旋命中 9 猛涨 → 确认 ARM9 就在这个自旋里打转；
    //   ARM7 中断+ 每帧 ≈1~2 且来源掩码含 bit0 → VBlank 正常；中断+0 而睡整片猛涨 → 没被叫醒；
    //   ARM7 块环 只有 BIOS 0x00001xxx 的几块 → 它醒着也只跑 halt 循环，没进 SND 库。
    {
        static u32 lastSnd9 = 0, lastSnd7 = 0, lastSpin9 = 0, lastSpin7 = 0;
        static u32 lastIrq7 = 0, lastSleep7 = 0;
        static u32 lastBits[16] {};

        const u32 s9 = melonDS::gDpHitSndCb9, s7 = melonDS::gDpHitSndCb7;
        const u32 p9 = melonDS::gDpHitSpin9, p7 = melonDS::gDpHitSpin7;
        const u32 irq7 = melonDS::gDpArm7IrqTaken, slp7 = melonDS::gDpArm7IrqSleep;
        u32 mask = 0;
        for (int i = 0; i < 16; i++)
        {
            if (melonDS::gDpArm7IrqBits[i] - lastBits[i]) mask |= (1u << i);
            lastBits[i] = melonDS::gDpArm7IrqBits[i];
        }
        char rb[420]; int k = 0; rb[0] = 0;
        for (int i = 15; i >= 0 && k <= (int)sizeof(rb) - 12; i--)
            k += std::snprintf(rb + k, sizeof(rb) - k, "%04X ",
                (unsigned)(melonDS::gDpArm7IrqRing[(melonDS::gDpArm7IrqRingAt + i) & 15] & 0xFFFF));
        char r7[320]; int k7 = 0; r7[0] = 0;
        for (int i = 15; i >= 0 && k7 <= (int)sizeof(r7) - 12; i--)
            k7 += std::snprintf(r7 + k7, sizeof(r7) - k7, "%08X ",
                (unsigned)melonDS::gDpJitRing7[(melonDS::gDpJitRing7At + i) & 15]);

        char b4[900];
        std::snprintf(b4, sizeof(b4),
                      "冻结现场4 c8回调 9+%u 7+%u | 自旋 9+%u 7+%u | ARM7中断+%u 睡整片+%u 来源掩码=%04X "
                      "| ARM7 IF&IE环=%s| ARM7 块环=%s",
                      (unsigned)(s9 - lastSnd9), (unsigned)(s7 - lastSnd7),
                      (unsigned)(p9 - lastSpin9), (unsigned)(p7 - lastSpin7),
                      (unsigned)(irq7 - lastIrq7), (unsigned)(slp7 - lastSleep7), (unsigned)mask,
                      rb, r7);
        nstage(b4);
        lastSnd9 = s9; lastSnd7 = s7; lastSpin9 = p9; lastSpin7 = p7;
        lastIrq7 = irq7; lastSleep7 = slp7;
    }

    lastDumpFrame = frame;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_dualpane_app_EmulatorCore_nativeRunFrame(JNIEnv* env, jobject, jintArray jTop, jintArray jBottom)
{
    // 【0.1.250-e2】急停期间不抢锁、不推进帧：返回 0 让上层当作「这一拍没有新画面」。
    if (gNdsHoldFrames.load(std::memory_order_relaxed)) return 0;
    std::unique_lock<std::mutex> lock(gNdsLock);
    if (!gNds) return -1;

    // 【0.1.190】整帧级看门狗 + 分段计时：任何一条 return 都会由 RAII 把「在帧内」清掉。
    DogStepScope dog_scope;
    FrameSegReporter seg;
    seg.frame = gFrame;
    gDogPhase.store(1, std::memory_order_relaxed);   // 1 = 内核循环

#if DP_HAS_GL
    // RunFrame 里的 GL 渲染命令必须在属主的上下文里发，否则全部落空、纹理永不写入。
    // emu-clock 线程第一次进来会建共享上下文；之后每帧复用同一个，渲染与 readPixels 同上下文可见。
    if (gGl && !dualpane_nds::MakeCurrent()) {
        // 曾经踩过：载入线程没解绑 → 这里每帧 EGL_BAD_ACCESS → 画面全黑但没有任何提示。
        // 留一行证据（限流，别每帧刷盘），下次看日志就能直接定位。
        static thread_local int miss = 0;
        if ((miss++ % 120) == 0) nstage("抓帧线程绑定 GL 上下文失败：画面会是全黑");
        return -1;
    }
#endif
    // 加速：一次调用推进 N 个模拟帧（游戏时序必须逐帧走，不能跳），回读只做最后一次。
    const int turbo = gTurbo.load(std::memory_order_relaxed) > 1
                              ? gTurbo.load(std::memory_order_relaxed)
                              : 1;
    for (int i = 0; i < turbo; ++i) {
        gNds->RunFrame();
        // 【0.1.188】看门狗心跳：这次 RunFrame 真的返回了才算「有进展」。
        // 卡在 RunFrame 里面时这里不会执行，2 秒后看门狗线程就会替我们把现场写出来。
        gDogProgMs.store(dogNowMs(), std::memory_order_relaxed);
        gDogProgFrame.store(gFrame + static_cast<u32>(i), std::memory_order_relaxed);
        // 【0.1.151】ARM9 PC 变化计数：JIT 下 R[15] 只在块入口刷新，单点采样可能
        // 长期停在同一个块首（看起来像死机其实在跑）。这里每帧对比一次，
        // 累计「PC 变过多少次」——为 0 才是真卡死，几十万就是画面层的锅。
        {
            const u32 pc = (u32)gNds->ARM9.R[15];
            static u32 lastPc = 0;
            if (pc != lastPc) {
                lastPc = pc;
                gPc9Changes.fetch_add(1, std::memory_order_relaxed);
            }
            static u32 minPc = 0xFFFFFFFFu, maxPc = 0;
            if (pc < minPc) minPc = pc;
            if (pc > maxPc) maxPc = pc;
            gPc9Min.store(minPc); gPc9Max.store(maxPc);
            gPc9Ring[gPc9RingAt & 7] = pc;
            gPc9RingAt++;
        }
        // 【0.1.223-dbg】逐帧音频环轨迹：从开机一直记到卡死，看「已填」是慢慢爬满
        // 还是一次越界。每 4 帧一行，只记前 900 帧（约 15 秒，覆盖片头 CG）。
        // 【0.1.275】同样改 ndsprobe 门控：原来是「每 4 帧一行、前 900 帧（约 15 秒）」
        // 无条件落盘，每个 ROM 一开机就先刷 150+ 行，把载入阶段的真实现场挤到窗口外。
        if (melonDS::gDualPaneProbe && gFrame + (u32)i < 900 && ((gFrame + (u32)i) % 4) == 0)
        {
            const u32 ctx = (u32)gNds->ARM9.R[10];
            if (ctx >= 0x02000000u && ctx < 0x03000000u)
            {
                const u32 c4 = gNds->ARM9Read32(ctx + 0xc4);
                const u32 c8 = gNds->ARM9Read32(ctx + 0xc8);
                const u32 cc = gNds->ARM9Read32(ctx + 0xcc);
                char bl[128];
                static uint64_t prevT9 = 0, prevT7 = 0;
                const uint64_t t9 = (uint64_t)gNds->ARM9Timestamp;
                const uint64_t t7 = (uint64_t)gNds->ARM7Timestamp;
                std::snprintf(bl, sizeof(bl), "环轨迹 帧=%u 写入=%u 播放=%u 容量=%u 已填=%d 周期9=%llu 周期7=%llu",
                              (unsigned)(gFrame + (u32)i), (unsigned)c4, (unsigned)c8,
                              (unsigned)cc, (int)(c4 - c8),
                              (unsigned long long)(t9 - prevT9), (unsigned long long)(t7 - prevT7));
                prevT9 = t9; prevT7 = t7;
                nstage(bl);
            }
        }
        // 【0.1.154】载入后头 8 帧逐帧留痕：黑屏 ROM 到底「一动没动」还是
        // 「跑了几步才停」只能在最开始这几帧看出来（等到帧 300 已经都一样了）。
        if (gFrame + (u32)i < 8) {
            char bs[256];
            std::snprintf(bs, sizeof(bs),
                          "boot-step 帧=%u pc9=0x%08X cpsr9=0x%08X pc7=0x%08X halt9=%u idle9=%u 存活=%d 核帧=%u",
                          (unsigned)(gFrame + (u32)i), (unsigned)gNds->ARM9.R[15],
                          (unsigned)gNds->ARM9.CPSR, (unsigned)gNds->ARM7.R[15],
                          (unsigned)gNds->ARM9.Halted, (unsigned)gNds->ARM9.IdleLoop,
                          gNds->IsRunning() ? 1 : 0, (unsigned)gNds->NumFrames);
            nstage(bs);
        }
        // 冻结值每帧回写一次：turbo 时中间帧也会把 HP 之类的派生值改回去，
        // 只压最后一帧的话游戏逻辑自己读到的是被改回来的值。
        ApplyFrozen();
    }
    gFrame += static_cast<u32>(turbo);
    seg.t1 = dogNowMs();                              // 内核循环结束
    gDogPhase.store(2, std::memory_order_relaxed);   // 2 = 回拷

#if DP_HAS_GL
    if (gGl) {
        void* top = nullptr;
        void* bottom = nullptr;
        // GL 渲染器不走 RAM 帧缓冲：返回 false，top 实际是纹理句柄
        gNds->GPU.GetFramebuffers(&top, &bottom);
        if (!top) return -1;
        const GLuint tex = *static_cast<GLuint*>(top);

        const int w = glScreenW();
        const int h = glScreenH();
        const jint need = w * h;
        if (env->GetArrayLength(jTop) < need || env->GetArrayLength(jBottom) < need) {
            // Java 侧还以为只有 256×192：数组没扩容，别越界写
            return -1;
        }

        static thread_local std::vector<jint> tTopGL, tBottomGL;
        if ((jint)tTopGL.size() < need) {
            tTopGL.resize(need);
            tBottomGL.resize(need);
        }
        // 【0.1.269】先拿上一帧已经读进 PBO 的像素（纯 memcpy，不等 GPU）；
        // 首帧或倍率刚变时没有可取的，退回同步读一次，保证不出现黑屏。
        const bool fresh = asyncConsume(tTopGL.data(), tBottomGL.data());
        if (!fresh) {
            if (!readGlScreen(tex, 0, w, h, tTopGL.data(), tTopGL.size())) return -1;
            if (!readGlScreen(tex, 1, w, h, tBottomGL.data(), tBottomGL.size())) return -1;
        }
        // 本帧像素发起异步读，下一帧取；这样 GPU 与 CPU 不再互相等。
        asyncIssue(tex, w, h);
        seg.t2 = dogNowMs();                          // 回拷结束
        gDogPhase.store(3, std::memory_order_relaxed);   // 3 = 回传

        // 【0.1.187 诊断】把「框一样大、画面却一上一下」量化成行数。
        // 只要黑边是「焊在帧里」的，两屏就会出现不对称的顶黑/底黑；
        // 若黑边来自屏幕矩形，位图本身不会有黑行。
        // 【0.1.276】默认不跑：每 60 帧要整片扫两屏位图（3x 时每帧 2×768×576=88 万像素），
        // 白占 CPU 还把 native-stage 刷成一屏一行；排查黑边时才开 ndsprobe。
        {
            static int dbgBand = 0;
            if (melonDS::gDualPaneProbe && ++dbgBand >= 60) {
                dbgBand = 0;
                int top_black[2], bot_black[2];
                for (int s = 0; s < 2; s++) {
                    const jint* px = (s == 0) ? tTopGL.data() : tBottomGL.data();
                    int tb = 0, bb = 0;
                    for (int y = 0; y < h; y++) {
                        const jint* row = px + (size_t)y * w;
                        int lit = 0;
                        for (int x = 0; x < w; x++) {
                            jint c = row[x];
                            if (((c >> 16) & 0xFF) > 6 || ((c >> 8) & 0xFF) > 6 || (c & 0xFF) > 6) { lit = 1; break; }
                        }
                        if (lit) break;
                        tb++;
                    }
                    for (int y = h - 1; y >= 0; y--) {
                        const jint* row = px + (size_t)y * w;
                        int lit = 0;
                        for (int x = 0; x < w; x++) {
                            jint c = row[x];
                            if (((c >> 16) & 0xFF) > 6 || ((c >> 8) & 0xFF) > 6 || (c & 0xFF) > 6) { lit = 1; break; }
                        }
                        if (lit) break;
                        bb++;
                    }
                    top_black[s] = tb;
                    bot_black[s] = bb;
                }
                char b[200];
                std::snprintf(b, sizeof(b),
                    "NDS3D 画面: %dx%d 上屏顶黑=%d 底黑=%d 下屏顶黑=%d 底黑=%d 帧=%u",
                    w, h, top_black[0], bot_black[0], top_black[1], bot_black[1], (unsigned)gFrame);
                dp_stage_line(b);
            }
        }

        env->SetIntArrayRegion(jTop, 0, need, tTopGL.data());
        env->SetIntArrayRegion(jBottom, 0, need, tBottomGL.data());
        ndsCpuProbe(tTopGL.data(), gFrame);
        dpFreezeWatch(tTopGL.data(), gFrame);
        return (jint)gFrame;
    }
#endif

    void* top = nullptr;
    void* bottom = nullptr;
    if (!gNds->GPU.GetFramebuffers(&top, &bottom)) return -1;

    const jint count = 256 * 192;
    const u32* srcTop = (const u32*)top;
    const u32* srcBottom = (const u32*)bottom;

    // 原来在栈上开两个 256*192 的 jint 数组（各 196KB），JNI 线程栈只有 1MB 左右，
    // 叠加 RunFrame 自身的栈很容易踩到 guard page。改成线程局部的堆缓冲。
    static thread_local std::vector<jint> tTop;
    static thread_local std::vector<jint> tBottom;
    if ((int)tTop.size() < count) { tTop.resize(count); tBottom.resize(count); }
    // 【0.1.181】行序：GL 路径在 readGlScreen 里已经翻过一次（配合 Java 侧 frameFlipV 的默认翻转），
    // 软渲染路径原来直接照搬，漏了这一翻，整幅画面就上下颠倒——倒过来的字看起来也像镜像。
    for (int y = 0; y < 192; y++)
    {
        const u32* sTop = srcTop + (size_t)(191 - y) * 256;
        const u32* sBot = srcBottom + (size_t)(191 - y) * 256;
        jint* dTop = tTop.data() + (size_t)y * 256;
        jint* dBot = tBottom.data() + (size_t)y * 256;
        for (int x = 0; x < 256; x++)
        {
            dTop[x] = (jint)sTop[x];
            dBot[x] = (jint)sBot[x];
        }
    }
    env->SetIntArrayRegion(jTop, 0, count, tTop.data());
    env->SetIntArrayRegion(jBottom, 0, count, tBottom.data());
    seg.t2 = dogNowMs();                              // 软渲染路径：拷贝结束（回拷≈0）
    gDogPhase.store(3, std::memory_order_relaxed);
    ndsCpuProbe(tTop.data(), gFrame);
    dpFreezeWatch(tTop.data(), gFrame);

    return (jint)gFrame;
}

extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeTouch(JNIEnv*, jobject, jint x, jint y)
{
    std::lock_guard<std::mutex> lock(gNdsLock);
    if (!gNds) return;
    if (x < 0) x = 0;
    if (y < 0) y = 0;
    if (x > 255) x = 255;
    if (y > 191) y = 191;
    gNds->TouchScreen((u16)x, (u16)y);
}

extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeReleaseTouch(JNIEnv*, jobject)
{
    std::lock_guard<std::mutex> lock(gNdsLock);
    if (gNds) gNds->ReleaseScreen();
}

/** 读 SPU 的环形输出缓冲：交错立体声 s16，返回实际读到的帧数。 */
extern "C" JNIEXPORT jint JNICALL
Java_io_dualpane_app_EmulatorCore_nativeReadAudio(JNIEnv* env, jobject, jshortArray jOut, jint maxFrames)
{
    if (jOut == nullptr) return 0;
    std::lock_guard<std::mutex> lock(gNdsLock);
    if (!gNds) return 0;
    jshort* buf = env->GetShortArrayElements(jOut, nullptr);
    if (!buf) return 0;
    int n = gNds->SPU.ReadOutput((s16*)buf, maxFrames);
    env->ReleaseShortArrayElements(jOut, buf, 0);
    // 加速时照常排空缓冲（不排空会在退出加速的瞬间把积压样本一次性放出来），但对上层静音。
    return gTurbo.load() > 1 ? 0 : n;
}

/// 加速倍率：1=原速，2/3=一次 tick 推进多帧。0 或负数按原速处理。
extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetSpeed(JNIEnv*, jclass, jint speed) {
    if (speed < 1) speed = 1;
    if (speed > 4) speed = 4;
    gTurbo.store(speed);
}

// ============================================================================
// 金手指 / 内存修改 / 即时存档（0.1.114）
// ============================================================================

static void nstageS(const std::string& msg)
{
    nstage(msg.c_str());
}

/// 把 "XXXXXXXX YYYYYYYY" 文本解析成 AREngine 要的 u32 指令流。
/// 每行两段 8 位十六进制；`#` 之后是注释；空行跳过 —— 与 melonDS ARCodeFile 的格式一致。
static void ParseARCode(const char* text, std::vector<u32>& out) {
    out.clear();
    if (!text) return;
    const char* p = text;
    while (*p) {
        // 取一行
        const char* eol = p;
        while (*eol && *eol != '\n') ++eol;
        std::string line(p, eol);
        p = *eol ? eol + 1 : eol;

        const auto hash = line.find('#');
        if (hash != std::string::npos) line.resize(hash);
        if (line.find_first_not_of(" \t\r") == std::string::npos) continue;

        unsigned a = 0, b = 0;
        // 一行里允许 1~2 段（有人只写一半），凑够两段才入队
        if (std::sscanf(line.c_str(), "%8x %8x", &a, &b) == 2) {
            out.push_back(a);
            out.push_back(b);
        }
    }
}

/// 设置金手指：names[i] 对应 codes[i]，只传"已启用"的条目；传空数组等于全部关闭。
extern "C" JNIEXPORT jboolean JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetCheats(JNIEnv* env, jobject, jobjectArray jNames,
                                                 jobjectArray jCodes) {
    std::lock_guard<std::mutex> lock(gNdsLock);
    if (!gNds) return JNI_FALSE;

    gNds->AREngine.Cheats.clear();
    const jsize n = jNames ? env->GetArrayLength(jNames) : 0;
    for (jsize i = 0; i < n; ++i) {
        auto jname = static_cast<jstring>(env->GetObjectArrayElement(jNames, i));
        auto jcode = jCodes ? static_cast<jstring>(env->GetObjectArrayElement(jCodes, i)) : nullptr;
        const char* name = jname ? env->GetStringUTFChars(jname, nullptr) : nullptr;
        const char* code = jcode ? env->GetStringUTFChars(jcode, nullptr) : nullptr;

        melonDS::ARCode entry{};
        entry.Parent = nullptr;
        entry.Name = name ? name : "cheat";
        entry.Enabled = true;
        ParseARCode(code, entry.Code);
        if (!entry.Code.empty()) {
            gNds->AREngine.Cheats.push_back(std::move(entry));
        }

        if (code) env->ReleaseStringUTFChars(jcode, code);
        if (name) env->ReleaseStringUTFChars(jname, name);
        if (jcode) env->DeleteLocalRef(jcode);
        if (jname) env->DeleteLocalRef(jname);
    }
    return JNI_TRUE;
}

/// 【0.1.267】卡带头的游戏码（`'B','K','I','J'` → 0x4A494B42，和 ROMList / AR Database
/// 用的是同一个内存序）。没载入或取不到时返回 0，Java 侧据此放弃按游戏码找金手指。
extern "C" JNIEXPORT jint JNICALL
Java_io_dualpane_app_EmulatorCore_nativeGameCode(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gNdsLock);
    if (!gNds) return 0;
    const auto* cart = gNds->GetNDSCart();
    if (!cart) return 0;
    // 注意不能用 cart->ID()：那是卡带类型编号，不是游戏码。游戏码在头里 0x0C，
    // GameCodeAsU32() 按内存序拼成 u32，和 ROMList / AR Database 索引的表示一致。
    return static_cast<jint>(cart->GetHeader().GameCodeAsU32());
}

// ---- 【0.1.267】R4/AK 金手指库（usrcheat.dat） ----
// 一个 43MB 的库不可能整库搬进 Java 内存：这里常驻一份 ARDatabaseDAT（它自己会按游戏码
// 建目录索引），每次只把「当前这个游戏码」下的条目展开成文本数组交给 Java。
static std::unique_ptr<melonDS::ARDatabaseDAT> gCheatDb;
static std::string gCheatDbPath;

static void collectArCodes(const melonDS::ARCodeCat& cat, const std::string& prefix,
                           std::vector<std::string>& out) {
    for (const auto& item : cat.Children) {
        if (const auto* code = std::get_if<melonDS::ARCode>(&item)) {
            if (code->Code.size() < 2) continue;
            std::string name = prefix.empty() ? code->Name : prefix + " · " + code->Name;
            if (name.empty()) name = "cheat";
            std::string row = name;
            row.push_back('\x01');
            for (size_t i = 0; i + 1 < code->Code.size(); i += 2) {
                char buf[32];
                std::snprintf(buf, sizeof(buf), "%08X %08X",
                              (unsigned)code->Code[i], (unsigned)code->Code[i + 1]);
                row += buf;
                row += '\n';
            }
            out.push_back(std::move(row));
        } else if (const auto* sub = std::get_if<melonDS::ARCodeCat>(&item)) {
            std::string p = prefix.empty() ? sub->Name : prefix + " · " + sub->Name;
            collectArCodes(*sub, p, out);
        }
    }
}

/// 返回每项一行 `名字\x01代码(8+8 每行)`；库格式不对 / 没有这个游戏码 / 读不到时返回 null。
extern "C" JNIEXPORT jobjectArray JNICALL
Java_io_dualpane_app_EmulatorCore_nativeCheatDb(JNIEnv* env, jclass, jstring jpath,
                                                jint jgameCode) {
    if (!jpath || jgameCode == 0) return nullptr;
    const char* p = env->GetStringUTFChars(jpath, nullptr);
    std::string path = p ? p : "";
    if (p) env->ReleaseStringUTFChars(jpath, p);
    if (path.empty()) return nullptr;

    if (!gCheatDb || gCheatDbPath != path) {
        gCheatDb.reset();
        gCheatDbPath = path;
        gCheatDb = std::make_unique<melonDS::ARDatabaseDAT>(path);
        __android_log_print(ANDROID_LOG_INFO, "DualPane",
                            "cheat-db load %s error=%d", path.c_str(), gCheatDb ? gCheatDb->Error : 1);
    }
    if (!gCheatDb || gCheatDb->Error) return nullptr;

    std::vector<std::string> rows;
    auto entries = gCheatDb->GetEntriesByGameCode(static_cast<u32>(jgameCode));
    for (auto& e : entries) collectArCodes(e.RootCat, "", rows);
    __android_log_print(ANDROID_LOG_INFO, "DualPane",
                        "cheat-db code=%08X games=%d rows=%d",
                        (unsigned)jgameCode, (int)entries.size(), (int)rows.size());
    if (rows.empty()) return nullptr;

    jclass scls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(rows.size()), scls, nullptr);
    for (size_t i = 0; i < rows.size(); ++i) {
        jstring s = env->NewStringUTF(rows[i].c_str());
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

/// 内存读：width 1/2/4，地址走 ARM9 总线（主内存/VRAM/IO 都能取到）。
extern "C" JNIEXPORT jint JNICALL
Java_io_dualpane_app_EmulatorCore_nativeReadMem(JNIEnv*, jobject, jint addr, jint width) {
    std::lock_guard<std::mutex> lock(gNdsLock);
    if (!gNds) return 0;
    const u32 a = static_cast<u32>(addr);
    switch (width) {
    case 1:
        return gNds->ARM9Read8(a);
    case 2:
        return gNds->ARM9Read16(a);
    default:
        return static_cast<jint>(gNds->ARM9Read32(a));
    }
}

/// 内存写：同上。写入立刻对内核生效（下一帧就能看到）。
extern "C" JNIEXPORT jboolean JNICALL
Java_io_dualpane_app_EmulatorCore_nativeWriteMem(JNIEnv*, jobject, jint addr, jint width,
                                                 jint value) {
    std::lock_guard<std::mutex> lock(gNdsLock);
    if (!gNds) return JNI_FALSE;
    const u32 a = static_cast<u32>(addr);
    const u32 v = static_cast<u32>(value);
    switch (width) {
    case 1:
        gNds->ARM9Write8(a, static_cast<u8>(v));
        break;
    case 2:
        gNds->ARM9Write16(a, static_cast<u16>(v));
        break;
    default:
        gNds->ARM9Write32(a, v);
        break;
    }
    return JNI_TRUE;
}

// ============================================================================
// 内存扫描器（CE 风格）+ 冻结（0.1.115）
// ----------------------------------------------------------------------------
// CE 的用法：扫全内存 → 游戏里让数值变化 → 反复「再扫」收缩候选 → 在列表里改值/锁定。
// 这里把同一套语义落下来：
//   nativeScanFirstExact(值)  首扫：全内存找等于该值的地址
//   nativeScanNextExact(值)   再扫：只在候选里留下等于新值的
//   nativeScanFirstUnknown()  首扫（未知初值）：只存快照，候选=全部对齐地址
//   nativeScanFilter(op)      过滤：已变/变大/变小/未变，与「上一轮的值」比
//
// 性能关键：比对全部在宿主内存上直接做（MainRAM 指针），不走 ARM9Read 的总线解码。
// 4MB 扫一遍是毫秒级；走总线读一次扫描要几秒，手机上没法用。
// ============================================================================

namespace {

struct ScanSeg {
    u32 vaddr;
    u8* ptr;
    u32 len;
};

/// NDS 的可写数据只有主内存一段（ARM9 视角 0x02000000，4MB）。
/// VRAM 不放游戏变量，扫进来只会制造误命中，所以不扫。
std::vector<ScanSeg> CollectScanSegs() {
    std::vector<ScanSeg> segs;
    if (gNds && gNds->MainRAM) {
        segs.push_back({0x02000000u, gNds->MainRAM, 0x400000u});
    }
    return segs;
}

inline u32 LoadVal(const u8* p, int width) {
    switch (width) {
    case 1:
        return p[0];
    case 2: {
        u16 v;
        std::memcpy(&v, p, sizeof(v));
        return v;
    }
    default: {
        u32 v;
        std::memcpy(&v, p, sizeof(v));
        return v;
    }
    }
}

inline int NormWidth(int width) {
    return width == 1 ? 1 : width == 2 ? 2 : 4;
}

struct ScanSnapSeg {
    u32 vaddr;
    u32 len;
    std::vector<u8> data;
};

struct ScanState {
    bool ready = false;
    int width = 2;
    std::vector<u32> addrs;         ///< 候选地址
    std::vector<u32> prev;          ///< 上一轮的值，与 addrs 平行（判断变大/变小要靠它）
    std::vector<ScanSnapSeg> snap;  ///< 未知初值首扫的快照
    bool has_snap = false;
};

ScanState gScan;

/// 候选上限：2M 条 ≈ 8MB。再多的候选也没法人工挑，直接截断。
constexpr std::size_t kScanMax = 2000000;

/// 按虚拟地址在当前内存取值；不在可写段返回 false。
bool ReadAtVaddr(u32 addr, int width, u32& out, const std::vector<ScanSeg>& segs) {
    for (const auto& s : segs) {
        const u32 off = addr - s.vaddr;
        if (addr < s.vaddr || off + (u32)width > s.len) continue;
        out = LoadVal(s.ptr + off, width);
        return true;
    }
    return false;
}

/// op: 0=已改变 1=变大 2=变小 3=未变
inline bool OpMatch(u32 cur, u32 prev, int op) {
    switch (op) {
    case 0:
        return cur != prev;
    case 1:
        return cur > prev;
    case 2:
        return cur < prev;
    default:
        return cur == prev;
    }
}

void ScanReset() {
    gScan = ScanState{};
}

int ScanFirstExact(u32 value, int width) {
    const auto segs = CollectScanSegs();
    ScanReset();
    gScan.width = width;
    gScan.ready = true;
    for (const auto& s : segs) {
        for (u32 off = 0; off + (u32)width <= s.len; off += (u32)width) {
            if (LoadVal(s.ptr + off, width) != value) continue;
            gScan.addrs.push_back(s.vaddr + off);
            gScan.prev.push_back(value);
            if (gScan.addrs.size() >= kScanMax) return (int)gScan.addrs.size();
        }
    }
    return (int)gScan.addrs.size();
}

int ScanNextExact(u32 value) {
    if (!gScan.ready) return 0;
    const auto segs = CollectScanSegs();
    const int w = gScan.width;
    std::vector<u32> outAddr, outPrev;
    outAddr.reserve(gScan.addrs.size());
    outPrev.reserve(gScan.addrs.size());
    for (std::size_t i = 0; i < gScan.addrs.size(); ++i) {
        u32 cur = 0;
        if (!ReadAtVaddr(gScan.addrs[i], w, cur, segs)) continue;
        if (cur != value) continue;
        outAddr.push_back(gScan.addrs[i]);
        outPrev.push_back(cur);
    }
    gScan.addrs.swap(outAddr);
    gScan.prev.swap(outPrev);
    return (int)gScan.addrs.size();
}

/// 未知初值首扫：只做全量快照，候选留到第一次过滤时生成。
/// 返回「待过滤的对齐地址总数」，UI 用它显示「全部地址」。
int ScanFirstUnknown(int width) {
    const auto segs = CollectScanSegs();
    ScanReset();
    gScan.width = width;
    gScan.ready = true;
    gScan.has_snap = true;
    std::size_t total = 0;
    for (const auto& s : segs) {
        ScanSnapSeg ss;
        ss.vaddr = s.vaddr;
        ss.len = s.len;
        ss.data.assign(s.ptr, s.ptr + s.len);
        total += (std::size_t)s.len / (std::size_t)width;
        gScan.snap.push_back(std::move(ss));
    }
    return (int)total;
}

int ScanFilter(int op) {
    if (!gScan.ready) return 0;
    const auto segs = CollectScanSegs();
    const int w = gScan.width;
    std::vector<u32> outAddr, outPrev;

    if (gScan.has_snap) {
        // 第一次过滤：快照值就是「上一轮的值」
        for (const auto& s : gScan.snap) {
            for (u32 off = 0; off + (u32)w <= s.len; off += (u32)w) {
                u32 cur = 0;
                if (!ReadAtVaddr(s.vaddr + off, w, cur, segs)) continue;
                const u32 old = LoadVal(s.data.data() + off, w);
                if (!OpMatch(cur, old, op)) continue;
                outAddr.push_back(s.vaddr + off);
                outPrev.push_back(cur);
                if (outAddr.size() >= kScanMax) break;
            }
            if (outAddr.size() >= kScanMax) break;
        }
        gScan.has_snap = false;
        gScan.snap.clear();
        gScan.snap.shrink_to_fit();
    } else {
        outAddr.reserve(gScan.addrs.size());
        outPrev.reserve(gScan.addrs.size());
        for (std::size_t i = 0; i < gScan.addrs.size(); ++i) {
            u32 cur = 0;
            if (!ReadAtVaddr(gScan.addrs[i], w, cur, segs)) continue;
            if (!OpMatch(cur, gScan.prev[i], op)) continue;
            outAddr.push_back(gScan.addrs[i]);
            outPrev.push_back(cur);
        }
    }
    gScan.addrs.swap(outAddr);
    gScan.prev.swap(outPrev);
    return (int)gScan.addrs.size();
}

/// 冻结：每帧末尾把值写回去。游戏每帧重算 HP/属性这类派生值时，只有这样才能压住。
/// 每条自带宽度 —— 用户可能先冻了一个 32 位 HP，又冻了一个 8 位标记。
struct FrozenEntry {
    u32 addr;
    u32 value;
    u8 width;
};

std::vector<FrozenEntry> gFrozen;

void ApplyFrozen() {
    if (gFrozen.empty() || !gNds) return;
    for (const auto& f : gFrozen) {
        switch (f.width) {
        case 1:
            gNds->ARM9Write8(f.addr, (u8)f.value);
            break;
        case 2:
            gNds->ARM9Write16(f.addr, (u16)f.value);
            break;
        default:
            gNds->ARM9Write32(f.addr, f.value);
            break;
        }
    }
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_io_dualpane_app_EmulatorCore_nativeScanFirstExact(JNIEnv*, jobject, jint value, jint width) {
    std::lock_guard<std::mutex> lock(gNdsLock);
    if (!gNds) return 0;
    return ScanFirstExact((u32)value, NormWidth(width));
}

extern "C" JNIEXPORT jint JNICALL
Java_io_dualpane_app_EmulatorCore_nativeScanNextExact(JNIEnv*, jobject, jint value) {
    std::lock_guard<std::mutex> lock(gNdsLock);
    if (!gNds) return 0;
    return ScanNextExact((u32)value);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_dualpane_app_EmulatorCore_nativeScanFirstUnknown(JNIEnv*, jobject, jint width) {
    std::lock_guard<std::mutex> lock(gNdsLock);
    if (!gNds) return 0;
    return ScanFirstUnknown(NormWidth(width));
}

extern "C" JNIEXPORT jint JNICALL
Java_io_dualpane_app_EmulatorCore_nativeScanFilter(JNIEnv*, jobject, jint op) {
    std::lock_guard<std::mutex> lock(gNdsLock);
    if (!gNds) return 0;
    return ScanFilter((int)op);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_dualpane_app_EmulatorCore_nativeScanCount(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gNdsLock);
    return (int)gScan.addrs.size();
}

/// 批量取结果：列表要显示几百条，逐条过 JNI 太碎，一次拷一段。
extern "C" JNIEXPORT jintArray JNICALL
Java_io_dualpane_app_EmulatorCore_nativeScanResults(JNIEnv* env, jobject, jint offset,
                                                    jint limit) {
    std::lock_guard<std::mutex> lock(gNdsLock);
    const jint total = (jint)gScan.addrs.size();
    if (offset < 0) offset = 0;
    if (offset >= total || limit <= 0) return env->NewIntArray(0);
    const jint n = (limit < total - offset) ? limit : (total - offset);
    jintArray out = env->NewIntArray(n);
    if (!out) return nullptr;
    env->SetIntArrayRegion(out, 0, n,
                           reinterpret_cast<const jint*>(gScan.addrs.data() + offset));
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeScanReset(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gNdsLock);
    ScanReset();
}

/// 冻结列表：传空数组等于全部解冻。widths 与 addrs 等长，逐条生效。
extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetFrozen(JNIEnv* env, jobject, jintArray jAddrs,
                                                  jintArray jValues, jintArray jWidths) {
    std::lock_guard<std::mutex> lock(gNdsLock);
    gFrozen.clear();
    if (!jAddrs || !jValues || !jWidths) return;
    const jsize n = env->GetArrayLength(jAddrs);
    if (n <= 0) return;
    jint* a = env->GetIntArrayElements(jAddrs, nullptr);
    jint* v = env->GetIntArrayElements(jValues, nullptr);
    jint* w = env->GetIntArrayElements(jWidths, nullptr);
    if (a && v && w) {
        gFrozen.reserve((std::size_t)n);
        for (jsize i = 0; i < n; ++i) {
            gFrozen.push_back({(u32)a[i], (u32)v[i], (u8)NormWidth((int)w[i])});
        }
    }
    if (a) env->ReleaseIntArrayElements(jAddrs, a, JNI_ABORT);
    if (v) env->ReleaseIntArrayElements(jValues, v, JNI_ABORT);
    if (w) env->ReleaseIntArrayElements(jWidths, w, JNI_ABORT);
}

/// 即时存档：melonDS 的分段流式存档，直接吃 NDS::DoSavestate。
extern "C" JNIEXPORT jboolean JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSaveState(JNIEnv* env, jobject, jstring jpath) {
    if (!jpath) return JNI_FALSE;
    const char* chars = env->GetStringUTFChars(jpath, nullptr);
    if (!chars) return JNI_FALSE;
    std::string path = chars;
    env->ReleaseStringUTFChars(jpath, chars);

    // 【0.1.156】带超时：跑帧线程卡死时存档抢不到锁，直接报失败（上层会提示进度未保存），
    // 不再让 UI 线程陪着一起等。
    std::unique_lock<std::mutex> lock;
    if (!lockNdsTimed(lock, 2500)) {
        nstageS("savestate: 等锁超时（内核卡在跑帧），放弃本次存档");
        return JNI_FALSE;
    }
    if (!gNds) return JNI_FALSE;

    melonDS::Savestate st(melonDS::Savestate::DEFAULT_SIZE);
    if (st.Error) {
        nstageS("savestate: 分配缓冲失败");
        return JNI_FALSE;
    }
    if (!gNds->DoSavestate(&st)) {
        nstageS("savestate: DoSavestate 失败");
        return JNI_FALSE;
    }
    st.Finish();

    FILE* f = std::fopen(path.c_str(), "wb");
    if (!f) {
        nstageS("savestate: 打不开输出文件 " + path);
        return JNI_FALSE;
    }
    const size_t wrote = std::fwrite(st.Buffer(), 1, st.Length(), f);
    std::fclose(f);
    if (wrote != st.Length()) {
        nstageS("savestate: 写入不完整");
        return JNI_FALSE;
    }
    nstageS("savestate: 已保存 " + std::to_string(st.Length()) + " 字节");
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_dualpane_app_EmulatorCore_nativeLoadState(JNIEnv* env, jobject, jstring jpath) {
    if (!jpath) return JNI_FALSE;
    const char* chars = env->GetStringUTFChars(jpath, nullptr);
    if (!chars) return JNI_FALSE;
    std::string path = chars;
    env->ReleaseStringUTFChars(jpath, chars);

    std::ifstream in(path, std::ios::binary);
    if (!in) {
        nstageS("loadstate: 打不开 " + path);
        return JNI_FALSE;
    }
    std::vector<u8> data((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    if (data.size() < 0x10) {
        nstageS("loadstate: 文件太小");
        return JNI_FALSE;
    }

    std::unique_lock<std::mutex> lock;
    if (!lockNdsTimed(lock, 2500)) {
        nstageS("loadstate: 等锁超时（内核卡在跑帧），放弃本次读档");
        return JNI_FALSE;
    }
    if (!gNds) return JNI_FALSE;

    melonDS::Savestate st(data.data(), static_cast<u32>(data.size()), false);
    if (st.Error) {
        nstageS("loadstate: 存档版本/结构不匹配");
        return JNI_FALSE;
    }
    if (!gNds->DoSavestate(&st)) {
        nstageS("loadstate: DoSavestate 失败");
        return JNI_FALSE;
    }
    nstageS("loadstate: 已读取 " + std::to_string(data.size()) + " 字节");
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeKeyMask(JNIEnv*, jobject, jint mask)
{
    std::lock_guard<std::mutex> lock(gNdsLock);
    if (!gNds) return;
    // melonDS 的 KEYINPUT 寄存器是「低有效」：某位为 0 表示这个键按着，为 1 表示松开
    // （NDS.cpp 里初值就是 0x007F03FF，全 1 = 全松开）。
    // 但上层（Java 界面、副屏网页）用的是「1 = 按下」的直觉写法，所以这里必须取反。
    // 之前的版本没取反，没按键时传 0 → 寄存器变成全 0 → 12 个键全被当成按住，
    // 菜单光标就疯了似地上下乱跳（这就是「光标乱跳」的真正原因）。
    u32 pressed = (u32)mask & 0x0FFF;
    gNds->SetKeyMask(~pressed & 0x0FFF);
}

extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeStop(JNIEnv*, jobject)
{
    // 拿到锁再释放：等编码线程手里那一帧跑完，避免释放后还被读。
    // 【0.1.156】但不能无限等：跑帧线程要是卡在 RunFrame() 里，永远等下去就是「✕ 没反应」。
    std::unique_lock<std::mutex> lock;
    if (!lockNdsTimed(lock, 2000))
    {
        gNdsDead.store(true);
        gNdsReleaseTimedOut.store(true);
        nstage("释放内核：跑帧线程卡死，等锁 2 秒超时，放弃回收（需重启应用）");
        return;   // gNds 原样留着，避免卡死线程读到空指针
    }
#if DP_HAS_GL
    // GL 渲染器的析构要 glDeleteTextures/Framebuffers，必须先把上下文绑回来
    if (gGl) dualpane_nds::MakeCurrent();
#endif
    // 这里的 Stop() 是「主动释放」，会落一行 signal-stop 原因=External，属正常噪声
    nstage("释放内核：主动停止");
    if (gNds) gNds->Stop();
    ndsDrop();
#if DP_HAS_GL
    if (gReadFbo) {
        glDeleteFramebuffers(1, &gReadFbo);
        gReadFbo = 0;
    }
    asyncDrop();   // 【0.1.269】PBO 跟着上下文一起销毁，否则下次载入是野 ID
    dualpane_nds::ReleaseGL();
    gGl = false;
#endif
    nstage("内核已释放");
}

/**
 * 【0.1.250-e2】帧推进急停开关（true=停帧，false=恢复）。
 * 只影响 nativeRunFrame 的入口判断，不碰内核对象，随时可以恢复。
 */
extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeHoldFrames(JNIEnv*, jobject, jboolean on)
{
    const bool hold = on == JNI_TRUE;
    gNdsHoldFrames.store(hold, std::memory_order_relaxed);
    nstageS(hold ? "帧推进：急停（准备存档/退出）" : "帧推进：恢复");
}

/**
 * 【0.1.160】立刻抓一份 CPU 现场（pc / IRQ / ARM7 停机状态）。
 * Java 侧在「单帧超过 800ms」时调用：那时帧号可能还没撞上常规采样点，
 * 由这里强制落一份，卡死现场才不会漏。
 */
extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeProbeNow(JNIEnv*, jobject)
{
    std::unique_lock<std::mutex> lock;
    if (!lockNdsTimed(lock, 500)) return;   // 抢不到（帧线程卡在 RunFrame）就跳过，别拖累调用方
    if (!gNds) return;
    nstage("探针：单帧超时，强制抓现场");
    ndsCpuProbe(nullptr, gFrame, true);
}

/** 内部渲染倍率（1~4）：必须在 nativeInit 之前调用，重载 ROM 才生效。 */
extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetQuality(JNIEnv*, jobject, jint scale)
{
    if (scale < 1) scale = 1;
    if (scale > 4) scale = 4;
    gQuality = (int)scale;
}

/** 【0.1.175】3D 兼容渲染：关掉 GL 渲染器里两个「优化」，部分游戏的几何/贴图错位靠它排雷。 */
extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSet3DCompat(JNIEnv*, jobject, jboolean on)
{
    g3DCompat = on == JNI_TRUE;
}

/** 【0.1.180】按 ROM 强制软渲染：画面错误归属判定用（GL 侧 vs 3D 核心侧）。 */
extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetNdsSoft(JNIEnv*, jobject, jboolean on)
{
    // 【0.1.250】诊断用：debug.dualpane.ndssoft=1 强制软渲染（不用改 per-ROM 设置、不用点 UI）
    char sv[16] = {0};
    __system_property_get("debug.dualpane.ndssoft", sv);
    gNdsSoft = (on == JNI_TRUE) || (sv[0] == '1');
}

/**
 * 【0.1.181】深度相等测试：DS 多边形 attr bit14 的语义是「深度完全相等才落笔」。
 * 上游 melonDS 的 GL 渲染器把它退化成了 GL_LEQUAL（代码里挂着 TODO），
 * 表现为「本该只在等深处落笔的天空/背景层盖到画面上」（塞尔达两作的上屏色块）。
 * 开这个开关改用严格 GL_EQUAL 验证。默认关。
 */
extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetDepthEqStrict(JNIEnv*, jobject, jboolean on)
{
    melonDS::gDualPaneDepthEqStrict = on == JNI_TRUE;
}

/** 【0.1.182】关掉 3D 雾效（雾色就是塞尔达上屏那片浅蓝，先拿它做 A/B）。 */
extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetNdsNoFog(JNIEnv*, jobject, jboolean on)
{
    melonDS::gDualPaneNoFog = on == JNI_TRUE;
}

/** 【0.1.182】关掉 3D 边缘标记（最后一遍全屏绘制，另一个嫌疑）。 */
extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetNdsNoEdge(JNIEnv*, jobject, jboolean on)
{
    melonDS::gDualPaneNoEdge = on == JNI_TRUE;
}

/** 【0.1.185】雾密度诊断：把最终雾密度当灰度直接铺到屏幕上（替换混合），
 *  用来判断浅蓝色块到底是「雾密度被打满」还是「贴图/几何画歪了」。 */
extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetNdsFogDebug(JNIEnv*, jobject, jint mode)
{
    melonDS::gDualPaneFogDebug = (int)mode;
    // 【0.1.274-D 诊断】贴图/UV 诊断档走 setprop，不受雾诊断档牵连：
    // debug.dualpane.ndsuvdbg 0 关 / 1 UV小数 / 2 贴图色 / 3 纯几何 / 4 放大倍数 / 5 顶点色
    char pv[16] = {0};
    __system_property_get("debug.dualpane.ndsuvdbg", pv);
    if (pv[0] >= '0' && pv[0] <= '7') melonDS::gDualPaneUvDbg = pv[0] - '0';
}

/** 当前帧的屏尺寸（GL 下随倍率变，软渲染恒为 256×192）。 */
extern "C" JNIEXPORT jint JNICALL
Java_io_dualpane_app_EmulatorCore_nativeFrameWidth(JNIEnv*, jobject)
{
    return gGl ? glScreenW() : 256;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_dualpane_app_EmulatorCore_nativeFrameHeight(JNIEnv*, jobject)
{
    return gGl ? glScreenH() : 192;
}

// ===== 0.1.143：ROM 兼容性开关 + 兼容表查询（供 Java 侧「ROM 体检」用）=====

extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetSaveOverride(JNIEnv*, jclass, jint type)
{
    melonDS::NDSCart::gSaveOverride = (type < 0 || type > 10) ? -1 : (int)type;
    nstage((std::string("存档类型覆盖 ") + std::to_string(melonDS::NDSCart::gSaveOverride)).c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetForceLoad(JNIEnv*, jclass, jboolean on)
{
    melonDS::NDSCart::gForceLoad = (on == JNI_TRUE);
    nstage(("强制载入 " + std::string(melonDS::NDSCart::gForceLoad ? "开" : "关")).c_str());
}

// 【0.1.154】NDS 兼容模式：关掉 JIT 走解释器。必须在 nativeInit 之前调（bootFromData 里生效）。

extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetJit(JNIEnv*, jclass, jboolean on)
{
    gWantJit = (on == JNI_TRUE);
    nstage(gWantJit ? "JIT 设置：开（默认）" : "JIT 设置：关（兼容模式 / 解释器）");
}

/** 内核是否在跑（Running）。载入后应为 1；0 说明 RunFrame 的 while 一次都没进去。 */
extern "C" JNIEXPORT jboolean JNICALL
Java_io_dualpane_app_EmulatorCore_nativeIsRunning(JNIEnv*, jobject)
{
    // 只读一个 bool，但也要抢锁；卡死时不能把调用方（UI）一起挂住
    std::unique_lock<std::mutex> lock;
    if (!lockNdsTimed(lock, 300)) return JNI_FALSE;
    return (gNds && gNds->IsRunning()) ? JNI_TRUE : JNI_FALSE;
}

/** 返回 {命中, ROMSize, SaveMemType}。GameCode 按内存顺序拼成 u32（'B','2','V','E' → 0x45563242）。 */extern "C" JNIEXPORT jintArray JNICALL
Java_io_dualpane_app_EmulatorCore_nativeLookupRom(JNIEnv* env, jclass, jstring jCode)
{
    uint32_t code = 0;
    if (jCode != nullptr)
    {
        const char* p = env->GetStringUTFChars(jCode, nullptr);
        if (p)
        {
            for (int i = 0; i < 4 && p[i]; i++)
                code |= ((uint32_t)(uint8_t)p[i]) << (8 * i);
            env->ReleaseStringUTFChars(jCode, p);
        }
    }

    jint out[3] = {0, 0, 0};
    if (code != 0)
    {
        // 表按 GameCode 升序，二分即可
        size_t lo = 0, hi = melonDS::ROMListEntryCount;
        while (lo < hi)
        {
            size_t mid = (lo + hi) / 2;
            const uint32_t key = melonDS::ROMList[mid].GameCode;
            if (key == code)
            {
                out[0] = 1;
                out[1] = (jint)melonDS::ROMList[mid].ROMSize;
                out[2] = (jint)melonDS::ROMList[mid].SaveMemType;
                break;
            }
            if (key < code) lo = mid + 1; else hi = mid;
        }
    }

    jintArray arr = env->NewIntArray(3);
    if (arr) env->SetIntArrayRegion(arr, 0, 3, out);
    return arr;
}
