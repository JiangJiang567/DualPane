package io.dualpane.app;

import android.graphics.Bitmap;
import android.opengl.GLES30;
import android.util.Log;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * M1 画质实验室的 SGSR1 GPU 基准（GLES 3.0，纯 Java，不依赖 Activity）。
 *
 * 把低分辨率样本当作「内核吐出的帧」，用高通官方 SGSR1 fragment shader 渲染到
 * scale 倍 FBO，用 glFinish() 同步后计时。同一张图分别用 NEAREST / BILINEAR / SGSR1
 * 渲染，各跑 warmup+measured 帧，取 P50/P95，并输出位图供 A/B 目测。
 *
 * 这是「微基准」：只测 shader 在 Adreno 上的耗时，不含纹理上传/布局矩阵/合成。
 * 它回答「SGSR1 单 pass 在 K12s 上多少钱」，不回答「接进主渲染后整机帧率」（那是 M2）。
 *
 * 所有 GL 调用必须在持有当前 EGL context 的线程执行（GLSurfaceView 的 renderer 线程）。
 */
final class SgsrBenchmark {
    private static final String TAG = "SgsrBench";

    static final class Result {
        String backend;
        long p50Us, p95Us, minUs, maxUs;
        int frames, outW, outH;
        Bitmap preview;
        String error;

        @Override public String toString() {
            if (error != null) return backend + ": ERR " + error;
            return String.format("%s  P50=%.3fms P95=%.3fms (min %.3f / max %.3f, n=%d, %dx%d)",
                    backend, p50Us / 1000f, p95Us / 1000f, minUs / 1000f, maxUs / 1000f,
                    frames, outW, outH);
        }
    }

    static Bitmap loadAsset(InputStream in) {
        return android.graphics.BitmapFactory.decodeStream(in);
    }

    private static int compileShader(int type, String src) {
        int sh = GLES30.glCreateShader(type);
        GLES30.glShaderSource(sh, src);
        GLES30.glCompileShader(sh);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(sh, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES30.glGetShaderInfoLog(sh);
            GLES30.glDeleteShader(sh);
            throw new RuntimeException("shader compile: " + log);
        }
        return sh;
    }

    private static int linkProgram(String vs, String fs) {
        int v = compileShader(GLES30.GL_VERTEX_SHADER, vs);
        int f = compileShader(GLES30.GL_FRAGMENT_SHADER, fs);
        int p = GLES30.glCreateProgram();
        GLES30.glAttachShader(p, v);
        GLES30.glAttachShader(p, f);
        GLES30.glLinkProgram(p);
        int[] ok = new int[1];
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0);
        GLES30.glDeleteShader(v);
        GLES30.glDeleteShader(f);
        if (ok[0] == 0) {
            String log = GLES30.glGetProgramInfoLog(p);
            GLES30.glDeleteProgram(p);
            throw new RuntimeException("program link: " + log);
        }
        return p;
    }

    // 注意：SGSR1 shader 的输入是 layout(location=0) in vec4 in_TEXCOORD0，
    // 故 VS 的 varying 必须是 vec4（GLES3 要求同 location 类型匹配，否则链接失败）。
    private static final String VS =
            "#version 300 es\n" +
            "layout(location=0) in vec2 aPos;\n" +
            "layout(location=0) out vec4 vTex;\n" +
            "// Bitmap 行序自上而下，GL 纹理 v=0 在底部：翻转 Y，让 shader 拿到正立的输入。\n" +
            "void main(){ vec2 uv = vec2(aPos.x * 0.5 + 0.5, 0.5 - aPos.y * 0.5);" +
            " vTex = vec4(uv, 0.0, 1.0); gl_Position = vec4(aPos, 0.0, 1.0); }\n";

    // 基线：直接 texture() 采样，filter 由 glTexParameteri 切换 NEAREST/LINEAR
    private static final String FS_BASE =
            "#version 300 es\n" +
            "precision mediump float;\n" +
            "uniform sampler2D ps0;\n" +
            "layout(location=0) in vec4 vTex;\n" +
            "layout(location=0) out vec4 outColor;\n" +
            "void main(){ outColor = texture(ps0, vTex.xy); }\n";

    private static final float[] QUAD = {
            -1, -1,  1, -1, -1, 1,
            -1,  1,  1, -1,  1, 1
    };

    /** 每跑完一个后端就回调一次，用于把中间结果刷到界面（让用户看到「在动」）。 */
    interface Progress {
        void onResult(List<Result> done);
    }

    /** 长跑进度回调：参数是开跑至今的秒数。 */
    interface Tick {
        void onTick(int elapsedSec);
    }

    /**
     * 长跑分段结果。
     *
     * 单帧 P50 看不出「越跑越慢」——热降频只有在**分段**里才现形：第 1、2、3 段
     * 各取一次 P50，后段明显抬升就是降频（或后台抢 GPU），三段一致就说明稳定。
     */
    static final class SegResult {
        String label;
        long p50Us, p95Us, maxUs;
        int frames, over16, over33;
        String error;

        @Override public String toString() {
            if (error != null) return label + ": ERR " + error;
            return String.format("%s  P50=%.3fms P95=%.3fms max=%.3fms  n=%d  >16.7ms:%d  >33ms:%d",
                    label, p50Us / 1000f, p95Us / 1000f, maxUs / 1000f,
                    frames, over16, over33);
        }
    }

    /**
     * 跑一整套基准。必须在有当前 EGL context 的线程调用。
     * @param sgsr1FragSource assets/srlab/sgsr1.frag 的文本
     * @param sample 输入样本位图
     * @param scale 放大倍率
     * @param warmup 预热帧（不计时）
     * @param measured 计时帧
     */
    static List<Result> run(String sgsr1FragSource, Bitmap sample, int scale, int warmup, int measured) {
        return run(sgsr1FragSource, sample, scale, warmup, measured, null);
    }

    static List<Result> run(String sgsr1FragSource, Bitmap sample, int scale, int warmup, int measured,
                            Progress progress) {
        List<Result> out = new ArrayList<>();
        int baseProg = 0, sgsrProg = 0, inTex = 0, outTex = 0, fbo = 0, vao = 0, vbo = 0;
        try {
            int sw = sample.getWidth(), sh = sample.getHeight();
            int outW = sw * scale, outH = sh * scale;

            baseProg = linkProgram(VS, FS_BASE);
            sgsrProg = linkProgram(VS, sgsr1FragSource);

            // VAO + QUAD
            int[] va = new int[1]; GLES30.glGenVertexArrays(1, va, 0); vao = va[0];
            GLES30.glBindVertexArray(vao);
            int[] vb = new int[1]; GLES30.glGenBuffers(1, vb, 0); vbo = vb[0];
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo);
            FloatBuffer fb = ByteBuffer.allocateDirect(QUAD.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
            fb.put(QUAD).position(0);
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, QUAD.length * 4, fb, GLES30.GL_STATIC_DRAW);
            GLES30.glEnableVertexAttribArray(0);
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0);

            // 输入纹理
            int[] tb = new int[1]; GLES30.glGenTextures(1, tb, 0); inTex = tb[0];
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inTex);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1);
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, sw, sh, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bitmapToBuffer(sample));

            // 输出 FBO（RGBA8 纹理）
            int[] ob = new int[1]; GLES30.glGenTextures(1, ob, 0); outTex = ob[0];
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outTex);
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, outW, outH, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
            int[] fbs = new int[1]; GLES30.glGenFramebuffers(1, fbs, 0); fbo = fbs[0];
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo);
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D, outTex, 0);
            int fs = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER);
            if (fs != GLES30.GL_FRAMEBUFFER_COMPLETE) throw new RuntimeException("FBO 0x" + Integer.toHexString(fs));
            GLES30.glViewport(0, 0, outW, outH);

            // 输入纹理重新绑定到 unit0（画 FBO 时 outTex 是附件，不作为采样源，无冲突）
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inTex);

            out.add(measure(baseProg, "NEAREST", GLES30.GL_NEAREST, null,
                    outW, outH, inTex, outTex, fbo, warmup, measured, false));
            if (progress != null) progress.onResult(new ArrayList<>(out));
            out.add(measure(baseProg, "BILINEAR", GLES30.GL_LINEAR, null,
                    outW, outH, inTex, outTex, fbo, warmup, measured, false));
            if (progress != null) progress.onResult(new ArrayList<>(out));
            float[] vp = new float[]{1f / sw, 1f / sh, (float) sw, (float) sh};
            out.add(measure(sgsrProg, "SGSR1", GLES30.GL_LINEAR, vp,
                    outW, outH, inTex, outTex, fbo, warmup, measured, true));
            if (progress != null) progress.onResult(new ArrayList<>(out));
            return out;
        } catch (Throwable t) {
            Log.e(TAG, "run failed", t);
            Result r = new Result();
            r.backend = "ALL";
            r.error = String.valueOf(t);
            out.add(r);
            return out;
        } finally {
            if (fbo != 0) GLES30.glDeleteFramebuffers(1, new int[]{fbo}, 0);
            if (outTex != 0) GLES30.glDeleteTextures(1, new int[]{outTex}, 0);
            if (inTex != 0) GLES30.glDeleteTextures(1, new int[]{inTex}, 0);
            if (baseProg != 0) GLES30.glDeleteProgram(baseProg);
            if (sgsrProg != 0) GLES30.glDeleteProgram(sgsrProg);
            if (vbo != 0) GLES30.glDeleteBuffers(1, new int[]{vbo}, 0);
            if (vao != 0) GLES30.glDeleteVertexArrays(1, new int[]{vao}, 0);
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        }
    }

    /**
     * 长跑：只用 SGSR1 连续绘制 seconds 秒，按 segCount 等分成段、每段单独统计。
     *
     * 回答的是「连续跑几千帧会不会崩 / 花屏 / 降频」，不是「单 pass 多少钱」。
     * 每帧仍然 draw + glFinish（与微基准同一口径），所以段内 P50 可以和微基准的
     * SGSR1 P50 直接对照；段与段之间的漂移才是新信息。
     *
     * @param onSecond 每约 64 帧回调一次秒数（在跑分线程上，调用方自己 post 到 UI）
     */
    static List<SegResult> longRun(String sgsr1FragSource, Bitmap sample, int scale,
                                   int seconds, int segCount, Tick onSecond) {
        List<SegResult> out = new ArrayList<>();
        int prog = 0, inTex = 0, outTex = 0, fbo = 0, vao = 0, vbo = 0;
        try {
            int sw = sample.getWidth(), sh = sample.getHeight();
            int outW = sw * scale, outH = sh * scale;
            prog = linkProgram(VS, sgsr1FragSource);

            int[] va = new int[1]; GLES30.glGenVertexArrays(1, va, 0); vao = va[0];
            GLES30.glBindVertexArray(vao);
            int[] vb = new int[1]; GLES30.glGenBuffers(1, vb, 0); vbo = vb[0];
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo);
            FloatBuffer fb = ByteBuffer.allocateDirect(QUAD.length * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            fb.put(QUAD).position(0);
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, QUAD.length * 4, fb, GLES30.GL_STATIC_DRAW);
            GLES30.glEnableVertexAttribArray(0);
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0);

            int[] tb = new int[1]; GLES30.glGenTextures(1, tb, 0); inTex = tb[0];
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inTex);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1);
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, sw, sh, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bitmapToBuffer(sample));

            int[] ob = new int[1]; GLES30.glGenTextures(1, ob, 0); outTex = ob[0];
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outTex);
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, outW, outH, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
            int[] fbs = new int[1]; GLES30.glGenFramebuffers(1, fbs, 0); fbo = fbs[0];
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo);
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D, outTex, 0);
            int fs = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER);
            if (fs != GLES30.GL_FRAMEBUFFER_COMPLETE) throw new RuntimeException("FBO 0x" + Integer.toHexString(fs));
            GLES30.glViewport(0, 0, outW, outH);

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inTex);
            GLES30.glUseProgram(prog);
            int texLoc = GLES30.glGetUniformLocation(prog, "ps0");
            if (texLoc >= 0) GLES30.glUniform1i(texLoc, 0);
            int vpLoc = GLES30.glGetUniformLocation(prog, "ViewportInfo[0]");
            if (vpLoc >= 0) {
                GLES30.glUniform4fv(vpLoc, 1, new float[]{1f / sw, 1f / sh, (float) sw, (float) sh}, 0);
            }

            for (int i = 0; i < 60; i++) GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6);
            GLES30.glFinish();

            long[] buf = new long[1 << 15];
            long t0ms = System.currentTimeMillis();
            int segSec = Math.max(1, seconds / Math.max(1, segCount));
            for (int s = 0; s < segCount; s++) {
                long segEnd = t0ms + (long) segSec * 1000L * (s + 1);
                int n = 0, over16 = 0, over33 = 0;
                while (System.currentTimeMillis() < segEnd) {
                    long a = System.nanoTime();
                    GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6);
                    GLES30.glFinish();
                    long us = (System.nanoTime() - a) / 1000;
                    if (n >= buf.length) {
                        long[] nb = new long[buf.length * 2];
                        System.arraycopy(buf, 0, nb, 0, n);
                        buf = nb;
                    }
                    buf[n++] = us;
                    if (us > 16700L) over16++;
                    if (us > 33000L) over33++;
                    if (onSecond != null && (n & 63) == 0) {
                        onSecond.onTick((int) ((System.currentTimeMillis() - t0ms) / 1000));
                    }
                }
                SegResult r = new SegResult();
                r.label = "第" + (s + 1) + "段 " + (segSec * s) + "s~" + (segSec * (s + 1)) + "s";
                r.frames = n;
                r.over16 = over16;
                r.over33 = over33;
                if (n > 0) {
                    long[] t = new long[n];
                    System.arraycopy(buf, 0, t, 0, n);
                    java.util.Arrays.sort(t);
                    r.p50Us = t[n / 2];
                    r.p95Us = t[Math.min(n - 1, (int) Math.floor(n * 0.95))];
                    r.maxUs = t[n - 1];
                }
                out.add(r);
            }
            return out;
        } catch (Throwable t) {
            Log.e(TAG, "longRun failed", t);
            SegResult r = new SegResult();
            r.label = "长跑";
            r.error = String.valueOf(t);
            out.add(r);
            return out;
        } finally {
            if (fbo != 0) GLES30.glDeleteFramebuffers(1, new int[]{fbo}, 0);
            if (outTex != 0) GLES30.glDeleteTextures(1, new int[]{outTex}, 0);
            if (inTex != 0) GLES30.glDeleteTextures(1, new int[]{inTex}, 0);
            if (prog != 0) GLES30.glDeleteProgram(prog);
            if (vbo != 0) GLES30.glDeleteBuffers(1, new int[]{vbo}, 0);
            if (vao != 0) GLES30.glDeleteVertexArrays(1, new int[]{vao}, 0);
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        }
    }

    private static Result measure(int prog, String name, int filter, float[] viewportInfo,
                                  int outW, int outH, int inTex, int outTex, int fbo,
                                  int warmup, int frames, boolean isSgsr) {
        Result r = new Result();
        r.backend = name; r.outW = outW; r.outH = outH; r.frames = frames;
        try {
            GLES30.glUseProgram(prog);
            // sampler 绑定到 unit0
            int texLoc = GLES30.glGetUniformLocation(prog, "ps0");
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inTex);
            if (texLoc >= 0) GLES30.glUniform1i(texLoc, 0);

            // 输入纹理 filter 切换（NEAREST / LINEAR）
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter);

            int vpLoc = -1;
            if (isSgsr) {
                vpLoc = GLES30.glGetUniformLocation(prog, "ViewportInfo[0]");
                if (vpLoc >= 0 && viewportInfo != null) {
                    GLES30.glUniform4fv(vpLoc, 1, viewportInfo, 0);
                }
            }

            // 预热：画到 FBO，让 GPU 频率/shader 缓存稳定
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo);
            for (int i = 0; i < warmup; i++) {
                GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6);
            }
            GLES30.glFinish();

            // 计时：渲染到 FBO + glFinish 同步，确保测到真实 GPU 完成时间
            long[] times = new long[frames];
            for (int i = 0; i < frames; i++) {
                long t0 = System.nanoTime();
                GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6);
                GLES30.glFinish();
                long t1 = System.nanoTime();
                times[i] = (t1 - t0) / 1000; // us
            }
            java.util.Arrays.sort(times);
            r.minUs = times[0];
            r.maxUs = times[times.length - 1];
            r.p50Us = times[times.length / 2];
            int p95idx = (int) Math.floor(times.length * 0.95);
            r.p95Us = times[Math.min(p95idx, times.length - 1)];

            // 读回最终输出图（供 A/B）
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo);
            ByteBuffer pix = ByteBuffer.allocateDirect(outW * outH * 4).order(ByteOrder.nativeOrder());
            GLES30.glReadPixels(0, 0, outW, outH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pix);
            Bitmap bm = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            pix.position(0);
            bm.copyPixelsFromBuffer(pix);
            // glReadPixels 原点在左下，翻转为正常朝向
            android.graphics.Matrix m = new android.graphics.Matrix();
            m.setScale(1, -1);
            Bitmap flipped = Bitmap.createBitmap(bm, 0, 0, outW, outH, m, false);
            bm.recycle();
            r.preview = flipped;
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        } catch (Throwable t) {
            Log.e(TAG, name + " failed", t);
            r.error = String.valueOf(t);
        }
        return r;
    }

    private static ByteBuffer bitmapToBuffer(Bitmap bmp) {
        int n = bmp.getWidth() * bmp.getHeight() * 4;
        ByteBuffer buf = ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
        bmp.copyPixelsToBuffer(buf);
        buf.position(0);
        return buf;
    }
}
