package io.dualpane.app;

import android.graphics.Bitmap;

import java.io.File;
import java.nio.ShortBuffer;

/**
 * PS1 内核（0.1.303 起）：libretro 前端 + PCSX-ReARMed。
 *
 * 骨架与 SnesCore / MdCore / GbaCore 同一份（retro_* 四回调），换的只是 .so 与内核。
 * 内核本体是单独用 NDK make 编出来的 libdualpane_ps1core.so（aarch64 + ari64 dynarec + neon GPU），
 * 本类的 .so 只装前端骨架，按 NEEDED 依赖那个内核 so，所以两个都要加载。
 *
 * 与 MD/SFC 的差别：
 *  - 玩法是 CD 镜像（.cue/.bin/.chd/.iso/.pbp），库里的条目通常是 cue 或 chd；
 *  - BIOS 与记忆卡落在 saveDir（files/ps1），内核直接在目录根找 scph*.bin；
 *  - 手柄多 L2/R2/L3/R3 与双摇杆，布局上按 PS1 那套给。
 */
final class Ps1Core implements CoreSource {

    static {
        System.loadLibrary("dualpane_ps1core");
        System.loadLibrary("dualpane_ps1");
    }

    static final String SID = "ps1.screen";

    private final String romPath;
    private boolean ready;
    private int width = 256, height = 240;
    private Bitmap bmp;
    private short[] pixels;
    private int frames;

    Ps1Core(String romPath, String saveDir) {
        this.romPath = romPath;
        ready = nativeLoad(romPath, saveDir);
    }

    @Override public boolean isReady() { return ready; }

    @Override public int stepFrame() {
        if (!ready) return -1;
        nativeRun();
        frames++;
        syncFrame();
        return frames;
    }

    /** 内核每帧把画面写进内部 RGB565 缓冲，这里搬进同一张 Bitmap 复用，避免每帧新建。 */
    private void syncFrame() {
        int w = nativeWidth();
        int h = nativeHeight();
        if (w <= 0 || h <= 0) return;
        if (bmp == null || w != width || h != height) {
            width = w;
            height = h;
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
            pixels = new short[w * h];
        }
        if (pixels == null || pixels.length < w * h) pixels = new short[w * h];
        if (!nativeCopyFrame(pixels)) return;
        try {
            bmp.copyPixelsFromBuffer(ShortBuffer.wrap(pixels));
            CoreSource.notifyPixelsChanged(bmp);
        } catch (Throwable ignored) {
        }
    }

    @Override public String[] sids() { return new String[]{SID}; }

    @Override public int widthOf(String sid) { return width; }

    @Override public int heightOf(String sid) { return height; }

    @Override public boolean touchable(String sid) { return false; }

    @Override public Bitmap frame(String sid) { return bmp; }

    @Override public Bitmap top() { return bmp; }

    @Override public Bitmap bottom() { return null; }

    @Override public void touch(String sid, float nx, float ny) {}

    @Override public void releaseTouch() {}

    @Override public void setKeyMask(int mask) { nativeSetKeys(0, mask); }

    /**
     * 【0.1.307】PS1 有真·双模拟杆（DualShock）：0 = 左杆，1 = 右杆。
     * 副屏 /api/stick?which=r、主机右杆都走这里；值域 -1..1，右/上为正（native 里换成 libretro 的 int16）。
     */
    @Override public void setStick(int index, float x, float y) { nativeSetStick(index, x, y); }

    @Override public void setCirclePad(float x, float y) { nativeSetStick(0, x, y); }

    /** 0.1.138：P2 端口。NES 双打靠这个，P3/P4 留给以后接四分插。 */
    @Override public void setKeyMaskFor(int port, int mask) { nativeSetKeys(port, mask); }

    @Override public int readAudio(short[] out, int maxFrames) {
        if (!ready || out == null || maxFrames <= 0) return 0;
        return nativeReadAudio(out, Math.min(maxFrames, out.length / 2));
    }

    @Override public int audioSampleRate() {
        int r = nativeSampleRate();
        return r > 0 ? r : 44100;
    }

    @Override public int frameIndex() { return frames; }

    @Override public void release() {
        ready = false;
        nativeRelease();
    }

    @Override public String primarySid() { return SID; }

    @Override public String touchSid() { return SID; }

    @Override public String romKey() {
        try {
            return new File(romPath).getName();
        } catch (Throwable t) {
            return "";
        }
    }

    @Override public java.io.File statesDir() {
        File d = new File(DualPaneApp.context().getFilesDir(), "ps1-states");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** 金手指/内存扫描还没接，先别在界面上给入口（否则点了是空壳） */
    @Override public boolean toolsSupported() { return false; }

    @Override public boolean saveState(String path) { return nativeSaveState(path); }

    @Override public boolean loadState(String path) { return nativeLoadState(path); }

    // ---- JNI ----
    private static native boolean nativeLoad(String path, String saveDir);
    private static native void nativeRun();
    private static native int nativeWidth();
    private static native int nativeHeight();
    private static native boolean nativeCopyFrame(short[] dst);
    private static native int nativeReadAudio(short[] out, int maxFrames);
    private static native void nativeSetKeys(int port, int mask);
    private static native void nativeSetStick(int index, float x, float y);
    private static native int nativeFrameIndex();
    private static native int nativeSampleRate();
    private static native void nativeReset();
    private static native boolean nativeSaveState(String path);
    private static native boolean nativeLoadState(String path);
    private static native void nativeRelease();
}

