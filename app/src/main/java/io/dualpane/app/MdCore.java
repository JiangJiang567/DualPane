package io.dualpane.app;

import android.graphics.Bitmap;

import java.io.File;
import java.nio.ShortBuffer;

/**
 * MD / 32X / GG / SMS 内核（0.1.302 起）：libretro 前端 + Genesis Plus GX。
 *
 * 骨架与 SnesCore / GbaCore 同一份（retro_* 四回调），换的只是 .so 与内核。
 * Genesis Plus GX 一个核心吃四种机器，靠 ROM 头自动判 32X / GG / SMS，
 * 所以副屏 EmulatorJS 那边也用同一个核心名（genesis_plus_gx）。
 *
 * 与 NDS/3DS 的差别：
 *  - 只有一块屏（MD 320×224 / GG 160×144 / SMS 256×192），没有触摸；
 *  - 两个手柄端口，P1/P2 各自一份掩码，所以能双打。
 */
final class MdCore implements CoreSource {

    static {
        System.loadLibrary("dualpane_md");
    }

    static final String SID = "md.screen";

    private final String romPath;
    private boolean ready;
    private int speed = 1;
    private int width = 256, height = 240;
    private Bitmap bmp;
    private short[] pixels;
    private int frames;

    MdCore(String romPath, String saveDir) {
        this.romPath = romPath;
        ready = nativeLoad(romPath, saveDir);
    }

    @Override public boolean isReady() { return ready; }

    @Override public int stepFrame() {
        if (!ready) return -1;
        // 【0.1.317】加速档：复古内核在 Java 侧连跑 N 帧（NDS/3DS 是内核里连推）
        for (int i = 0; i < speed; i++) {
            nativeRun();
            frames++;
        }
        syncFrame();
        return frames;
    }

    @Override public void setSpeed(int s) { speed = Math.max(1, Math.min(4, s)); }

    @Override public int speed() { return speed; }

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
        File d = new File(DualPaneApp.context().getFilesDir(), "md-states");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** 金手指/内存扫描工具已接（0.1.317），界面上会露出「金手指 / 内存修改」两件 */
    @Override public boolean toolsSupported() { return ready; }

    // ---- 金手指 / 内存（0.1.317，逻辑在 RetroTools，这里只做转发） ----

    private final RetroTools.RetroBridge bridge = new RetroTools.RetroBridge() {
        @Override public String plat() { return "md"; }

        @Override public java.io.File saveDir() { return statesDir(); }

        @Override public String romKey() { return MdCore.this.romKey(); }

        @Override public void cheatReset() { nativeCheatReset(); }

        @Override public void cheatSet(int index, boolean enabled, String code) {
            nativeCheatSet(index, enabled, code);
        }
    };

    @Override public java.util.List<CheatEntry> loadCheats() { return RetroTools.loadCheats(bridge); }

    @Override public int importCheats() { return RetroTools.importCheats(bridge); }

    @Override public void applyCheats(java.util.List<CheatEntry> list) {
        RetroTools.applyCheats(bridge, list);
    }

    @Override public int memSize() { return ready ? nativeMemSize() : 0; }

    @Override public int readMem(int addr, int width) {
        return ready ? nativeReadMem(addr, width) : 0;
    }

    @Override public boolean writeMem(int addr, int width, int value) {
        return ready && nativeWriteMem(addr, width, value);
    }

    @Override public int scanFirstExact(int value, int width) {
        return ready ? nativeScanFirstExact(value, width) : 0;
    }

    @Override public int scanNextExact(int value) { return ready ? nativeScanNextExact(value) : 0; }

    @Override public int scanFirstUnknown(int width) { return ready ? nativeScanFirstUnknown(width) : 0; }

    @Override public int scanFilter(int op) { return ready ? nativeScanFilter(op) : 0; }

    @Override public int scanCount() { return ready ? nativeScanCount() : 0; }

    @Override public int[] scanResults(int offset, int limit) {
        if (!ready) return new int[0];
        int[] r = nativeScanResults(offset, limit);
        return r == null ? new int[0] : r;
    }

    @Override public void scanReset() { if (ready) nativeScanReset(); }

    @Override public void setFrozen(int[] addrs, int[] values, int[] widths) {
        if (ready) nativeSetFrozen(addrs, values, widths);
    }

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
    private static native int nativeFrameIndex();
    private static native int nativeSampleRate();
    private static native void nativeReset();
    private static native boolean nativeSaveState(String path);
    private static native boolean nativeLoadState(String path);
    private static native void nativeRelease();

    // 金手指 / 内存（0.1.317）：实现全在 native/retro_tools.h，四机型同构
    private static native void nativeCheatReset();
    private static native void nativeCheatSet(int index, boolean enabled, String code);
    private static native int nativeMemSize();
    private static native int nativeReadMem(int addr, int width);
    private static native boolean nativeWriteMem(int addr, int width, int value);
    private static native int nativeScanFirstExact(int value, int width);
    private static native int nativeScanNextExact(int value);
    private static native int nativeScanFirstUnknown(int width);
    private static native int nativeScanFilter(int op);
    private static native int nativeScanCount();
    private static native int[] nativeScanResults(int offset, int limit);
    private static native void nativeScanReset();
    private static native void nativeSetFrozen(int[] addrs, int[] values, int[] widths);
}

