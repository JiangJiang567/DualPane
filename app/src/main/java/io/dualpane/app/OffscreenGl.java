package io.dualpane.app;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;

/**
 * 离屏 EGL（EGL14 + pbuffer），用来在**普通工作线程**上获得一个 GLES3 上下文。
 *
 * 为什么需要它：原来画质实验室是把基准塞进 GLSurfaceView 的 onDrawFrame 里跑的，
 * 只能靠 requestRender() 触发。一旦渲染回调没来（视图暂停 / surface 重建 / GL 线程
 * 没有真正绘制），基准就永远不会执行，界面卡在「跑分中…」且没有任何提示。
 * 换成自己创建上下文后，基准执行与任何 View 的生命周期都无关。
 *
 * 用法（必须在同一个线程里 create → 跑 GL → release）：
 *   OffscreenGl gl = new OffscreenGl();
 *   if (!gl.init()) { 用 gl.error 报错 }
 *   ... GLES30 调用 ...
 *   gl.release();
 */
final class OffscreenGl {
    /** GLES3 上下文位（EGLExt.EGL_OPENGL_ES3_BIT_KHR） */
    private static final int EGL_OPENGL_ES3_BIT = 0x40;

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface surface = EGL14.EGL_NO_SURFACE;

    /** init() 失败时的可读原因，直接展示给用户 */
    String error = "";

    boolean init() {
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == EGL14.EGL_NO_DISPLAY || display == null) {
                error = "eglGetDisplay 失败";
                return false;
            }
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) {
                error = "eglInitialize 失败 (0x" + Integer.toHexString(EGL14.eglGetError()) + ")";
                display = EGL14.EGL_NO_DISPLAY;
                return false;
            }

            EGLConfig cfg = chooseConfig();
            if (cfg == null) {
                error = "找不到可用的 ES3 pbuffer config";
                return false;
            }

            int[] ctxAttrs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE};
            context = EGL14.eglCreateContext(display, cfg, EGL14.EGL_NO_CONTEXT, ctxAttrs, 0);
            if (context == null || context == EGL14.EGL_NO_CONTEXT) {
                error = "eglCreateContext(ES3) 失败 (0x"
                        + Integer.toHexString(EGL14.eglGetError()) + ")";
                return false;
            }

            // 4×4 的 pbuffer 只是为了让 eglMakeCurrent 有个 surface，实际渲染都进 FBO
            int[] sAttrs = {EGL14.EGL_WIDTH, 4, EGL14.EGL_HEIGHT, 4, EGL14.EGL_NONE};
            surface = EGL14.eglCreatePbufferSurface(display, cfg, sAttrs, 0);
            if (surface == null || surface == EGL14.EGL_NO_SURFACE) {
                error = "eglCreatePbufferSurface 失败 (0x"
                        + Integer.toHexString(EGL14.eglGetError()) + ")";
                return false;
            }

            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                error = "eglMakeCurrent 失败 (0x"
                        + Integer.toHexString(EGL14.eglGetError()) + ")";
                return false;
            }
            return true;
        } catch (Throwable t) {
            error = String.valueOf(t);
            return false;
        }
    }

    /** 依次放宽条件找 config：RGBA8 → RGB8 → 任意 ES3 */
    private EGLConfig chooseConfig() {
        int[][] tries = {
                {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE},
                {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE},
                {EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL14.EGL_NONE},
        };
        for (int[] attrs : tries) {
            EGLConfig[] c = new EGLConfig[1];
            int[] n = new int[1];
            if (EGL14.eglChooseConfig(display, attrs, 0, c, 0, 1, n, 0) && n[0] > 0 && c[0] != null) {
                return c[0];
            }
        }
        return null;
    }

    void release() {
        try {
            if (display != EGL14.EGL_NO_DISPLAY && display != null) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT);
                if (surface != EGL14.EGL_NO_SURFACE && surface != null) {
                    EGL14.eglDestroySurface(display, surface);
                }
                if (context != EGL14.EGL_NO_CONTEXT && context != null) {
                    EGL14.eglDestroyContext(display, context);
                }
                EGL14.eglTerminate(display);
            }
        } catch (Throwable ignored) {
            // 释放失败不影响结果，进程退出时系统兜底
        }
        surface = EGL14.EGL_NO_SURFACE;
        context = EGL14.EGL_NO_CONTEXT;
        display = EGL14.EGL_NO_DISPLAY;
    }
}
