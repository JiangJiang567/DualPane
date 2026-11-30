// DualPane: melonDS JNI 桥（M0 第二半）
// 闭环：载入 ROM → 逐帧运行 → 取上/下屏像素交给 Java 编码推流。
// 音频、存档、金手指、固件选择留到后续阶段。

#include <jni.h>

#include <memory>
#include <string>
#include <fstream>
#include <vector>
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
#include <new>
#include <exception>
#include <mutex>
#include <vector>

#include "NDS.h"
#include "NDSCart.h"
#include "GPU.h"
#include "GPU_Soft.h"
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
using melonDS::u32;
using melonDS::u16;
using melonDS::s16;

namespace melonDS::Platform { void DualPaneSetSavePath(const char* path); }

static std::unique_ptr<melonDS::NDS> gNds;
static std::string gSaveDir;
static std::string gLastError;
static u32 gFrame = 0;

// ---- 渲染器选择 -----------------------------------------------------------
// GL 渲染器是 NDS 侧唯一能吃 RendererSettings（ScaleFactor/HiresCoordinates/
// BetterPolygons）的路径；软渲染器输出恒为 256×192。
// EGL 起不来、或 GL 渲染器 Init 失败，GPU::SetRenderer 自己会退回软渲染，
// 这里再用 dynamic_cast 复核一次，保证 gGl 与实际渲染器一致。
static bool gGl = false;
static int gQuality = 2;     // 内部倍率 1~4，载入前设置
static u32 gReadFbo = 0;     // GL 读回用的 FBO（懒创建）

// 内核对象被两个线程同时碰：主线程载入/释放，编码线程逐帧取画面。
// 不加锁的话，释放时正有一帧在 RunFrame 里跑 → use-after-free，
// 堆被写坏后进程 abort（用户机上第三次重载就是这么崩的）。
static std::mutex gNdsLock;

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
    char line[256];
    int n = snprintf(line, sizeof(line), "%s\n", msg);
    if (n > 0) ::write(fd, line, (size_t)n);
    ::fsync(fd);
    ::close(fd);
    __android_log_print(ANDROID_LOG_INFO, DP_TAG, "%s", msg);
}

static std::string gError;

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

static u8* readAll(const std::string& path, u32* outLen)
{
    std::ifstream in(path, std::ios::binary);
    if (!in) return nullptr;
    in.seekg(0, std::ios::end);
    std::streamoff size = in.tellg();
    if (size <= 0 || size > (1024LL << 20)) return nullptr;
    in.seekg(0, std::ios::beg);
    u8* data = new (std::nothrow) u8[(size_t)size];
    if (!data) return nullptr;
    if (!in.read((char*)data, size)) { delete[] data; return nullptr; }
    *outLen = (u32)size;
    return data;
}

/** 存档路径：<存档目录>/<ROM 名>.sav，存在就先灌进卡带再 Reset。 */
static void applySave(const std::string& name)
{
    if (gSaveDir.empty()) { melonDS::Platform::DualPaneSetSavePath(nullptr); return; }

    std::string path = gSaveDir + "/" + name + ".sav";
    melonDS::Platform::DualPaneSetSavePath(path.c_str());

    u32 savelen = gNds->GetNDSSaveLength();
    if (savelen == 0) return;

    std::ifstream in(path, std::ios::binary);
    if (!in) return;
    std::vector<u8> savedata(savelen, 0);
    in.read((char*)savedata.data(), (std::streamsize)savelen);
    if (in.gcount() > 0) gNds->SetNDSSave(savedata.data(), savelen);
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

/// GL 渲染器的两屏尺寸（内部倍率 × 原生）
static int glScreenW() { return 256 * gQuality; }
static int glScreenH() { return 192 * gQuality; }

static bool bootFromData(u8* data, u32 len, const std::string& name)
{
    if (!data || len == 0) { delete[] data; return false; }
    std::lock_guard<std::mutex> lock(gNdsLock);
    gError.clear();
    // 新内核建之前先把旧的放掉：旧对象里还压着整份 ROM（改动后 128MB 起步），
    // 连续重载几次就会把内存吃干净
    gNds.reset();

    try
    {
        nstage("parse-rom 开始");
        if (len < 0x170)
        {
            setError("文件太小，连 NDS 文件头都不够，可能不是 ROM");
            delete[] data;
            return false;
        }

        auto cart = melonDS::NDSCart::ParseROM(std::unique_ptr<u8[]>(data), len);
        if (!cart)
        {
            setError("ROM 解析失败：文件头没通过校验，常见原因是下载不完整 / 被她人裁剪过 / 不是标准 .nds");
            nstage("parse-rom 失败");
            return false;
        }
        nstage("parse-rom 完成");

        gNds = std::make_unique<melonDS::NDS>();
        nstage("NDS 对象创建完成");

        gNds->SetRenderer(std::make_unique<melonDS::SoftRenderer>(*gNds));
        nstage("软渲染器就绪");

#if DP_HAS_GL
        // 有 EGL 上下文就换 GL 渲染器：软渲染器的输出尺寸写死 256×192，
        // 只有 GL 渲染器能真正按倍率出画面。
        bool wantGl = false;
        gGl = false;
        if (dualpane_nds::InitGL()) {
            gNds->SetRenderer(std::make_unique<melonDS::GLRenderer>(*gNds, false));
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
            rs.HiresCoordinates = true;   // 高分辨率顶点坐标：放大后多边形不抖
            rs.BetterPolygons = true;     // 改进的多边形切分：三角形边缘更干净
            gNds->GPU.GetRenderer().SetRenderSettings(rs);
            nstage((std::string("渲染：GL x") + std::to_string(gQuality)).c_str());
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

        gFrame = 0;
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
    gNds.reset();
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
        u8* data = new (std::nothrow) u8[(size_t)size];
        if (!data)
        {
            setError(("内存不足：给 ROM 分配缓冲区失败（ROM 约 " +
                      std::to_string((long long)size >> 20) + "MB）").c_str());
            nstage("分配 ROM 缓冲失败");
            return false;
        }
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
        nstage((std::string("读取 ROM 完成 实际=") + std::to_string((long long)total)).c_str());
        return bootFromData(data, (u32)total, name);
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
    const char* p = env->GetStringUTFChars(jRomPath, nullptr);
    std::string path(p ? p : "");
    env->ReleaseStringUTFChars(jRomPath, p);
    if (path.empty()) return JNI_FALSE;

    u32 len = 0;
    nstage((std::string("nativeInit 进入 path=") + path).c_str());
    u8* data = readAll(path, &len);
    if (!data)
    {
        setError("读 ROM 文件失败（路径不可读或超过 1GB）");
        nstage("nativeInit 读文件失败");
        return JNI_FALSE;
    }

    // 用文件名推断标题，直启模式下只影响存档命名
    std::string name = path.substr(path.find_last_of('/') + 1);
    return bootFromData(data, len, name) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_dualpane_app_EmulatorCore_nativeRunFrame(JNIEnv* env, jobject, jintArray jTop, jintArray jBottom)
{
    std::unique_lock<std::mutex> lock(gNdsLock);
    if (!gNds) return -1;

#if DP_HAS_GL
    // RunFrame 里的 GL 渲染命令必须在属主的上下文里发，否则全部落空、纹理永不写入。
    // emu-clock 线程第一次进来会建共享上下文；之后每帧复用同一个，渲染与 readPixels 同上下文可见。
    if (gGl && !dualpane_nds::MakeCurrent()) return -1;
#endif
    gNds->RunFrame();
    gFrame++;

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
        if (!readGlScreen(tex, 0, w, h, tTopGL.data(), tTopGL.size())) return -1;
        if (!readGlScreen(tex, 1, w, h, tBottomGL.data(), tBottomGL.size())) return -1;

        env->SetIntArrayRegion(jTop, 0, need, tTopGL.data());
        env->SetIntArrayRegion(jBottom, 0, need, tBottomGL.data());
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
    for (int i = 0; i < count; i++)
    {
        tTop[i] = (jint)srcTop[i];
        tBottom[i] = (jint)srcBottom[i];
    }
    env->SetIntArrayRegion(jTop, 0, count, tTop.data());
    env->SetIntArrayRegion(jBottom, 0, count, tBottom.data());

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
    return n;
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
    // 拿到锁再释放：等编码线程手里那一帧跑完，避免释放后还被读
    std::lock_guard<std::mutex> lock(gNdsLock);
#if DP_HAS_GL
    // GL 渲染器的析构要 glDeleteTextures/Framebuffers，必须先把上下文绑回来
    if (gGl) dualpane_nds::MakeCurrent();
#endif
    if (gNds) gNds->Stop();
    gNds.reset();
#if DP_HAS_GL
    if (gReadFbo) {
        glDeleteFramebuffers(1, &gReadFbo);
        gReadFbo = 0;
    }
    dualpane_nds::ReleaseGL();
    gGl = false;
#endif
    nstage("内核已释放");
}

/** 内部渲染倍率（1~4）：必须在 nativeInit 之前调用，重载 ROM 才生效。 */
extern "C" JNIEXPORT void JNICALL
Java_io_dualpane_app_EmulatorCore_nativeSetQuality(JNIEnv*, jobject, jint scale)
{
    if (scale < 1) scale = 1;
    if (scale > 4) scale = 4;
    gQuality = (int)scale;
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
