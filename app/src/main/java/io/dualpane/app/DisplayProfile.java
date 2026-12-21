package io.dualpane.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 横屏优先的显示档案（0.1.71 起取代 v1 竖持参考系）。
 *
 * 这里只做一件事：把「布局模式 + 主副大小 + 画幅」翻译成一块逻辑画布里的矩形。
 * 旋转不在这里推导：内容朝向由 per-ROM 档决定（{@link PerGameOrientation}），
 * 布局永远不触发旋转。竖持槽位只留字段，行为留给后续阶段。
 */
final class DisplayProfile {
    static final int TOP = 0;
    static final int BOTTOM = 1;

    /** A：双屏等高并排（默认） */
    static final int MODE_A = 0;
    /** B：一大一小，小屏固定右上；mainBottom=false 为 B1（上大下小），true 为 B2（下大上小） */
    static final int MODE_B = 1;
    /** C：单上屏 */
    static final int MODE_C_TOP = 2;
    /** C：单下屏 */
    static final int MODE_C_BOTTOM = 3;
    /** 掌机：只画一块屏（上或下），居中，左右黑边留给按键 */
    static final int MODE_POCKET = 4;

    /**
     * 【1.0.4】默认档从「掌机」改为「C 单上屏」。
     * 主打玩法是双屏分投两台设备：主机出上屏（画面主体，留在本地没有投流延迟），
     * 下屏推给副屏设备。掌机档留作单机玩法，用户自己切。
     */
    int layout = MODE_C_TOP;
    boolean mainBottom = false;
    /** 掌机模式当前显示哪块屏：false = 下屏（默认，App 菜单），true = 上屏 */
    boolean pocketTop = false;
    boolean autoOnRemote = true;
    /** 内容朝向：0 不转 / 1 顺时针 / 2 逆时针；由 per-ROM 偏好同步，不从布局推导 */
    int rotation = 0;
    /** P5 预留：竖持槽位开关，本版只存不算 */
    boolean portraitSlot = false;

    private static final String PREF = "dp_display_profile";
    private static final int FMT = 2;

    static DisplayProfile load(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        DisplayProfile d = new DisplayProfile();
        if (p.getInt("v", 0) < FMT) return d; // 升级到 v2：默认档见 layout 字段注释（1.0.4 起为 C 单上屏）
        d.layout = clamp(p.getInt("layout", MODE_C_TOP), MODE_A, MODE_POCKET);
        d.mainBottom = p.getBoolean("main_bottom", false);
        d.autoOnRemote = p.getBoolean("auto_on_remote", true);
        d.pocketTop = p.getBoolean("pocket_top", false);
        d.rotation = clamp(p.getInt("rotation", 0), 0, 2);
        d.portraitSlot = p.getBoolean("portrait_slot", false);
        return d;
    }

    void save(Context ctx) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putInt("v", FMT)
                .putInt("layout", layout)
                .putBoolean("main_bottom", mainBottom)
                .putBoolean("auto_on_remote", autoOnRemote)
                .putBoolean("pocket_top", pocketTop)
                .putInt("rotation", rotation)
                .putBoolean("portrait_slot", portraitSlot)
                .apply();
    }

    /**
     * 接上副屏且开了自动时，主机本机只留**上屏**（1.0.4 起）。
     *
     * 原行为是留「下屏」：主机当触摸板兼下半截，上屏投出去。改成留上屏的原因是
     * 上屏才是游戏画面主体，走编码 + 网络到副屏会有延迟；下屏多是地图 / 菜单 /
     * 触摸操作，容忍度高，正是打给第二块屏的那一半。
     *
     * 用户已经明确选了单屏档（上屏或下屏）时不干预，那是手动决定。
     */
    int effectiveLayout(int remoteClients) {
        if (autoOnRemote && remoteClients > 0 && layout != MODE_C_TOP && layout != MODE_C_BOTTOM) {
            return MODE_C_TOP;
        }
        return layout;
    }

    int nextLayout() {
        return layout >= MODE_POCKET ? MODE_A : layout + 1;
    }

    static String name(int mode) {
        switch (mode) {
            case MODE_A: return "A 双屏并排";
            case MODE_B: return "B 一大一小";
            case MODE_C_TOP: return "C 单上屏";
            case MODE_C_BOTTOM: return "C 单下屏";
            case MODE_POCKET: return "掌机（单屏+两侧按键）";
            default: return "未知";
        }
    }

    static String key(int mode) {
        switch (mode) {
            case MODE_A: return "A_side_by_side";
            case MODE_B: return "B_main_small";
            case MODE_C_TOP: return "C_top_only";
            case MODE_C_BOTTOM: return "C_bottom_only";
            case MODE_POCKET: return "POCKET";
            default: return "unknown";
        }
    }

    /** 逻辑画布矩形。cw/ch 为逻辑画布尺寸，arT/arB 为两屏画幅（w/h）。 */
    static final class Box {
        final int x, y, w, h;
        Box(int x, int y, int w, int h) { this.x = x; this.y = y; this.w = w; this.h = h; }
    }

    static Box rect(int sid, int cw, int ch, float arT, float arB,
                    int layout, boolean mainBottom, boolean pocketTop) {
        int gap = Math.max(8, Math.round(cw * 0.012f));
        int margin = Math.max(8, Math.round(ch * 0.04f));

        if (layout == MODE_A) {
            int h = Math.max(40, Math.round(Math.min(ch, (cw - gap) / (arT + arB))));
            int tw = Math.max(40, Math.round(h * arT));
            int bw = Math.max(40, Math.round(h * arB));
            int total = tw + bw + gap;
            int x = (cw - total) / 2;
            int y = (ch - h) / 2;
            return sid == TOP ? new Box(x, y, tw, h) : new Box(x + tw + gap, y, bw, h);
        }

        if (layout == MODE_B) {
            boolean topIsMain = !mainBottom;
            int mainSid = topIsMain ? TOP : BOTTOM;
            float arMain = topIsMain ? arT : arB;
            float arSmall = topIsMain ? arB : arT;
            if (sid == mainSid) {
                int h = Math.max(40, ch - margin * 2);
                int w = Math.max(40, Math.round(Math.min(cw - margin * 2f, h * arMain)));
                return new Box((cw - w) / 2, (ch - h) / 2, w, h);
            }
            int w = Math.max(40, Math.round(Math.min(cw * 0.28f, (ch - margin * 2f) * arSmall)));
            int h = Math.max(30, Math.round(w / arSmall));
            return new Box(cw - w - margin, margin, w, h); // 固定右上，压在大屏上
        }

        if (layout == MODE_POCKET) {
            boolean showThis = (pocketTop ? TOP : BOTTOM) == sid;
            if (!showThis) return new Box(0, 0, 0, 0);   // 另一块完全不显示
            float ar = sid == TOP ? arT : arB;
            // 左右各留 18% 做按键区，屏幕在这之间按画幅等比最大化并居中
            int pad = Math.max(60, Math.round(cw * 0.18f));
            int avail = Math.max(80, cw - pad * 2);
            int h = Math.max(40, ch - margin * 2);
            int w = Math.min(avail, Math.round(h * ar));
            h = Math.max(40, Math.round(w / ar));
            return new Box((cw - w) / 2, (ch - h) / 2, w, h);
        }

        if (layout == MODE_C_TOP || layout == MODE_C_BOTTOM) {
            int sidShown = layout == MODE_C_TOP ? TOP : BOTTOM;
            float ar = layout == MODE_C_TOP ? arT : arB;
            if (sid != sidShown) {
                int ph = Math.max(40, Math.round(ch * 0.25f));
                int pw = Math.max(40, Math.round(ph * ar));
                return new Box(cw - pw - margin, ch - ph - margin, pw, ph);
            }
            int h = Math.max(40, ch - margin * 2);
            int w = Math.max(40, Math.round(Math.min(cw - margin * 2f, h * ar)));
            return new Box((cw - w) / 2, (ch - h) / 2, w, h);
        }

        int h = Math.max(40, ch / 2);
        return new Box(0, 0, Math.max(40, cw / 2), h);
    }

    static boolean showsTop(int layout) {
        return layout != MODE_C_BOTTOM;
    }

    static boolean showsBottom(int layout) {
        return layout != MODE_C_TOP;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
