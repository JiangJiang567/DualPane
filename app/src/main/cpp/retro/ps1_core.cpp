// DualPane 的 libretro 前端（0.1.138 起）。
//
// 为什么自己写一个：NDS/3DS 是各家私有 JNI 接口，每加一个机种就要抄一遍推流、按键、
// 音频。libretro 内核统一走 retro_* 这套 API，前端只需要实现「环境 + 画面 + 声音 + 输入」
// 四个回调，后面接 NES/SNES/GBA/PS1 都是同一份代码 + 换一个 .so。
//
// 本文件只服务一个内核实例（当前只跑 PCSX-ReARMed：PS1 / PS1 CD），Java 侧 Ps1Core 负责驱动：
//   nativeLoad(path, saveDir)  ->  true
//   nativeRun()                ->  跑 1 帧，画面进内部缓冲，声音进环形缓冲
//   nativeCopyFrame(short[])   ->  把 RGB565 画面拷给 Java 的 Bitmap
//   nativeReadAudio(short[], n)->  取 PCM（交错立体声，44100Hz）
//   nativeSetKeys(port, mask)  ->  两个手柄端口各自一把掩码

#include <jni.h>
#include <android/log.h>

#include <atomic>
#include <cstdarg>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "libretro.h"
#include "retro_tools.h"   // 金手指 / 内存扫描 / 冻结（四机型共用）

#define LOG_TAG "DpPs1"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// ---- 内核状态 ----
static bool g_loaded = false;
static bool g_inited = false;
// 【0.1.315】system 与 save 必须分开：
//   system = files/ps1（BIOS scph*.bin 在根上找）
//   save   = files/ps1/saves/<rom>（记忆卡 pcsx-card1.mcd，一游戏一份）
// 之前两者都指 files/ps1，共用一张卡，且见下面 GET_VARIABLE 的说明。
static std::string g_sys_dir;
static std::string g_save_dir;

// 画面（RGB565）
static std::mutex g_video_mu;
static std::vector<uint16_t> g_video;      // 宽*高，稠密
static unsigned g_w = 0, g_h = 0;
static bool g_has_frame = false;

// 声音：内核 44100Hz 交错立体声，前端按帧取
static std::mutex g_audio_mu;
static std::vector<int16_t> g_audio;       // 环形缓冲：交错 L,R
static size_t g_audio_head = 0, g_audio_tail = 0, g_audio_count = 0;
static unsigned g_audio_rate = 44100;

// 输入：port 0 / 1 各一把掩码，位序与 Java 的 InputMapping 一致
static std::atomic<int> g_keys[2] = {{0}, {0}};

// 已跑帧数（界面显示与掉帧判断用）
static std::atomic<int> g_frames{0};

static retro_environment_t env_cb = nullptr;
static retro_video_refresh_t video_cb = nullptr;
static retro_audio_sample_t audio_cb = nullptr;
static retro_audio_sample_batch_t audio_batch_cb = nullptr;
static retro_input_poll_t input_poll_cb = nullptr;
static retro_input_state_t input_state_cb = nullptr;

static enum retro_pixel_format g_pixfmt = RETRO_PIXEL_FORMAT_RGB565;
static struct retro_system_av_info g_av;

// ---- 声音环形缓冲 ----
static const size_t AUDIO_CAP = 44100 * 2 * 2;   // 2 秒，交错立体声

static void audio_push(const int16_t* data, size_t frames) {
    std::lock_guard<std::mutex> lk(g_audio_mu);
    for (size_t i = 0; i < frames * 2; i++) {
        g_audio[g_audio_head] = data[i];
        g_audio_head = (g_audio_head + 1) % AUDIO_CAP;
        if (g_audio_count < AUDIO_CAP) {
            g_audio_count++;
        } else {
            // 满了丢最旧的：宁可断一点，也别让声音越放越晚
            g_audio_tail = (g_audio_tail + 1) % AUDIO_CAP;
        }
    }
}

// ---- libretro 回调 ----
// 内核日志：lambda 不能转成可变参函数指针（clang 直接报错），所以写成普通函数
static void core_log(enum retro_log_level level, const char* fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    int prio = (level == RETRO_LOG_ERROR) ? ANDROID_LOG_ERROR : ANDROID_LOG_DEBUG;
    __android_log_vprint(prio, "DpPs1Core", fmt, ap);
    va_end(ap);
}

static bool environment_cb(unsigned cmd, void* data) {
    switch (cmd) {
        case RETRO_ENVIRONMENT_SET_PIXEL_FORMAT: {
            auto* fmt = static_cast<enum retro_pixel_format*>(data);
            if (fmt && *fmt == RETRO_PIXEL_FORMAT_RGB565) {
                g_pixfmt = *fmt;
                return true;
            }
            return false;
        }
        case RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY: {
            if (!data) return false;
            *static_cast<const char**>(data) = g_sys_dir.c_str();
            return true;
        }
        case RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY: {
            if (!data) return false;
            *static_cast<const char**>(data) = g_save_dir.c_str();
            return true;
        }
        case RETRO_ENVIRONMENT_SET_CONTROLLER_INFO:
        case RETRO_ENVIRONMENT_SET_INPUT_DESCRIPTORS:
        case RETRO_ENVIRONMENT_SET_SUPPORT_ACHIEVEMENTS:
            return true;
        case RETRO_ENVIRONMENT_GET_CAN_DUPE: {
            if (!data) return false;
            *static_cast<bool*>(data) = true;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_LANGUAGE: {
            if (!data) return false;
            *static_cast<unsigned*>(data) = RETRO_LANGUAGE_CHINESE_SIMPLIFIED;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_LOG_INTERFACE: {
            if (!data) return false;
            auto* cb = static_cast<retro_log_callback*>(data);
            cb->log = core_log;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE: {
            auto* var = static_cast<struct retro_variable*>(data);
            if (!var || !var->key) return false;
            // 【0.1.315】记忆卡这两个 key 必须给具体值，不能靠「返回 false 让内核用默认」。
            // PCSX-ReARMed 的 load_memcards()（frontend/libretro.c:4002）在 GET_VARIABLE
            // 失败时走的是 continue，而不是套默认值 —— 后面的 LoadMcd(c, path) 一起被跳过，
            // Config.Mcd1 就停在 init_memcards() 里设的 "none"。内核于是认定槽 1 没插卡，
            // 游戏一查记忆卡就报「记忆卡没准备好」（大航海外传开场必查，所以最容易被抓到）。
            //
            // 为什么不选 "libretro"：那个模式把卡数据放在内核内存里，靠前端实现
            // RETRO_MEMORY_SAVE_RAM 的读写来落盘，本前端没做 → 重启丢档。
            // 为什么不选 "serial"：它要求 CdromId 非空，读不到序列号时内核会退化成
            // NONE，比现在还糟。所以用 "shared"，配合下面按游戏分的 save 目录，
            // 每个游戏自然各拿到一份 pcsx-card1.mcd。
            if (!strcmp(var->key, "pcsx_rearmed_memcard1")) { var->value = "shared"; return true; }
            if (!strcmp(var->key, "pcsx_rearmed_memcard2")) { var->value = "shared"; return true; }
            return false;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE: {
            if (!data) return false;
            *static_cast<bool*>(data) = false;   // 选项没变过
            return true;
        }
        case RETRO_ENVIRONMENT_GET_VFS_INTERFACE:
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS:
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_INTL:
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_V2:
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_V2_INTL:
            // 全部走内核默认值：本前端暂时不暴露内核选项目录
            return false;
        default:
            return false;
    }
}

static void video_refresh_cb(const void* data, unsigned width, unsigned height, size_t pitch) {
    if (!data) return;   // 重复帧
    std::lock_guard<std::mutex> lk(g_video_mu);
    if (width != g_w || height != g_h) {
        g_w = width;
        g_h = height;
        g_video.assign((size_t) width * height, 0);
    }
    const auto* src = static_cast<const uint8_t*>(data);
    uint16_t* dst = g_video.data();
    for (unsigned y = 0; y < height; y++) {
        memcpy(dst + (size_t) y * width, src + (size_t) y * pitch, (size_t) width * 2);
    }
    g_has_frame = true;
}

static void audio_sample_cb(int16_t left, int16_t right) {
    int16_t pair[2] = {left, right};
    audio_push(pair, 1);
}

static size_t audio_batch_cb_(const int16_t* data, size_t frames) {
    audio_push(data, frames);
    return frames;
}

static void input_poll_cb_() {}

// 【0.1.307】PS1 下屏虚拟摇杆：左右各一根轴，存 libretro 约定值（X 右为正、Y 下为正，-32768..32767）。
// 网页/Android 侧送的是 -1..1（右/上为正），nativeSetStick 里换算，这里只管发。
static std::atomic<int> g_stick_x[2] = {{0}, {0}};
static std::atomic<int> g_stick_y[2] = {{0}, {0}};

// 位序与 Java InputMapping 完全一致：A=1 B=2 SELECT=4 START=8 RIGHT=16 LEFT=32 UP=64 DOWN=128
// R=256 L=512 X=1024 Y=2048 L2=4096 R2=8192 L3=16384 R3=32768
static int16_t input_state_cb_(unsigned port, unsigned device, unsigned index, unsigned id) {
    if (port > 1) return 0;

    // 摇杆走单独的 device 类型（PCSX 只在 ANALOGJOY/ANALOGPAD 下才读这两根轴）
    if (device == RETRO_DEVICE_ANALOG) {
        int idx;
        if (index == RETRO_DEVICE_INDEX_ANALOG_LEFT) idx = 0;
        else if (index == RETRO_DEVICE_INDEX_ANALOG_RIGHT) idx = 1;
        else return 0;
        if (id == RETRO_DEVICE_ID_ANALOG_X) return (int16_t) g_stick_x[idx].load(std::memory_order_relaxed);
        if (id == RETRO_DEVICE_ID_ANALOG_Y) return (int16_t) g_stick_y[idx].load(std::memory_order_relaxed);
        return 0;
    }

    if (device != RETRO_DEVICE_JOYPAD) return 0;
    int mask = g_keys[port].load(std::memory_order_relaxed);
    bool pressed = false;
    switch (id) {
        case RETRO_DEVICE_ID_JOYPAD_A:      pressed = (mask & 1) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_B:      pressed = (mask & 2) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_SELECT: pressed = (mask & 4) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_START:  pressed = (mask & 8) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_RIGHT:  pressed = (mask & 16) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_LEFT:   pressed = (mask & 32) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_UP:     pressed = (mask & 64) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_DOWN:   pressed = (mask & 128) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_R:      pressed = (mask & 256) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_L:      pressed = (mask & 512) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_X:      pressed = (mask & 1024) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_Y:      pressed = (mask & 2048) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_L2:     pressed = (mask & (1 << 12)) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_R2:     pressed = (mask & (1 << 13)) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_L3:     pressed = (mask & (1 << 14)) != 0; break;
        case RETRO_DEVICE_ID_JOYPAD_R3:     pressed = (mask & (1 << 15)) != 0; break;
        default: return 0;
    }
    return pressed ? 1 : 0;
}

// ---- 对内接口 ----
static void attach_callbacks() {
    retro_set_environment(environment_cb);
    retro_set_video_refresh(video_refresh_cb);
    retro_set_audio_sample(audio_sample_cb);
    retro_set_audio_sample_batch(audio_batch_cb_);
    retro_set_input_poll(input_poll_cb_);
    retro_set_input_state(input_state_cb_);
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_io_dualpane_app_Ps1Core_nativeLoad(JNIEnv* env, jclass, jstring path, jstring sysDir,
                                        jstring saveDir) {
    const char* cpath = env->GetStringUTFChars(path, nullptr);
    const char* csys = env->GetStringUTFChars(sysDir, nullptr);
    const char* cdir = env->GetStringUTFChars(saveDir, nullptr);
    g_sys_dir = csys ? csys : "";
    g_save_dir = cdir ? cdir : "";
    std::string romPath = cpath ? cpath : "";
    env->ReleaseStringUTFChars(path, cpath);
    env->ReleaseStringUTFChars(sysDir, csys);
    env->ReleaseStringUTFChars(saveDir, cdir);

    if (g_loaded) {
        retro_unload_game();
        g_loaded = false;
    }
    if (!g_inited) {
        attach_callbacks();
        retro_init();
        g_inited = true;
    }
    // 【0.1.307】P1 挂 DualShock（= PSE_ANALOG 的 dualshock 子类，编码与 pcsx 的
    // RETRO_DEVICE_PSE_DUALSHOCK 完全一致：((2+1)<<8)|RETRO_DEVICE_ANALOG）。
    // 为什么必须挂它：PCSX 只在 ANALOGJOY/ANALOGPAD 两种 pad 类型下才读左右摇杆，
    // 且 set_controller_port_device 的 switch 里没有裸 RETRO_DEVICE_ANALOG —— 传错等于直接
    // 把 P1 设成 NONE（手柄全哑）。P2~P4 保持普通手柄。
    retro_set_controller_port_device(0, (unsigned) (((2 + 1) << RETRO_DEVICE_TYPE_SHIFT)
                                                    | RETRO_DEVICE_ANALOG));
    retro_set_controller_port_device(1, RETRO_DEVICE_JOYPAD);
    retro_set_controller_port_device(2, RETRO_DEVICE_JOYPAD);
    retro_set_controller_port_device(3, RETRO_DEVICE_JOYPAD);

    g_keys[0] = 0;
    g_keys[1] = 0;
    g_stick_x[0] = 0; g_stick_y[0] = 0;
    g_stick_x[1] = 0; g_stick_y[1] = 0;
    g_frames = 0;
    {
        std::lock_guard<std::mutex> lk(g_audio_mu);
        g_audio.assign(AUDIO_CAP, 0);
        g_audio_head = g_audio_tail = g_audio_count = 0;
    }

    retro_game_info info;
    memset(&info, 0, sizeof(info));
    info.path = romPath.c_str();
    info.meta = "";
    info.data = nullptr;
    info.size = 0;

    if (!retro_load_game(&info)) {
        LOGE("retro_load_game failed: %s", romPath.c_str());
        return JNI_FALSE;
    }
    retro_get_system_av_info(&g_av);
    g_audio_rate = (unsigned) g_av.timing.sample_rate;
    if (g_audio_rate < 8000 || g_audio_rate > 192000) g_audio_rate = 44100;
    g_loaded = true;
    LOGI("Ps1Core loaded %s  %.3fx%.3f fps  %u Hz", romPath.c_str(),
         g_av.timing.fps, g_av.timing.fps, g_audio_rate);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_io_dualpane_app_Ps1Core_nativeRun(JNIEnv*, jclass) {
    if (!g_loaded) return;
    dp_tools::applyFrozen();   // 冻结值在跑帧前写回：游戏本帧才会用到改后的值
    retro_run();
    g_frames++;
}

JNIEXPORT jint JNICALL
Java_io_dualpane_app_Ps1Core_nativeWidth(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lk(g_video_mu);
    return (jint) g_w;
}

JNIEXPORT jint JNICALL
Java_io_dualpane_app_Ps1Core_nativeHeight(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lk(g_video_mu);
    return (jint) g_h;
}

JNIEXPORT jboolean JNICALL
Java_io_dualpane_app_Ps1Core_nativeCopyFrame(JNIEnv* env, jclass, jshortArray dst) {
    std::lock_guard<std::mutex> lk(g_video_mu);
    if (!g_has_frame || g_video.empty() || dst == nullptr) return JNI_FALSE;
    jsize len = env->GetArrayLength(dst);
    size_t need = (size_t) g_w * g_h;
    if ((size_t) len < need) return JNI_FALSE;
    env->SetShortArrayRegion(dst, 0, (jsize) need, reinterpret_cast<const jshort*>(g_video.data()));
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_io_dualpane_app_Ps1Core_nativeReadAudio(JNIEnv* env, jclass, jshortArray out, jint maxFrames) {
    if (out == nullptr || maxFrames <= 0) return 0;
    std::lock_guard<std::mutex> lk(g_audio_mu);
    size_t want = (size_t) maxFrames * 2;
    if (g_audio_count < want) return 0;   // 不够一块就先别取，避免半块造成咔哒
    jshort tmp[4096];
    size_t take = want > 4096 ? 4096 : want;
    for (size_t i = 0; i < take; i++) {
        tmp[i] = g_audio[g_audio_tail];
        g_audio_tail = (g_audio_tail + 1) % AUDIO_CAP;
    }
    g_audio_count -= take;
    env->SetShortArrayRegion(out, 0, (jsize) take, tmp);
    return (jint) (take / 2);
}

JNIEXPORT void JNICALL
Java_io_dualpane_app_Ps1Core_nativeSetKeys(JNIEnv*, jclass, jint port, jint mask) {
    if (port < 0 || port > 1) return;
    g_keys[port] = mask;
}

/**
 * 【0.1.307】摇杆：x/y 取 -1..1（右/上为正，和网页、主机 StickView 同一套语义）。
 * libretro 那边是 int16 全域 + 「Y 下为正」，所以 Y 要取反；超出 1 的输入直接夹住。
 */
JNIEXPORT void JNICALL
Java_io_dualpane_app_Ps1Core_nativeSetStick(JNIEnv*, jclass, jint idx, jfloat x, jfloat y) {
    if (idx < 0 || idx > 1) return;
    if (x < -1.f) x = -1.f; else if (x > 1.f) x = 1.f;
    if (y < -1.f) y = -1.f; else if (y > 1.f) y = 1.f;
    g_stick_x[idx] = (int) (x * 32767.f);
    g_stick_y[idx] = (int) (-y * 32767.f);
}

JNIEXPORT jint JNICALL
Java_io_dualpane_app_Ps1Core_nativeFrameIndex(JNIEnv*, jclass) {
    return g_frames.load();
}

JNIEXPORT jint JNICALL
Java_io_dualpane_app_Ps1Core_nativeSampleRate(JNIEnv*, jclass) {
    return (jint) g_audio_rate;
}

JNIEXPORT void JNICALL
Java_io_dualpane_app_Ps1Core_nativeReset(JNIEnv*, jclass) {
    if (g_loaded) retro_reset();
}

/** 即时存档：交给内核自己的 retro_serialize，存到文件。 */
JNIEXPORT jboolean JNICALL
Java_io_dualpane_app_Ps1Core_nativeSaveState(JNIEnv* env, jclass, jstring path) {
    if (!g_loaded) return JNI_FALSE;
    size_t size = retro_serialize_size();
    if (!size) return JNI_FALSE;
    std::vector<uint8_t> buf(size);
    if (!retro_serialize(buf.data(), size)) return JNI_FALSE;
    const char* cpath = env->GetStringUTFChars(path, nullptr);
    FILE* f = fopen(cpath, "wb");
    env->ReleaseStringUTFChars(path, cpath);
    if (!f) return JNI_FALSE;
    fwrite(buf.data(), 1, size, f);
    fclose(f);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_io_dualpane_app_Ps1Core_nativeLoadState(JNIEnv* env, jclass, jstring path) {
    if (!g_loaded) return JNI_FALSE;
    const char* cpath = env->GetStringUTFChars(path, nullptr);
    FILE* f = fopen(cpath, "rb");
    env->ReleaseStringUTFChars(path, cpath);
    if (!f) return JNI_FALSE;
    fseek(f, 0, SEEK_END);
    long size = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (size <= 0) { fclose(f); return JNI_FALSE; }
    std::vector<uint8_t> buf((size_t) size);
    size_t got = fread(buf.data(), 1, (size_t) size, f);
    fclose(f);
    if (got != (size_t) size) return JNI_FALSE;
    return retro_unserialize(buf.data(), (size_t) size) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_io_dualpane_app_Ps1Core_nativeRelease(JNIEnv*, jclass) {
    // 换 ROM / 退出时把金手指、候选表、冻结表一起清掉：三样都绑着上一份内容
    dp_tools::cheatReset();
    dp_tools::scanReset();
    dp_tools::setFrozen(nullptr, nullptr, nullptr, 0);
    if (g_loaded) {
        retro_unload_game();
        g_loaded = false;
    }
    if (g_inited) {
        retro_deinit();
        g_inited = false;
    }
}

// 金手指 / 内存读写 / CE 式扫描 / 冻结（签名与 Java 侧 Ps1Core 一一对应）
DP_DECL_RETRO_TOOLS_JNI(Ps1Core)

}  // extern "C"

