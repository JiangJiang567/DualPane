package io.dualpane.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 【0.1.205】主机手柄模式的两档布局。
 *
 * 只有两档，不按内核造多套：
 *   STANDARD 标准 —— 十字 + L/R + Select/Start + ABXY（NDS/3DS/GBA/SFC/街机用）
 *   SIMPLE   简易 —— 十字 + B/A + Select/Start（FC/NES 与内置小游戏够用）
 *
 * 档位按内核（SystemDef 的 id）各记一份：在 FC 里选了简易，进 NDS 仍是标准。
 * 主界面（小游戏）用 "mini" 这个 key，跟 FC 一样默认简易。
 */
final class PadPreset {

    static final int STANDARD = 0;
    static final int SIMPLE = 1;

    /** 主界面小游戏用的系统 key */
    static final String SYS_MINI = "mini";

    private static final String PREF = "dp_pad";
    private static final String BASE = "preset.";

    private PadPreset() {
    }

    /** 该内核的默认档：FC/NES/小游戏是简易，其余标准 */
    static int defaultFor(String sys) {
        if (sys == null) return STANDARD;
        String s = sys.toLowerCase(java.util.Locale.ROOT);
        if (s.contains("nes") || s.equals("fc") || s.contains("fc")
                || SYS_MINI.equals(s)) {
            return SIMPLE;
        }
        return STANDARD;
    }

    /** 读：没存过就回落到该内核的默认档 */
    static int get(Context c, String sys) {
        SharedPreferences p = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String k = key(sys);
        // 【0.1.233】SFC 出厂默认固定「标准」：早期在 SFC 里点过「简易」的机器（简易缺 X/Y/L/R，
        // SFC 根本玩不了）会被老值卡住，这里一次性拉回标准；之后用户再手动切简易就照记，不再干预。
        if ("snes".equals(k) && !p.getBoolean("migSnesStd", false)) {
            p.edit().putInt(BASE + k, STANDARD).putBoolean("migSnesStd", true).apply();
        }
        int v = p.getInt(BASE + k, -1);
        return (v == STANDARD || v == SIMPLE) ? v : defaultFor(sys);
    }

    static void set(Context c, String sys, int v) {
        SharedPreferences p = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        p.edit().putInt(BASE + key(sys), v == SIMPLE ? SIMPLE : STANDARD).apply();
    }

    static String label(int v) {
        return v == SIMPLE ? "简易" : "标准";
    }

    private static String key(String sys) {
        String s = (sys == null || sys.isEmpty()) ? "global" : sys
                .toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", "_");
        return s;
    }
}
