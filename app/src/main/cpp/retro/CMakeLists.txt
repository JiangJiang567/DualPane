cmake_minimum_required(VERSION 3.18)
project(dualpane_retro C CXX)

# 0.1.230：复古机种「主机 native」路线。
# 前端与 NES 完全同构（libretro 四回调），只是换一个内核 .so：
#   libdualpane_gba.so   <- mGBA 静态库（预先用 NDK 构建，见 mgba_libretro.a）
#   libdualpane_snes.so  <- Snes9x 源码直编

set(MGBA_ROOT "E:/Refs/cores/mgba" CACHE PATH "mgba source dir")
set(MGBA_LIB  "E:/Refs/cores/build-mgba-android/mgba_libretro.a" CACHE FILEPATH "mgba static lib")
set(SNES_ROOT "E:/Refs/cores/snes9x" CACHE PATH "snes9x source dir")
set(SNES_LRC  "${SNES_ROOT}/libretro/libretro-common")

# ---------- GBA：mGBA ----------
add_library(dualpane_gba SHARED gba_core.cpp)

add_library(mgba_static STATIC IMPORTED)
set_target_properties(mgba_static PROPERTIES IMPORTED_LOCATION "${MGBA_LIB}")

target_include_directories(dualpane_gba PRIVATE
        ${MGBA_ROOT}/src/platform/libretro
        ${MGBA_ROOT}/include)
target_link_libraries(dualpane_gba mgba_static log m z)
target_compile_options(dualpane_gba PRIVATE -O2 -Wno-unused-parameter)
set_target_properties(dualpane_gba PROPERTIES CXX_STANDARD 11)

# ---------- SFC：Snes9x ----------
set(SNES_C
        ${SNES_ROOT}/c4emu.c
        ${SNES_ROOT}/msu1.c
        ${SNES_ROOT}/zipfile.c
        ${SNES_ROOT}/srtc.c
        ${SNES_ROOT}/obc1.c
        ${SNES_ROOT}/bsflash.c
        ${SNES_ROOT}/tile.c
        ${SNES_ROOT}/bsx.c
        ${SNES_ROOT}/spc7110.c
        ${SNES_ROOT}/fxemu.c
        ${SNES_ROOT}/sdd1.c
        ${SNES_ROOT}/seta.c
        ${SNES_ROOT}/sa1hw.c
        ${SNES_ROOT}/dsp.c
        ${SNES_ROOT}/filter/snes_ntsc.c
        ${SNES_LRC}/compat/compat_posix_string.c
        ${SNES_LRC}/compat/compat_strcasestr.c
        ${SNES_LRC}/compat/compat_snprintf.c
        ${SNES_LRC}/compat/compat_strl.c
        ${SNES_LRC}/compat/fopen_utf8.c
        ${SNES_LRC}/encodings/encoding_utf.c
        ${SNES_LRC}/encodings/encoding_crc32.c
        ${SNES_LRC}/encodings/encoding_deflate.c
        ${SNES_LRC}/features/features_cpu.c
        ${SNES_LRC}/file/file_path.c
        ${SNES_LRC}/file/file_path_io.c
        ${SNES_LRC}/streams/file_stream.c
        ${SNES_LRC}/streams/file_stream_transforms.c
        ${SNES_LRC}/string/rstrtod.c
        ${SNES_LRC}/string/stdstring.c
        ${SNES_LRC}/time/rtime.c
        ${SNES_LRC}/vfs/vfs_implementation.c
        ${SNES_LRC}/vfs/vfs_hybrid.c
        ${SNES_LRC}/file/retro_dirent.c
)

set(SNES_CXX
        ${SNES_ROOT}/apu/apu.cpp
        ${SNES_ROOT}/apu/bapu/dsp/sdsp.cpp
        ${SNES_ROOT}/apu/bapu/smp/smp.cpp
        ${SNES_ROOT}/apu/bapu/smp/smp_state.cpp
        ${SNES_ROOT}/cheats2.cpp
        ${SNES_ROOT}/clip.cpp
        ${SNES_ROOT}/controls.cpp
        ${SNES_ROOT}/cpu.cpp
        ${SNES_ROOT}/cpuexec.cpp
        ${SNES_ROOT}/cpuops.cpp
        ${SNES_ROOT}/crosshairs.cpp
        ${SNES_ROOT}/dma.cpp
        ${SNES_ROOT}/gfx.cpp
        ${SNES_ROOT}/globals.cpp
        ${SNES_ROOT}/loadzip.cpp
        ${SNES_ROOT}/memmap.cpp
        ${SNES_ROOT}/ppu.cpp
        ${SNES_ROOT}/sa1.cpp
        ${SNES_ROOT}/sa1cpu.cpp
        ${SNES_ROOT}/snapshot.cpp
        ${SNES_ROOT}/sha256.cpp
        ${SNES_ROOT}/bml.cpp
        ${SNES_ROOT}/fscompat.cpp
        ${SNES_ROOT}/libretro/libretro.cpp
)

add_library(dualpane_snes SHARED ${SNES_C} ${SNES_CXX} snes_core.cpp)

target_include_directories(dualpane_snes PRIVATE
        ${SNES_ROOT}/libretro
        ${SNES_LRC}/include
        ${SNES_ROOT}
        ${SNES_ROOT}/apu
        ${SNES_ROOT}/apu/bapu)

target_compile_definitions(dualpane_snes PRIVATE
        __LIBRETRO__
        ANDROID
        SKIP_STDIO_REDEFINES
        FRONTEND_SUPPORTS_RGB565
        PATH_MAX=1024)
target_compile_options(dualpane_snes PRIVATE -O2 -fno-strict-aliasing -Wno-unused-parameter)
set_target_properties(dualpane_snes PROPERTIES CXX_STANDARD 11)
target_link_libraries(dualpane_snes log m)
