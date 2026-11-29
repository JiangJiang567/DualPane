package io.dualpane.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 0.1.68：按 ROM（title id）记忆画面朝向。
 *
 * 为什么需要它：3DS 各游戏的 framebuffer 朝向约定不统一——绝大多数（含节奏天国）
 * 是横屏内容，直接正立显示即可；个别竖排游戏需要转 90° 才对。全局一个旋转档
 * 服务不了两类游戏，所以按 title id 各记一份。
 *
 * 档位与 {@link Emulator3DS#setScreenRotate(int)} 一致：
 *   0 不转（默认，横屏游戏） / 1 顺时针 / 2 逆时针 / 3 自动（等同不转，保留兼容旧档）
 */
final class PerGameOrientation {
    private static final String PREF = "dp_orientation_by_game";
    private static final int DEFAULT = 0; // 默认横屏、不转

    /** 从未为这颗 ROM 存过偏好时返回 Integer.MIN_VALUE，调用方据此决定是否下发。 */
    static int get(Context ctx, String programId) {
        if (programId == null || programId.equals("0000000000000000")) return Integer.MIN_VALUE;
        SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        if (!p.contains(programId)) return Integer.MIN_VALUE;
        return p.getInt(programId, DEFAULT);
    }

    static void set(Context ctx, String programId, int mode) {
        if (programId == null || programId.equals("0000000000000000")) return;
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putInt(programId, mode).apply();
    }

    static boolean has(Context ctx, String programId) {
        return get(ctx, programId) != Integer.MIN_VALUE;
    }

    static void clear(Context ctx, String programId) {
        if (programId == null) return;
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .remove(programId).apply();
    }

    static String label(int mode) {
        switch (mode) {
            case 1: return "顺时针90°";
            case 2: return "逆时针90°";
            case 3: return "自动(不转)";
            default: return "不转(横屏默认)";
        }
    }
}
