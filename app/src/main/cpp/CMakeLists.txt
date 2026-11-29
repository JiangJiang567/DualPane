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
# GL 渲染器：melonDS 的 GPU_OpenGL 是桌面 GL 实现（shader 全是 #version 140，
# 还用了 glFramebufferTexture / glDrawBuffer / glColorMaski / GL_UNSIGNED_SHORT_1_5_5_5_REV
# 等 GLES 里没有的接口），Android 跑不了，必须先在源码层做 GLES 移植。
# 移植前保持 OFF，NDS 侧维持软渲染 256×192。EGL 骨架（gl_context_nds.cpp）已备好，
# 移植完成后只需把这里打开、jni_bridge 里 DP_HAS_GL 分支就会生效。
set(ENABLE_OGLRENDERER OFF CACHE BOOL "" FORCE)
set(ENABLE_GDBSTUB OFF CACHE BOOL "" FORCE)
set(BUILD_QT_SDL OFF CACHE BOOL "" FORCE)

list(APPEND CMAKE_MODULE_PATH "${CMAKE_CURRENT_SOURCE_DIR}/melonds_cmake")

add_subdirectory(melonds_src)

add_library(dualpane-core STATIC platform_android.cpp)
target_link_libraries(dualpane-core PUBLIC core)

add_library(dualpane SHARED jni_bridge.cpp platform_android.cpp gl_context_nds.cpp)
target_link_libraries(dualpane PRIVATE core log EGL GLESv3)
