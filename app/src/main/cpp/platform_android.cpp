// DualPane: melonDS 的 Android 平台层实现（最小可用集）
// 只提供核心跑起来所需的文件、线程、信号量、锁与时间函数；
// 音频输出、存档回写、本地联机先留空，M1 再补。

#include "Platform.h"

#include <cstdarg>
#include <cstdio>
#include <chrono>
#include <thread>
#include <mutex>
#include <semaphore.h>
#include <sys/time.h>
#include <dlfcn.h>
#include <android/log.h>

#include <string>
#include <vector>
#include <fstream>

namespace melonDS
{
namespace Platform
{

struct FileHandle
{
    FILE* f;
    bool textMode;
};

struct Thread
{
    std::thread handle;
};

struct Semaphore
{
    sem_t sem;
};

struct Mutex
{
    std::mutex mtx;
};

static std::string sLocalDir = "/data/local/tmp/dualpane";

static StopReason sStopReason = StopReason::Unknown;

extern "C" void dp_stage_line(const char* line);

static const char* dpStopReasonName(StopReason r)
{
    switch (r)
    {
    case StopReason::External:            return "External";
    case StopReason::PowerOff:            return "PowerOff";
    case StopReason::GBAModeNotSupported: return "GBAModeNotSupported";
    case StopReason::BadExceptionRegion:  return "BadExceptionRegion";
    default:                              return "Unknown";
    }
}

void SignalStop(StopReason reason, void* userdata)
{
    (void)userdata;
    sStopReason = reason;
    // 【0.1.154】内核自己停掉是 NDS 黑屏最可能的成因之一，而且它只在 melon-log.txt
    // 里留一句 "Stopping emulated console"，阶段日志完全看不到。这里直接落阶段日志。
    char line[192];
    snprintf(line, sizeof(line), "signal-stop 内核停止 原因=%s", dpStopReasonName(reason));
    dp_stage_line(line);
}
std::string GetLocalFilePath(const std::string& filename)
{
    if (!filename.empty() && filename[0] == '/') return filename;
    return sLocalDir + "/" + filename;
}

static FileHandle* OpenInternal(const std::string& path, FileMode mode, bool checkExists)
{
    if (checkExists && !FileExists(path)) return nullptr;

    const char* m;
    if (mode & FileMode::Append) m = "a+";
    else if ((mode & FileMode::Read) && (mode & FileMode::Write))
    {
        if (mode & FileMode::Preserve) m = "r+";
        else m = "w+";
    }
    else if (mode & FileMode::Write) m = (mode & FileMode::Preserve) ? "r+" : "w";
    else m = "r";

    FILE* f = fopen(path.c_str(), m);
    if (!f && (mode & FileMode::Write) && (mode & FileMode::NoCreate))
    {
        f = fopen(path.c_str(), "r+");
    }
    if (!f) return nullptr;

    FileHandle* h = new FileHandle{f, (mode & FileMode::Text) != 0};
    return h;
}

FileHandle* OpenFile(const std::string& path, FileMode mode)
{
    return OpenInternal(path, mode, false);
}

FileHandle* OpenLocalFile(const std::string& path, FileMode mode)
{
    return OpenInternal(GetLocalFilePath(path), mode, false);
}

bool FileExists(const std::string& name)
{
    FILE* f = fopen(name.c_str(), "rb");
    if (!f) return false;
    fclose(f);
    return true;
}

bool LocalFileExists(const std::string& name)
{
    return FileExists(GetLocalFilePath(name));
}

bool CheckFileWritable(const std::string& filepath)
{
    FILE* f = fopen(filepath.c_str(), "ab");
    if (!f) return false;
    fclose(f);
    return true;
}

bool CheckLocalFileWritable(const std::string& filepath)
{
    return CheckFileWritable(GetLocalFilePath(filepath));
}

bool CloseFile(FileHandle* file)
{
    if (!file) return false;
    bool ok = fclose(file->f) == 0;
    delete file;
    return ok;
}

bool IsEndOfFile(FileHandle* file)
{
    return feof(file->f) != 0;
}

bool FileReadLine(char* str, int count, FileHandle* file)
{
    return fgets(str, count, file->f) != nullptr;
}

u64 FilePosition(FileHandle* file)
{
    return (u64)ftell(file->f);
}

bool FileSeek(FileHandle* file, s64 offset, FileSeekOrigin origin)
{
    int o = (origin == FileSeekOrigin::Start) ? SEEK_SET
          : (origin == FileSeekOrigin::Current) ? SEEK_CUR : SEEK_END;
    return fseek(file->f, (long)offset, o) == 0;
}

void FileRewind(FileHandle* file)
{
    rewind(file->f);
}

u64 FileRead(void* data, u64 size, u64 count, FileHandle* file)
{
    return fread(data, (size_t)size, (size_t)count, file->f);
}

bool FileFlush(FileHandle* file)
{
    return fflush(file->f) == 0;
}

u64 FileWrite(const void* data, u64 size, u64 count, FileHandle* file)
{
    return fwrite(data, (size_t)size, (size_t)count, file->f);
}

u64 FileWriteFormatted(FileHandle* file, const char* fmt, ...)
{
    va_list args;
    va_start(args, fmt);
    u64 ret = vfprintf(file->f, fmt, args);
    va_end(args);
    return ret;
}

u64 FileLength(FileHandle* file)
{
    long pos = ftell(file->f);
    fseek(file->f, 0, SEEK_END);
    long len = ftell(file->f);
    fseek(file->f, pos, SEEK_SET);
    return len < 0 ? 0 : (u64)len;
}

void Log(LogLevel level, const char* fmt, ...)
{
    va_list args;
    va_start(args, fmt);
    // shader 编译错误的 infoLog 常超过 512，截断就看不到报错行号了
    char buf[2048];
    vsnprintf(buf, sizeof(buf), fmt, args);
    va_end(args);
    const char* tag = level == LogLevel::Error ? "E" : level == LogLevel::Warn ? "W" : "I";
    fprintf(stderr, "[melonDS/%s] %s\n", tag, buf);
    // Android 的 stderr 不进 logcat，之前 GL 初始化失败全程静默。
    // 同时写一份到 logcat，tag 用 melonDS 便于 logcat -s melonDS:* 单独看。
    int prio = level == LogLevel::Error ? ANDROID_LOG_ERROR
             : level == LogLevel::Warn  ? ANDROID_LOG_WARN
                                        : ANDROID_LOG_INFO;
    __android_log_print(prio, "melonDS", "[%s] %s", tag, buf);
    // logcat 在无线调试下会随 adb server 重启丢 buffer，落盘一份供稳定取证
    FILE* lf = fopen("/sdcard/Android/data/io.dualpane.app/files/melon-log.txt", "a");
    if (lf) { fprintf(lf, "[%s] %s\n", tag, buf); fclose(lf); }
}

Thread* Thread_Create(std::function<void()> func)
{
    Thread* t = new Thread{std::thread(std::move(func))};
    return t;
}

void Thread_Free(Thread* thread)
{
    if (!thread) return;
    if (thread->handle.joinable()) thread->handle.detach();
    delete thread;
}

void Thread_Wait(Thread* thread)
{
    if (!thread) return;
    if (thread->handle.joinable()) thread->handle.join();
    delete thread;
}

Semaphore* Semaphore_Create()
{
    Semaphore* s = new Semaphore;
    sem_init(&s->sem, 0, 0);
    return s;
}

void Semaphore_Free(Semaphore* sema)
{
    if (!sema) return;
    sem_destroy(&sema->sem);
    delete sema;
}

void Semaphore_Reset(Semaphore* sema)
{
    while (sem_trywait(&sema->sem) == 0) {}
}

void Semaphore_Wait(Semaphore* sema)
{
    sem_wait(&sema->sem);
}

bool Semaphore_TryWait(Semaphore* sema, int timeout_ms)
{
    if (timeout_ms <= 0) return sem_trywait(&sema->sem) == 0;
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_sec += timeout_ms / 1000;
    ts.tv_nsec += (long)(timeout_ms % 1000) * 1000000L;
    if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
    return sem_timedwait(&sema->sem, &ts) == 0;
}

void Semaphore_Post(Semaphore* sema, int count)
{
    for (int i = 0; i < count; i++) sem_post(&sema->sem);
}

Mutex* Mutex_Create()
{
    return new Mutex;
}

void Mutex_Free(Mutex* mutex)
{
    delete mutex;
}

void Mutex_Lock(Mutex* mutex)
{
    mutex->mtx.lock();
}

void Mutex_Unlock(Mutex* mutex)
{
    mutex->mtx.unlock();
}

bool Mutex_TryLock(Mutex* mutex)
{
    return mutex->mtx.try_lock();
}

void Sleep(u64 usecs)
{
    std::this_thread::sleep_for(std::chrono::microseconds(usecs));
}

u64 GetMSCount()
{
    using namespace std::chrono;
    return (u64)duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

u64 GetUSCount()
{
    using namespace std::chrono;
    return (u64)duration_cast<microseconds>(steady_clock::now().time_since_epoch()).count();
}

// ---- 存档回写：把整份存档缓冲落盘，路径由 JNI 侧在载入 ROM 时给出 ----
static std::string gSavePath;
static std::mutex gSaveMutex;

void DualPaneSetSavePath(const char* path)
{
    std::lock_guard<std::mutex> lock(gSaveMutex);
    gSavePath = path ? path : "";
}

void WriteNDSSave(const u8* savedata, u32 savelen, u32 writeoffset, u32 writelen, void*)
{
    std::lock_guard<std::mutex> lock(gSaveMutex);
    if (gSavePath.empty() || !savedata || savelen == 0) return;

    // writeoffset/writelen 只是增量提示，整份写真更稳（存档一般几百 KB）
    std::ofstream out(gSavePath, std::ios::binary | std::ios::trunc);
    if (!out) return;
    out.write((const char*)savedata, savelen);
    out.flush();
}
void WriteGBASave(const u8*, u32, u32, u32, void*) {}
void WriteFirmware(const Firmware&, u32, u32, void*) {}
void WriteDateTime(int, int, int, int, int, int, void*) {}

void MP_Begin(void*) {}
void MP_End(void*) {}
int MP_SendPacket(u8*, int, u64, void*) { return 0; }
int MP_RecvPacket(u8*, u64*, void*) { return 0; }

}
}

// ---- M0 的最小空壳实现：音频/联机/摄像头/扩展设备全都不接，
// 只要保证内核能链接并跑起来，真机外设留到 M2 之后的阶段。----

namespace melonDS::Platform {

int MP_SendCmd(u8*, int, u64, void*) { return 0; }
int MP_SendReply(u8*, int, u64, u16, void*) { return 0; }
int MP_SendAck(u8*, int, u64, void*) { return 0; }
int MP_RecvHostPacket(u8*, u64*, void*) { return 0; }
u16 MP_RecvReplies(u8*, u64, u16, void*) { return 0; }

int Net_SendPacket(u8*, int, void*) { return 0; }
int Net_RecvPacket(u8*, void*) { return 0; }

void Camera_Start(int, void*) {}
void Camera_Stop(int, void*) {}
void Camera_CaptureFrame(int, u32*, int, int, bool, void*) {}

void Mic_Start(void*) {}
void Mic_Stop(void*) {}
int Mic_ReadInput(s16*, int, void*) { return 0; }

void Addon_RumbleStart(u32, void*) {}
void Addon_RumbleStop(void*) {}
bool Addon_KeyDown(KeyType, void*) { return false; }
float Addon_MotionQuery(MotionQueryType, void*) { return 0.0f; }

// ---- 动态库：ARM64 JIT 会试着加载平台专用的 JIT 后端（可选），
// 找不到就自己编进去的那份，所以这里返回空指针是合法结果。----
struct DynamicLibrary { void* handle; };

DynamicLibrary* DynamicLibrary_Load(const char* lib) {
    if (!lib) return nullptr;
    void* h = dlopen(lib, RTLD_NOW | RTLD_LOCAL);
    if (!h) return nullptr;
    return new DynamicLibrary{h};
}

void DynamicLibrary_Unload(DynamicLibrary* lib) {
    if (!lib) return;
    if (lib->handle) dlclose(lib->handle);
    delete lib;
}

void* DynamicLibrary_LoadFunction(DynamicLibrary* lib, const char* name) {
    if (!lib || !lib->handle || !name) return nullptr;
    return dlsym(lib->handle, name);
}


AACDecoder* AAC_Init() { return nullptr; }
void AAC_DeInit(AACDecoder*) {}
bool AAC_Configure(AACDecoder*, int, int) { return false; }
bool AAC_DecodeFrame(AACDecoder*, const void*, int, void*, int) { return false; }

};
