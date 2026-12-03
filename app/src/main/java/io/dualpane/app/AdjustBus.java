package io.dualpane.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 画面与按键的「手动调整」数据源（0.1.63：改成上游 custom layout 同构）。
 *
 * 为什么换成上游模型（见 docs\3DS-布局与按键-方案v1.md 与 azahar-build-notes 63 节）：
 *  - Azahar/Citra 的 CustomLayout 就是「每屏一个 x/y/w/h 矩形」，参数名 custom_top_x /
 *    custom_top_y / custom_top_width / custom_top_height（下屏同理），逻辑画布 800×980，
 *    上屏默认 0,0,800,480、下屏 80,500,640,480。
 *  - 我们之前用「宽%/高%/位移比例」，字段和上游对不上，导出数据也没法逐项对照；
 *    而且「比例反了」这件事本质是矩形宽高比没写清楚，不是缩放没算对。
 *  - 现在这里存的数就是上游那 8 个数（外加 screen_gap / aspect_ratio / upright），
 *    导出 JSON 直接同名，可以一条条跟 CustomFrameLayout 比对。
 *
 * 保留项（上游没有、本项目扩展）：
 *  - 每屏 rot / flip：内容朝向的手动微调（上游只有全局 upright）。
 *  - 每个按键：dx/dy（dp）+ 旋转角（上游根本没有虚拟按键布局）。
 *
 * 主机三级面板、布局模式拖动、副屏网页（/api/adjust）都只读写这一份，
 * 所有 setter 都 bump version，主机每帧比对版本号，变了就重排一次。
 */
final class AdjustBus {

    /** 逻辑画布：0.1.71 改为横屏原生比例（旧 800×980 是竖持遗留，已弃用） */
    static final int LOGIC_W = 1600;
    static final int LOGIC_H = 720;

    /** 当前生效的布局（由 EmulatorActivity.applyLayout 写入，副屏读它显示） */
    static volatile int mode = LayoutSpec.MODE_A;

    /** 0 = 上屏，1 = 下屏 */
    static final int TOP = 0;
    static final int BOTTOM = 1;

    // ---- 上游同构的四组矩形参数（逻辑像素） ----
    /** 上屏 x/y/w/h：默认 A 并排（横屏 1600×720 画布，上 5:3 / 下 4:3 等高） */
    static final int[] rx = {1, 898};
    static final int[] ry = {97, 97};
    static final int[] rw = {877, 701};
    static final int[] rh = {526, 526};

    /** screen_gap：两屏之间的缝（逻辑像素，只用于「按版式重排」时算基准） */
    static int gap = 20;

    /**
     * aspect_ratio：0 Default（等比吃满）/ 1 16:9 / 2 4:3 / 3 21:9 / 4 16:10 /
     * 5 Stretch（宽高各自吃满，会拉伸）。
     * 与上游 Settings::AspectRatio 的同名枚举一一对应，Stretch 就是「手动拉比例」的官方语义。
     */
    static int aspect = 0;

    /** upright：整体转 90°（画布宽高互换、两块屏矩形一起转置），对应上游 upright_screen */
    static boolean upright = false;

    // ---- 本项目扩展：每屏内容朝向的微调 ----
    static final int[] rot = {0, 0};
    static final boolean[] flip = {false, false};
    /** 上下翻转：部分内核/渲染路径产出的帧是上下颠倒的，每屏单独可翻（不改比例、不影响触控） */
    static final boolean[] flipV = {false, false};

    /** 按键自定义：key = 按键名（dpadP.up / A / stickP …），value = {dxDp, dyDp, rotDeg} */
    static final Map<String, float[]> keys = new HashMap<>();

    private static final AtomicLong VERSION = new AtomicLong(1);

    static long version() {
        return VERSION.get();
    }

    static void bump() {
        VERSION.incrementAndGet();
    }

    // ---- 矩形 ----

    static synchronized void setX(int sid, int v) {
        rx[sid] = clamp(v, -1600, 1600);
        bump();
    }

    static synchronized void setY(int sid, int v) {
        ry[sid] = clamp(v, -1600, 1600);
        bump();
    }

    static synchronized void setW(int sid, int v) {
        rw[sid] = clamp(v, 40, 2000);
        bump();
    }

    static synchronized void setH(int sid, int v) {
        rh[sid] = clamp(v, 40, 2000);
        bump();
    }

    static synchronized void setRect(int sid, int x, int y, int w, int h) {
        rx[sid] = clamp(x, -1600, 1600);
        ry[sid] = clamp(y, -1600, 1600);
        rw[sid] = clamp(w, 40, 2000);
        rh[sid] = clamp(h, 40, 2000);
        bump();
    }

    static synchronized void setGap(int v) {
        gap = clamp(v, 0, 300);
        bump();
    }

    static synchronized void setAspect(int v) {
        aspect = clamp(v, 0, 5);
        bump();
    }

    /** 比例按钮一轮：Default → 16:9 → 4:3 → 21:9 → 16:10 → Stretch → 回到 Default */
    static synchronized int nextAspect() {
        aspect = (aspect + 1) % 6;
        bump();
        return aspect;
    }

    static String aspectName(int a) {
        switch (a) {
            case 1: return "16:9";
            case 2: return "4:3";
            case 3: return "21:9";
            case 4: return "16:10";
            case 5: return "Stretch";
            default: return "Default";
        }
    }

    static synchronized void setUpright(boolean v) {
        upright = v;
        bump();
    }

    // ---- 扩展：方向/镜像 ----

    static synchronized void setRot(int sid, int v) {
        int n = ((v % 360) + 360) % 360;
        rot[sid] = (n / 90) * 90;   // 只接受 90 的整数倍
        bump();
    }

    static synchronized void setFlip(int sid, boolean v) {
        flip[sid] = v;
        bump();
    }

    /** 上下翻转：只在显示矩阵里做，不改矩形/不触发重新布局 */
    static synchronized void setFlipV(int sid, boolean v) {
        flipV[sid] = v;
        bump();
    }

    static synchronized void resetScreen(int sid) {
        rx[sid] = sid == TOP ? 1 : 898;
        ry[sid] = 97;
        rw[sid] = sid == TOP ? 877 : 701;
        rh[sid] = 526;
        rot[sid] = 0;
        flip[sid] = false;
        flipV[sid] = false;
        bump();
    }

    /** 全部复位：矩形回上游默认、画布参数回默认、按键清空 */
    static synchronized void resetAll() {
        resetRects();
        keys.clear();
        bump();
    }

    private static void resetRects() {
        rx[TOP] = 1;   ry[TOP] = 97; rw[TOP] = 877; rh[TOP] = 526;
        rx[BOTTOM] = 898; ry[BOTTOM] = 97; rw[BOTTOM] = 701; rh[BOTTOM] = 526;
        for (int sid = 0; sid < 2; sid++) {
            rot[sid] = 0;
            flip[sid] = false;
            flipV[sid] = false;
        }
        gap = 20;
        aspect = 0;
        upright = false;
    }

    // ---- 按键 ----

    static synchronized float[] key(String name) {
        float[] v = keys.get(name);
        if (v == null) {
            v = new float[]{0f, 0f, 0f};
            keys.put(name, v);
        }
        return v;
    }

    static synchronized void setKeyOffset(String name, float dxDp, float dyDp) {
        float[] v = key(name);
        v[0] = dxDp;
        v[1] = dyDp;
        bump();
    }

    static synchronized void setKeyRot(String name, float deg) {
        float[] v = key(name);
        v[2] = deg;
        bump();
    }

    static synchronized void resetKeys() {
        keys.clear();
        bump();
    }

    // ---- 落盘 ----

    private static final String P = "dp_adjust";
    /** 参数版本：5 = 掌机布局重构（清掉 0.1.80 及以前存下的错误矩形与旧按键位置）
     *  6 = 修按键数据读法的翻倍 bug（0.1.102 及以前每次保存都会把 k.<名>.y/.r 当成新按键，
     *      条目数按 3 的幂膨胀，旧数据已不可用，直接清空重来）
     *  7 = 0.1.111-fix：从 0.1.132 回退后，历史保存的 rot / flip 可能让画面上下颠倒，
     *  8 = 0.1.111-fix3：翻转改到像素层（EmulatorCore.frameFlipV，主机+副屏一起），
     *      这里清掉上一次手动点的 per-screen flipv，避免两处叠加翻两次 */
    private static final int FMT = 8;

    static void load(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(P, Context.MODE_PRIVATE);
        synchronized (AdjustBus.class) {
            if (p.getInt("v", 1) < FMT) {
                // 0.1.66：按用户要求把历史布局与按键设置全部清空，一律回到出厂默认
                resetAll();
                bump();
                return;
            }
            for (int i = 0; i < 2; i++) {
                String k = i == 0 ? "top" : "bot";
                rx[i] = p.getInt(k + ".x", rx[i]);
                ry[i] = p.getInt(k + ".y", ry[i]);
                rw[i] = p.getInt(k + ".w", rw[i]);
                rh[i] = p.getInt(k + ".h", rh[i]);
                rot[i] = p.getInt(k + ".rot", 0);
                flip[i] = p.getBoolean(k + ".flip", false);
                flipV[i] = p.getBoolean(k + ".flipv", false);
            }
            gap = p.getInt("gap", 20);
            aspect = p.getInt("aspect", 0);
            upright = p.getBoolean("upright", false);
            keys.clear();
            for (Map.Entry<String, ?> e : p.getAll().entrySet()) {
                String n = e.getKey();
                if (!n.startsWith("k.")) continue;
                // 保存时一个按键会写成 k.<名> / k.<名>.y / k.<名>.r 三个键。
                // 只有「三个都在」的那一项才是按键名 —— 不能简单按 .y/.r 后缀过滤，
                // 因为 dpadP.y 这种名字本身就带 .y。旧版就是漏了这层判断，把后缀项
                // 也当成按键名，于是每存一次条目就翻三倍。
                if (!p.contains(n + ".y") || !p.contains(n + ".r")) continue;
                float a = p.getFloat(n, 0f);
                float b = p.getFloat(n + ".y", 0f);
                float c = p.getFloat(n + ".r", 0f);
                keys.put(n.substring(2), new float[]{a, b, c});
            }
            bump();
        }
    }

    static void save(Context ctx) {
        SharedPreferences.Editor ed = ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit();
        synchronized (AdjustBus.class) {
            ed.putInt("v", FMT);
            for (int i = 0; i < 2; i++) {
                String k = i == 0 ? "top" : "bot";
                ed.putInt(k + ".x", rx[i]);
                ed.putInt(k + ".y", ry[i]);
                ed.putInt(k + ".w", rw[i]);
                ed.putInt(k + ".h", rh[i]);
                ed.putInt(k + ".rot", rot[i]);
                ed.putBoolean(k + ".flip", flip[i]);
                ed.putBoolean(k + ".flipv", flipV[i]);
            }
            ed.putInt("gap", gap);
            ed.putInt("aspect", aspect);
            ed.putBoolean("upright", upright);
            // 按键项整体清掉再写，避免删掉的键留下残值
            SharedPreferences cur = ctx.getSharedPreferences(P, Context.MODE_PRIVATE);
            for (String n : cur.getAll().keySet()) {
                if (n.startsWith("k.")) ed.remove(n);
            }
            for (Map.Entry<String, float[]> e : keys.entrySet()) {
                ed.putFloat("k." + e.getKey(), e.getValue()[0]);
                ed.putFloat("k." + e.getKey() + ".y", e.getValue()[1]);
                ed.putFloat("k." + e.getKey() + ".r", e.getValue()[2]);
            }
        }
        ed.apply();
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
