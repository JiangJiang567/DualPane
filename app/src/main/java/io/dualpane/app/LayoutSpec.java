package io.dualpane.app;

import android.content.Context;

/**
 * 兼容层：保留旧类名给设置页/导出面板用，真正的数据源是 {@link DisplayProfile}。
 *
 * 0.1.71 起本类不再持有「竖持参考系」的语义：
 *  - 旧 MODE_LANDSCAPE → A 并排（默认）
 *  - 旧 MODE_PORTRAIT  → B 一大一小（不再是"转竖条"）
 *  - needsRotate() 永远 false：布局不再触发旋转，朝向只认 per-ROM 档
 */
final class LayoutSpec {
    static final int MODE_A = DisplayProfile.MODE_A;
    static final int MODE_B = DisplayProfile.MODE_B;
    static final int MODE_C_TOP = DisplayProfile.MODE_C_TOP;
    static final int MODE_C_BOTTOM = DisplayProfile.MODE_C_BOTTOM;
    static final int MODE_POCKET = DisplayProfile.MODE_POCKET;

    /** 旧常量别名，保证已有调用点编译通过；语义按上面映射。 */
    static final int MODE_LANDSCAPE = MODE_A;
    static final int MODE_PORTRAIT = MODE_B;
    static final int MODE_TOP_ONLY = MODE_C_TOP;
    static final int MODE_BOTTOM_ONLY = MODE_C_BOTTOM;

    private DisplayProfile profile;

    int mode = MODE_A;
    boolean autoOnRemote = true;
    boolean mainBottom = false;

    static LayoutSpec load(Context ctx) {
        LayoutSpec s = new LayoutSpec();
        s.profile = DisplayProfile.load(ctx);
        s.mode = s.profile.layout;
        s.autoOnRemote = s.profile.autoOnRemote;
        s.mainBottom = s.profile.mainBottom;
        return s;
    }

    void save(Context ctx) {
        if (profile == null) profile = new DisplayProfile();
        profile.layout = mode;
        profile.autoOnRemote = autoOnRemote;
        profile.mainBottom = mainBottom;
        profile.save(ctx);
    }

    DisplayProfile profile() {
        if (profile == null) profile = new DisplayProfile();
        profile.layout = mode;
        profile.autoOnRemote = autoOnRemote;
        profile.mainBottom = mainBottom;
        return profile;
    }

    int effectiveMode(int remoteClients) {
        return profile().effectiveLayout(remoteClients);
    }

    /**
     * 横屏原生参考系：布局永远不要求旋转。
     * 内容朝向由 PerGameOrientation / native screen_rotate 单独决定。
     */
    static boolean needsRotate(int mode) {
        return false;
    }

    /** 竖持堆叠本轮不做；主页预览横屏始终横排。 */
    static boolean isStacked(int mode) {
        return false;
    }

    String modeLabel() {
        return modeName(mode);
    }

    static String modeName(int m) {
        return DisplayProfile.name(m);
    }

    static int modeNext(int m) {
        switch (m) {
            case MODE_A: return MODE_B;
            case MODE_B: return MODE_C_TOP;
            case MODE_C_TOP: return MODE_C_BOTTOM;
            case MODE_C_BOTTOM: return MODE_POCKET;
            default: return MODE_A;
        }
    }
}
