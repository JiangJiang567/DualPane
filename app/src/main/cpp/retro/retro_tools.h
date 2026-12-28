// 复古内核共用工具：金手指 / 内存扫描 / 冻结（0.1.317）
//
// 为什么抽成头文件：四个 .so（gba / md / snes / ps1）的封装层除了类名以外完全同构，
// 逻辑分四份写必然会在某一处漏改。这里只放「与机种无关」的部分，机种差异全交给内核
// 自己的 retro_get_memory_data（SYSTEM_RAM 段）和 retro_cheat_set。
//
// 地址语义：一律是 SYSTEM_RAM 段内偏移（0 起）。四个内核的原始地址各不相同
// （PS1 0x80000000 / MD 0xE00000 / SFC 0x7E0000 / GBA 0x02000000），
// 统一成 0 基之后面板上只要说一句「地址是 RAM 段内偏移」就够，不用每机种背一套。
//
// 并发：扫描在 UI 后台线程跑，retro_run 在跑帧线程跑。只锁「候选表 / 冻结表」这两个
// 数据结构，读 RAM 本身不加锁 —— 那是内核正在写的内存，加锁也挡不住撕裂，只会把帧拖慢。
#pragma once

#include <jni.h>

#include <cstdint>
#include <cstring>
#include <mutex>
#include <vector>

#include "libretro.h"

namespace dp_tools {

// ---------------------------------------------------------------------------
// 内存段
// ---------------------------------------------------------------------------

inline uint8_t* ramPtr() {
    return static_cast<uint8_t*>(retro_get_memory_data(RETRO_MEMORY_SYSTEM_RAM));
}

inline size_t ramLen() {
    return retro_get_memory_size(RETRO_MEMORY_SYSTEM_RAM);
}

inline uint32_t loadVal(const uint8_t* p, int width) {
    switch (width) {
        case 1:
            return p[0];
        case 2: {
            uint16_t v;
            memcpy(&v, p, sizeof(v));
            return v;
        }
        default: {
            uint32_t v;
            memcpy(&v, p, sizeof(v));
            return v;
        }
    }
}

inline void storeVal(uint8_t* p, int width, uint32_t v) {
    switch (width) {
        case 1:
            p[0] = (uint8_t) v;
            break;
        case 2: {
            uint16_t s = (uint16_t) v;
            memcpy(p, &s, sizeof(s));
            break;
        }
        default:
            memcpy(p, &v, sizeof(v));
            break;
    }
}

inline int normWidth(int w) {
    return w == 1 ? 1 : w == 2 ? 2 : 4;
}

// ---------------------------------------------------------------------------
// 金手指：先全清再逐条下发
// ---------------------------------------------------------------------------
// 四个内核的 retro_cheat_set 语义并不一致（mGBA 忽略 index/enabled 只累加；Snes9x 累加；
// GenPlusGX 每次调用都 clear_cheats 但列表本身保留、按 地址+值 去重；PCSX 按 index 编辑或新增）。
// 唯一对四家都成立的做法：先 retro_cheat_reset() 清空，再按 0..n-1 递增 index 依次 set，
// 并且只传启用项 —— 禁用就成了「这条不下发」，四家行为一致。

inline void cheatReset() {
    retro_cheat_reset();
}

inline void cheatSet(int index, bool enabled, const char* code) {
    if (code == nullptr || code[0] == '\0') return;
    retro_cheat_set((unsigned) (index < 0 ? 0 : index), enabled, code);
}

// ---------------------------------------------------------------------------
// 内存读写
// ---------------------------------------------------------------------------

inline int memSize() {
    return (int) ramLen();
}

inline int readMem(int addr, int width) {
    uint8_t* p = ramPtr();
    const size_t len = ramLen();
    width = normWidth(width);
    if (p == nullptr || addr < 0 || (size_t) addr + (size_t) width > len) return 0;
    return (int) loadVal(p + addr, width);
}

inline bool writeMem(int addr, int width, uint32_t value) {
    uint8_t* p = ramPtr();
    const size_t len = ramLen();
    width = normWidth(width);
    if (p == nullptr || addr < 0 || (size_t) addr + (size_t) width > len) return false;
    storeVal(p + addr, width, value);
    return true;
}

// ---------------------------------------------------------------------------
// CE 式扫描
// ---------------------------------------------------------------------------

struct Snap {
    std::vector<uint8_t> data;
};

struct ScanState {
    bool ready = false;
    bool hasSnap = false;
    int width = 2;
    std::size_t snapLen = 0;
    std::vector<uint32_t> addrs;   ///< 候选地址（0 基）
    std::vector<uint32_t> prev;    ///< 上一轮的值，与 addrs 平行
    Snap snap;                     ///< 未知初值首扫的快照
};

inline std::mutex& scanMu() {
    static std::mutex m;
    return m;
}

inline ScanState& scan() {
    static ScanState s;
    return s;
}

/// 候选上限：2M 条 ≈ 16MB（地址+值各 4 字节）。再多也没人翻得动，直接截断。
constexpr std::size_t kScanMax = 2000000;

inline void scanResetLocked() {
    ScanState& s = scan();
    s = ScanState{};
}

inline bool opMatch(uint32_t cur, uint32_t prev, int op) {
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

inline int scanFirstExact(uint32_t value, int width) {
    std::lock_guard<std::mutex> lk(scanMu());
    ScanState& s = scan();
    scanResetLocked();
    s.width = normWidth(width);
    s.ready = true;
    const uint8_t* p = ramPtr();
    const size_t len = ramLen();
    if (p == nullptr) return 0;
    for (size_t off = 0; off + (size_t) s.width <= len; off += (size_t) s.width) {
        if (loadVal(p + off, s.width) != value) continue;
        s.addrs.push_back((uint32_t) off);
        s.prev.push_back(value);
        if (s.addrs.size() >= kScanMax) break;
    }
    return (int) s.addrs.size();
}

inline int scanNextExact(uint32_t value) {
    std::lock_guard<std::mutex> lk(scanMu());
    ScanState& s = scan();
    if (!s.ready) return 0;
    const uint8_t* p = ramPtr();
    const size_t len = ramLen();
    if (p == nullptr) return 0;
    std::vector<uint32_t> outAddr, outPrev;
    outAddr.reserve(s.addrs.size());
    outPrev.reserve(s.addrs.size());
    for (size_t i = 0; i < s.addrs.size(); i++) {
        const uint32_t a = s.addrs[i];
        if ((size_t) a + (size_t) s.width > len) continue;
        const uint32_t cur = loadVal(p + a, s.width);
        if (cur != value) continue;
        outAddr.push_back(a);
        outPrev.push_back(cur);
    }
    s.addrs.swap(outAddr);
    s.prev.swap(outPrev);
    s.hasSnap = false;
    s.snap.data.clear();
    s.snap.data.shrink_to_fit();
    return (int) s.addrs.size();
}

/// 未知初值首扫：只做全量快照，候选留到第一次过滤时生成。
inline int scanFirstUnknown(int width) {
    std::lock_guard<std::mutex> lk(scanMu());
    ScanState& s = scan();
    scanResetLocked();
    s.width = normWidth(width);
    s.ready = true;
    const uint8_t* p = ramPtr();
    const size_t len = ramLen();
    if (p == nullptr) return -1;
    // 超过 160MB 不做：手机内存扛不住这份快照
    if (len > (size_t) 160 * 1024 * 1024) return -2;
    s.snap.data.assign(p, p + len);
    s.hasSnap = true;
    s.snapLen = len;
    return (int) (len / (size_t) s.width);
}

inline int scanFilter(int op) {
    std::lock_guard<std::mutex> lk(scanMu());
    ScanState& s = scan();
    if (!s.ready) return 0;
    const uint8_t* p = ramPtr();
    const size_t len = ramLen();
    if (p == nullptr) return 0;
    std::vector<uint32_t> outAddr, outPrev;

    if (s.hasSnap) {
        // 第一次过滤：快照值就是「上一轮的值」
        const size_t snapLen = s.snap.data.size();
        for (size_t off = 0; off + (size_t) s.width <= snapLen; off += (size_t) s.width) {
            if (off + (size_t) s.width > len) break;
            const uint32_t cur = loadVal(p + off, s.width);
            const uint32_t old = loadVal(s.snap.data.data() + off, s.width);
            if (!opMatch(cur, old, op)) continue;
            outAddr.push_back((uint32_t) off);
            outPrev.push_back(cur);
            if (outAddr.size() >= kScanMax) break;
        }
        s.hasSnap = false;
        s.snap.data.clear();
        s.snap.data.shrink_to_fit();
        s.snapLen = 0;
    } else {
        outAddr.reserve(s.addrs.size());
        outPrev.reserve(s.addrs.size());
        for (size_t i = 0; i < s.addrs.size(); i++) {
            const uint32_t a = s.addrs[i];
            if ((size_t) a + (size_t) s.width > len) continue;
            const uint32_t cur = loadVal(p + a, s.width);
            if (!opMatch(cur, s.prev[i], op)) continue;
            outAddr.push_back(a);
            outPrev.push_back(cur);
        }
    }
    s.addrs.swap(outAddr);
    s.prev.swap(outPrev);
    return (int) s.addrs.size();
}

inline int scanCount() {
    std::lock_guard<std::mutex> lk(scanMu());
    return (int) scan().addrs.size();
}

inline int scanResults(int* out, int count, int offset, int limit) {
    std::lock_guard<std::mutex> lk(scanMu());
    ScanState& s = scan();
    const int total = (int) s.addrs.size();
    if (out == nullptr || count <= 0 || offset < 0 || offset >= total || limit <= 0) return 0;
    int n = total - offset;
    if (n > limit) n = limit;
    if (n > count) n = count;
    for (int i = 0; i < n; i++) out[i] = (int) s.addrs[(size_t) (offset + i)];
    return n;
}

inline void scanReset() {
    std::lock_guard<std::mutex> lk(scanMu());
    scanResetLocked();
}

// ---------------------------------------------------------------------------
// 冻结：每帧回写
// ---------------------------------------------------------------------------
// 游戏每帧重算 HP/坐标这类派生值，只在列表里改一次会被下一帧覆盖；
// 每帧（retro_run 之前）把冻结值写回去，才是 CE 的「锁定」。
// 写之前而不是之后：写之后游戏本帧已经用旧值算完，视觉上要等下一帧才生效。

struct FrozenEntry {
    uint32_t addr;
    uint32_t value;
    uint8_t width;
};

inline std::mutex& frozenMu() {
    static std::mutex m;
    return m;
}

inline std::vector<FrozenEntry>& frozen() {
    static std::vector<FrozenEntry> v;
    return v;
}

inline void setFrozen(const int* addrs, const int* values, const int* widths, int n) {
    std::lock_guard<std::mutex> lk(frozenMu());
    std::vector<FrozenEntry>& v = frozen();
    v.clear();
    if (addrs == nullptr || values == nullptr || widths == nullptr || n <= 0) return;
    v.reserve((size_t) n);
    for (int i = 0; i < n; i++) {
        v.push_back({(uint32_t) addrs[i], (uint32_t) values[i],
                     (uint8_t) normWidth(widths[i])});
    }
}

/// 跑帧前调用。开销 = 冻结条数（上限 64）次小写入，可以忽略。
inline void applyFrozen() {
    std::lock_guard<std::mutex> lk(frozenMu());
    std::vector<FrozenEntry>& v = frozen();
    if (v.empty()) return;
    uint8_t* p = ramPtr();
    const size_t len = ramLen();
    if (p == nullptr) return;
    for (const auto& f : v) {
        if ((size_t) f.addr + (size_t) f.width > len) continue;
        storeVal(p + f.addr, f.width, f.value);
    }
}

}  // namespace dp_tools

// ---------------------------------------------------------------------------
// JNI 导出宏：四个 .so 的封装层共用
// ---------------------------------------------------------------------------
// 每个 Core 类固定对应一个 .so，JNI 符号名必须带类名，所以四份 wrapper 省不掉；
// 用宏展开保证四份签名与行为逐字一致。

#define DP_DECL_RETRO_TOOLS_JNI(cls)                                                    \
extern "C" JNIEXPORT void JNICALL                                                       \
Java_io_dualpane_app_##cls##_nativeCheatReset(JNIEnv*, jclass) {                         \
    dp_tools::cheatReset();                                                             \
}                                                                                       \
extern "C" JNIEXPORT void JNICALL                                                       \
Java_io_dualpane_app_##cls##_nativeCheatSet(JNIEnv* env, jclass, jint index,             \
                                            jboolean enabled, jstring code) {            \
    const char* c = code ? env->GetStringUTFChars(code, nullptr) : nullptr;               \
    dp_tools::cheatSet((int) index, enabled == JNI_TRUE, c);                             \
    if (c) env->ReleaseStringUTFChars(code, c);                                          \
}                                                                                       \
extern "C" JNIEXPORT jint JNICALL                                                       \
Java_io_dualpane_app_##cls##_nativeMemSize(JNIEnv*, jclass) {                            \
    return dp_tools::memSize();                                                         \
}                                                                                       \
extern "C" JNIEXPORT jint JNICALL                                                       \
Java_io_dualpane_app_##cls##_nativeReadMem(JNIEnv*, jclass, jint addr, jint width) {     \
    return dp_tools::readMem((int) addr, (int) width);                                  \
}                                                                                       \
extern "C" JNIEXPORT jboolean JNICALL                                                   \
Java_io_dualpane_app_##cls##_nativeWriteMem(JNIEnv*, jclass, jint addr, jint width,      \
                                            jint value) {                               \
    return dp_tools::writeMem((int) addr, (int) width, (uint32_t) value)                \
           ? JNI_TRUE : JNI_FALSE;                                                      \
}                                                                                       \
extern "C" JNIEXPORT jint JNICALL                                                       \
Java_io_dualpane_app_##cls##_nativeScanFirstExact(JNIEnv*, jclass, jint value,           \
                                                  jint width) {                         \
    return dp_tools::scanFirstExact((uint32_t) value, (int) width);                     \
}                                                                                       \
extern "C" JNIEXPORT jint JNICALL                                                       \
Java_io_dualpane_app_##cls##_nativeScanNextExact(JNIEnv*, jclass, jint value) {          \
    return dp_tools::scanNextExact((uint32_t) value);                                   \
}                                                                                       \
extern "C" JNIEXPORT jint JNICALL                                                       \
Java_io_dualpane_app_##cls##_nativeScanFirstUnknown(JNIEnv*, jclass, jint width) {       \
    return dp_tools::scanFirstUnknown((int) width);                                     \
}                                                                                       \
extern "C" JNIEXPORT jint JNICALL                                                       \
Java_io_dualpane_app_##cls##_nativeScanFilter(JNIEnv*, jclass, jint op) {                \
    return dp_tools::scanFilter((int) op);                                              \
}                                                                                       \
extern "C" JNIEXPORT jint JNICALL                                                       \
Java_io_dualpane_app_##cls##_nativeScanCount(JNIEnv*, jclass) {                          \
    return dp_tools::scanCount();                                                       \
}                                                                                       \
extern "C" JNIEXPORT jintArray JNICALL                                                  \
Java_io_dualpane_app_##cls##_nativeScanResults(JNIEnv* env, jclass, jint offset,         \
                                               jint limit) {                            \
    const jint total = dp_tools::scanCount();                                           \
    if (offset < 0 || limit <= 0 || offset >= total) return env->NewIntArray(0);         \
    const jint n = (limit < total - offset) ? limit : (total - offset);                  \
    jintArray out = env->NewIntArray(n);                                                \
    if (!out) return nullptr;                                                           \
    jint buf[256];                                                                      \
    jint got = 0;                                                                       \
    while (got < n) {                                                                   \
        const jint chunk = (n - got) > 256 ? 256 : (n - got);                            \
        const jint g = dp_tools::scanResults(buf, chunk, offset + got, chunk);            \
        if (g <= 0) break;                                                              \
        env->SetIntArrayRegion(out, got, g, buf);                                        \
        got += g;                                                                       \
    }                                                                                   \
    return out;                                                                         \
}                                                                                       \
extern "C" JNIEXPORT void JNICALL                                                       \
Java_io_dualpane_app_##cls##_nativeScanReset(JNIEnv*, jclass) {                          \
    dp_tools::scanReset();                                                              \
}                                                                                       \
extern "C" JNIEXPORT void JNICALL                                                       \
Java_io_dualpane_app_##cls##_nativeSetFrozen(JNIEnv* env, jclass, jintArray jAddrs,      \
                                             jintArray jValues, jintArray jWidths) {     \
    if (!jAddrs || !jValues || !jWidths) {                                              \
        dp_tools::setFrozen(nullptr, nullptr, nullptr, 0);                              \
        return;                                                                         \
    }                                                                                   \
    const jsize n = env->GetArrayLength(jAddrs);                                        \
    if (n <= 0) {                                                                       \
        dp_tools::setFrozen(nullptr, nullptr, nullptr, 0);                              \
        return;                                                                         \
    }                                                                                   \
    jint* a = env->GetIntArrayElements(jAddrs, nullptr);                                 \
    jint* v = env->GetIntArrayElements(jValues, nullptr);                                \
    jint* w = env->GetIntArrayElements(jWidths, nullptr);                                \
    if (a && v && w) {                                                                  \
        const jsize nv = env->GetArrayLength(jValues);                                  \
        const jsize nw = env->GetArrayLength(jWidths);                                  \
        const jsize m = n < nv ? (n < nw ? n : nw) : (nv < nw ? nv : nw);               \
        dp_tools::setFrozen(a, v, w, (int) m);                                          \
    }                                                                                   \
    if (a) env->ReleaseIntArrayElements(jAddrs, a, JNI_ABORT);                          \
    if (v) env->ReleaseIntArrayElements(jValues, v, JNI_ABORT);                         \
    if (w) env->ReleaseIntArrayElements(jWidths, w, JNI_ABORT);                          \
}
