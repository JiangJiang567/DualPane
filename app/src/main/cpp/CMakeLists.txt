cmake_minimum_required(VERSION 3.18)
project(dualpane CXX C)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(ARCHITECTURE "ARM64")
else()
    set(ARCHITECTURE "")
endif()

# 先把最小可跑配置做出来：软渲染、关 GL、关 JIT、关 GDB stub
# 软渲染 + ARM64 JIT：FF3 这种 3D 重的一定要 JIT，纯解释器只有实机二三成速度
set(ENABLE_JIT ON CACHE BOOL "" FORCE)
# 0.1.92：GL 渲染器移植到 GLES。原来的判断是"桌面 GL 跑不了"，但实测只有三处真的缺：
#   glDrawBuffer（GLES 用 glDrawBuffers）、glReadBuffer（ES3 有）、
#   glColorMaski / glFramebufferTexture（ES 3.2 才有，NDK 的 gl32.h 直接给符号）。
# 所以策略是：请求 ES 3.2 上下文 + 把 GL 头换成 <GLES3/gl32.h> + shader 140→300es，
# 其余 600 多行渲染逻辑一行不动。PlatformOGL.h 预留了 MELONDS_GL_HEADER 钩子，正好用上。
set(ENABLE_OGLRENDERER ON CACHE BOOL "" FORCE)
set(ENABLE_GDBSTUB OFF CACHE BOOL "" FORCE)
set(BUILD_QT_SDL OFF CACHE BOOL "" FORCE)

# melonDS 的 GL 后端只认桌面 GL 头；Android 侧的替换写在 melonds_src/PlatformOGL.h 里
# （__ANDROID__ 分支直接用 <GLES3/gl32.h>）。不在这里用 -D 传，是因为带引号的宏值会被
# 展开成 `#include "<GLES3/gl32.h>"`，尖括号会被当成文件名的一部分。

list(APPEND CMAKE_MODULE_PATH "${CMAKE_CURRENT_SOURCE_DIR}/melonds_cmake")

add_subdirectory(melonds_src)

add_library(dualpane-core STATIC platform_android.cpp)
target_link_libraries(dualpane-core PUBLIC core)

add_library(dualpane SHARED jni_bridge.cpp platform_android.cpp gl_context_nds.cpp)
target_link_libraries(dualpane PRIVATE core log EGL GLESv3)
