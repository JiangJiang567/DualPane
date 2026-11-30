// DualPane: NDS 侧 EGL 离屏上下文实现（见 gl_context_nds.h 的说明）

#include "gl_context_nds.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl32.h>

#include <cstdio>
#include <mutex>

namespace dualpane_nds
{

static EGLDisplay s_display = EGL_NO_DISPLAY;
static EGLSurface s_surface = EGL_NO_SURFACE;
static EGLContext s_context = EGL_NO_CONTEXT;
static EGLConfig s_config = nullptr;
static EGLint s_ctxMajor = 3, s_ctxMinor = 2;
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

    // 0.1.92：melonDS 的 GL 后端用到 glColorMaski / glFramebufferTexture，
    // 这两个是 GLES 3.2 才进核心（之前只有 EXT_draw_buffers_indexed / EXT_geometry_shader）。
    // 所以优先要 3.2，拿不到再退 3.0——退回去时下面会验版本，验不过就当没有 GL 用软渲染，
    // 否则会在 glColorMaski 上空指针崩溃。
    const EGLint ctx32[] = {
        EGL_CONTEXT_MAJOR_VERSION, 3,
        EGL_CONTEXT_MINOR_VERSION, 2,
        EGL_NONE,
    };
    s_context = eglCreateContext(s_display, config, EGL_NO_CONTEXT, ctx32);
    if (s_context == EGL_NO_CONTEXT) {
        const EGLint ctx30[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        s_context = eglCreateContext(s_display, config, EGL_NO_CONTEXT, ctx30);
        s_ctxMajor = 3; s_ctxMinor = 0;
    }
    if (s_context == EGL_NO_CONTEXT) {
        // 拿不到 ES3 就别勉强：melonDS 的 GL 渲染器要纹理数组，ES2 跑不了
        return false;
    }
    s_config = config;

    if (!eglMakeCurrent(s_display, s_surface, s_surface, s_context)) return false;

    // 版本复核：驱动可能把 3.2 请求降级成 3.0
    const char* ver = reinterpret_cast<const char*>(glGetString(GL_VERSION));
    int vmaj = 0, vmin = 0;
    if (ver) std::sscanf(ver, "OpenGL ES %d.%d", &vmaj, &vmin);
    if (vmaj < 3 || (vmaj == 3 && vmin < 2)) {
        std::fprintf(stderr, "[DP] GLES 版本不足 3.2（%s），GL 渲染器不可用\n", ver ? ver : "?");
        eglMakeCurrent(s_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroyContext(s_display, s_context);
        s_context = EGL_NO_CONTEXT;
        return false;
    }
    std::fprintf(stderr, "[DP] GLES 上下文就绪：%s\n", ver);
    return true;
}

bool MakeCurrent()
{
    std::lock_guard<std::mutex> lock(s_lock);
    if (s_context == EGL_NO_CONTEXT) return false;

    // 主上下文先在原线程试绑（同一线程命中就直接返回，零开销）。
    if (eglMakeCurrent(s_display, s_surface, s_surface, s_context) == EGL_TRUE) return true;

    // emu-clock 线程上跨线程绑主上下文会失败（部分驱动禁止上下文迁移）。
    // 给本线程建一个共享上下文：纹理对象在 share group 内可见，抓帧照常读 FPOutputTex。
    struct ThreadCtx {
        EGLContext ctx = EGL_NO_CONTEXT;
        EGLSurface surf = EGL_NO_SURFACE;
        ~ThreadCtx() {
            if (ctx != EGL_NO_CONTEXT) {
                eglMakeCurrent(s_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
                eglDestroyContext(s_display, ctx);
            }
            if (surf != EGL_NO_SURFACE) eglDestroySurface(s_display, surf);
        }
    };
    static thread_local ThreadCtx tc;
    if (tc.ctx == EGL_NO_CONTEXT) {
        const EGLint attr[] = {
            EGL_CONTEXT_MAJOR_VERSION, s_ctxMajor,
            EGL_CONTEXT_MINOR_VERSION, s_ctxMinor,
            EGL_NONE,
        };
        tc.ctx = eglCreateContext(s_display, s_config, s_context, attr);
        tc.surf = eglCreatePbufferSurface(s_display, s_config, nullptr);
        if (tc.ctx == EGL_NO_CONTEXT || tc.surf == EGL_NO_SURFACE) {
            std::fprintf(stderr, "[DP] 线程共享 EGL 上下文创建失败\n");
            return false;
        }
    }
    if (eglMakeCurrent(s_display, tc.surf, tc.surf, tc.ctx) != EGL_TRUE) {
        std::fprintf(stderr, "[DP] 线程共享 EGL 绑定失败 err=0x%X\n", (unsigned)eglGetError());
        return false;
    }
    return true;
}

void UnbindCurrent()
{
    std::lock_guard<std::mutex> lock(s_lock);
    if (s_display != EGL_NO_DISPLAY)
        eglMakeCurrent(s_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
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
