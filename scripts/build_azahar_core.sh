#!/usr/bin/env bash
# 在开发机上把 Azahar(3DS) 的 core 静态库编出来，给 DualPane 的 JNI 用。
# 机器参考：i5-9400 (6 核) / 8GB 内存 / 建议 ≥30GB 空闲磁盘 / Linux 或 WSL2。
# 目标只有一个：libcore.a。Qt、SDL2、OpenGL 全部关掉，先保证能编过、能出帧。

set -euo pipefail

AZAHAR_DIR="${AZAHAR_DIR:-$HOME/azahar}"
BUILD_DIR="${BUILD_DIR:-$AZAHAR_DIR/build-android-core}"
ANDROID_ABI="${ANDROID_ABI:-arm64-v8a}"
ANDROID_PLATFORM="${ANDROID_PLATFORM:-android-24}"
JOBS="${JOBS:-3}"   # 8GB 内存别超过 3，Boost/VideoCore 的 TU 很吃内存
# 开发版开关：ENABLE_DEVELOPER_OPTIONS=ON 时内置密钥 blob，正式构建保持默认 OFF。
DEV_OPT="${ENABLE_DEVELOPER_OPTIONS:-OFF}"
EXTRA_CMAKE_ARGS=()
if [ "$DEV_OPT" = "ON" ]; then
  EXTRA_CMAKE_ARGS+=(-DENABLE_DEVELOPER_OPTIONS=ON)
  echo "== 开发版构建：将内置密钥 blob（ENABLE_DEVELOPER_OPTIONS=ON）"
fi

echo "== 1) 拉依赖（36 个 submodule，首次约 3~5GB）"
cd "$AZAHAR_DIR"
git submodule update --init --depth 1

echo "== 2) 配置（只出 core，关掉 UI / GL）"
NDK="${ANDROID_NDK_HOME:?请设置 ANDROID_NDK_HOME}"
cmake -S . -B "$BUILD_DIR" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$ANDROID_ABI" \
  -DANDROID_PLATFORM="$ANDROID_PLATFORM" \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_CXX_FLAGS="-O1 -g0" \
  -DCMAKE_C_FLAGS="-O1 -g0" \
  -DENABLE_QT=OFF \
  -DENABLE_SDL2=OFF \
  -DENABLE_OPENGL=OFF \
  -DENABLE_VULKAN=OFF \
  -DENABLE_LTO=OFF \
  "${EXTRA_CMAKE_ARGS[@]}"

echo "== 3) 编译（先只编 core 目标）"
cmake --build "$BUILD_DIR" --target core -j "$JOBS"

echo "== 4) 产物"
find "$BUILD_DIR" -name "libcore.a" -o -name "lib*.a" | head -20

cat <<'TIP'

完成后把 libcore.a（以及它依赖的 fmt/dynarmic 等静态库）拷进
app/src/main/cpp/azahar_src 旁边，再补一份 platform_azahar.cpp，
JNI 里加 nativeInit3ds(fd, size)，注册 3ds.top / 3ds.bottom 两个屏幕源。

内存紧张的三个开关（按需再加）：
  -DCMAKE_CXX_FLAGS="-O0 -g0"     最省内存，帧率会更差，先求编过
  -DENABLE_DYNARMIC=OFF           关 JIT（如果 CMake 有这个选项，先 grep 确认）
  ninja -j2                       进一步降并行

OOM 时先看 dmesg | tail，确认是不是 cc1plus 被杀，再降 -j。
TIP
