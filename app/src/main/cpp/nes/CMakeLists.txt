cmake_minimum_required(VERSION 3.18)
project(dualpane_nes C CXX)

# FCEUmm 内核源码目录（libretro 版）
set(FCE "E:/Refs/fceumm/src" CACHE PATH "fceumm source dir")
set(LRC "${FCE}/drivers/libretro/libretro-common")

set(FCE_SOURCES
        ${FCE}/drivers/libretro/libretro.c
        ${FCE}/drivers/libretro/libretro_dipswitch.c
        ${FCE}/cart.c
        ${FCE}/cheat.c
        ${FCE}/crc32.c
        ${FCE}/fceu-endian.c
        ${FCE}/fceu-memory.c
        ${FCE}/fceu.c
        ${FCE}/fds.c
        ${FCE}/fds_apu.c
        ${FCE}/file.c
        ${FCE}/filter.c
        ${FCE}/general.c
        ${FCE}/ines.c
        ${FCE}/input.c
        ${FCE}/md5.c
        ${FCE}/nsf.c
        ${FCE}/palette.c
        ${FCE}/ppu.c
        ${FCE}/sound.c
        ${FCE}/state.c
        ${FCE}/unif.c
        ${FCE}/video.c
        ${FCE}/vsuni.c
        ${FCE}/x6502.c
        ${LRC}/compat/compat_posix_string.c
        ${LRC}/compat/compat_snprintf.c
        ${LRC}/compat/compat_strcasestr.c
        ${LRC}/compat/compat_strl.c
        ${LRC}/compat/fopen_utf8.c
        ${LRC}/encodings/encoding_utf.c
        ${LRC}/file/file_path.c
        ${LRC}/file/file_path_io.c
        ${LRC}/streams/file_stream.c
        ${LRC}/streams/file_stream_transforms.c
        ${LRC}/string/stdstring.c
        ${LRC}/time/rtime.c
        ${LRC}/vfs/vfs_implementation.c
)

file(GLOB FCE_BOARDS "${FCE}/boards/*.c")
file(GLOB FCE_INPUT "${FCE}/input/*.c")

add_library(dualpane_nes SHARED
        ${FCE_SOURCES}
        ${FCE_BOARDS}
        ${FCE_INPUT}
        frontend.cpp)

target_include_directories(dualpane_nes PRIVATE
        ${FCE}
        ${FCE}/drivers/libretro
        ${FCE}/input
        ${FCE}/boards
        ${LRC}/include)

# FRONTEND_SUPPORTS_RGB565：内核直接吐 RGB565，Android Bitmap 也用 RGB_565，省一次转换
target_compile_definitions(dualpane_nes PRIVATE
        __LIBRETRO__
        PATH_MAX=1024
        FCEU_VERSION_NUMERIC=9900
        FRONTEND_SUPPORTS_RGB565)

target_compile_options(dualpane_nes PRIVATE -O2 -fno-strict-aliasing -Wno-unused-parameter)
set_target_properties(dualpane_nes PROPERTIES CXX_STANDARD 11)
target_link_libraries(dualpane_nes log m)
