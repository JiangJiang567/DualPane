// DualPane: NDS 侧 EGL 离屏上下文实现（见 gl_context_nds.h 的说明）

#include "gl_context_nds.h"

#include <EGL/egl.h>
#include <GLES3/gl3.h>

#include <cstdio>
#include <mutex>

namespace dualpane_nds
{

static EGLDisplay s_display = EGL_NO_DISPLAY;
static EGLSurface s_surface = EGL_NO_SURFACE;
static EGLContext s_context = EGL_NO_CONTEXT;
static std::mutex s_lock;

// 只是给 GL 一个可绑定的表面，实际渲染都进 FBO，这个尺寸不影响画质
static const int kPbufferW = 1024;
static const int kPbufferH = 512;

bool HasGL()
{
    std::lock_guard<std::mutex> lock(s_lock);
    return s_context != EGL_NO_CONTEXT;
}

bool InitGL()
{
    std::lock_guard<std::mutex> lock(s_lock);
    if (s_context != EGL_NO_CONTEXT) return true;

    s_display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (s_display == EGL_NO_DISPLAY) return false;

    EGLint major = 0, minor = 0;
    if (!eglInitialize(s_display, &major, &minor)) {
        s_display = EGL_NO_DISPLAY;
        return false;
    }

    if (!eglBindAPI(EGL_OPENGL_ES_API)) return false;

    const EGLint cfg_attr[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_DEPTH_SIZE, 24,
        EGL_STENCIL_SIZE, 8,
        EGL_NONE,
    };
    EGLConfig config = nullptr;
    EGLint num = 0;
    if (!eglChooseConfig(s_display, cfg_attr, &config, 1, &num) || num <= 0) {
        return false;
    }

    const EGLint surf_attr[] = {
        EGL_WIDTH, kPbufferW,
        EGL_HEIGHT, kPbufferH,
        EGL_NONE,
    };
    s_surface = eglCreatePbufferSurface(s_display, config, surf_attr);
    if (s_surface == EGL_NO_SURFACE) return false;

    const EGLint ctx_attr[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    s_context = eglCreateContext(s_display, config, EGL_NO_CONTEXT, ctx_attr);
    if (s_context == EGL_NO_CONTEXT) {
        // 拿不到 ES3 就别勉强：melonDS 的 GL 渲染器要纹理数组，ES2 跑不了
        return false;
    }

    return eglMakeCurrent(s_display, s_surface, s_surface, s_context);
}

void MakeCurrent()
{
    std::lock_guard<std::mutex> lock(s_lock);
    if (s_context == EGL_NO_CONTEXT) return;
    eglMakeCurrent(s_display, s_surface, s_surface, s_context);
}

void ReleaseGL()
{
    std::lock_guard<std::mutex> lock(s_lock);
    if (s_display == EGL_NO_DISPLAY) return;

    eglMakeCurrent(s_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (s_context != EGL_NO_CONTEXT) {
        eglDestroyContext(s_display, s_context);
        s_context = EGL_NO_CONTEXT;
    }
    if (s_surface != EGL_NO_SURFACE) {
        eglDestroySurface(s_display, s_surface);
        s_surface = EGL_NO_SURFACE;
    }
    eglTerminate(s_display);
    s_display = EGL_NO_DISPLAY;
}

} // namespace dualpane_nds
