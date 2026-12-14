package io.dualpane.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * 【0.1.265】NDS 渲染档：按设备性能自动选「GL 2x」还是「软渲染 1x」。
 *
 * 起因（0.1.264 真机判别实验，数据见 docs/待办清单.md）：
 *   GL 1x 内核 12~13ms、60fps，回拷 0.2ms —— 和软渲染 1x 打平；
 *   GL 2x 内核 22~29ms、33~47fps —— 多出来的 9~16ms 全在「4 倍像素的填充/合成」上，
 *   跟回拷同步等待无关（改异步回拷最多省 1ms，不够）。
 * 所以「2x 撑不撑得住」只取决于这台机器的 GPU 填充率，和 CPU 几乎无关：
 *   旗舰机（填充快 3~5 倍）→ 2x 只多 2~4ms，能 60fps，还能拿 3D 边缘的真实细节；
 *   中低端机（本测试机 PLD110）→ 2x 必掉到 30~45fps，软渲染 1x 才是最优。
 *
 * 因此不再写死一个倍率，而是：
 *   自动（默认）= 首次在这台设备上跑 NDS 时用 GL 2x 试 4 秒，测 PerfProbe 的内核 p50 与 fps，
 *                撑得住就记 tier=1（以后都 2x），撑不住记 tier=2（以后都软 1x）并自动重载；
 *   画质优先   = 永远 GL + 用户自己选的倍率（老行为）；
 *   帧率优先   = 永远软渲染 1x。
 * 档位按「SoC 型号 + 机型 + 系统版本」缓存，一次测量管终身，换手机才重测。
 */
final class NdsAutoTier {
    static final int MODE_AUTO = 0;
    static final int MODE_QUALITY = 1;
    static final int MODE_FPS = 2;

    /** 缓存档位：0 = 还没测过，1 = 这台机 GL 2x 稳 60fps，2 = 只能软 1x */
    static final int TIER_UNKNOWN = 0;
    static final int TIER_GL2X = 1;
    static final int TIER_SOFT1X = 2;

    /** 探针判定门槛：内核 p50 超过这个就别指望 2x（1x 档实测 12~13ms，2x 档 22~29ms） */
    static final long PROBE_CORE_LIMIT_US = 14_000L;
    /** 帧率门槛（×10）：低于 56fps 就算掉帧 */
    static final long PROBE_FPS_LIMIT_10 = 560L;

    private NdsAutoTier() {
    }

    private static SharedPreferences p(Context c) {
        return c.getSharedPreferences("dualpane_nds", Context.MODE_PRIVATE);
    }

    /** 设备指纹：SoC + 机型 + 系统大版本。驱动随系统更新，所以版本号要进键。 */
    static String deviceKey() {
        String soc;
        if (Build.VERSION.SDK_INT >= 31) {
            soc = Build.SOC_MODEL == null ? "" : Build.SOC_MODEL;
        } else {
            soc = Build.HARDWARE == null ? "" : Build.HARDWARE;
        }
        if (soc.isEmpty() || "unknown".equals(soc)) soc = Build.HARDWARE == null ? "?" : Build.HARDWARE;
        return soc + "|" + (Build.DEVICE == null ? "?" : Build.DEVICE)
                + "|" + Build.MANUFACTURER + " " + Build.MODEL
                + "|sdk" + Build.VERSION.SDK_INT;
    }

    static int mode(Context c) {
        int m = p(c).getInt("ndsmode", MODE_AUTO);
        return (m < MODE_AUTO || m > MODE_FPS) ? MODE_AUTO : m;
    }

    static void setMode(Context c, int m) {
        p(c).edit().putInt("ndsmode", m).apply();
    }

    /** 本机已测档位；设备换了（或还没测）返回 TIER_UNKNOWN */
    static int tier(Context c) {
        SharedPreferences sp = p(c);
        String dev = sp.getString("ndstierdev", "");
        if (!deviceKey().equals(dev)) return TIER_UNKNOWN;
        int t = sp.getInt("ndstier", TIER_UNKNOWN);
        return (t == TIER_GL2X || t == TIER_SOFT1X) ? t : TIER_UNKNOWN;
    }

    static void setTier(Context c, int t) {
        p(c).edit().putInt("ndstier", t).putString("ndstierdev", deviceKey()).apply();
    }

    /**
     * 清掉这台机的测量结果（设置页长按）：下次载入 NDS 重新测一遍。
     *
     * 【0.1.266】模式一起退回「自动」。只清档位不致命，但如果用户是在「保持 2x」之后
     * 长按（那时模式被锁成画质优先），单清档位不会重新探测 —— 提示说「会重新测一遍」
     * 却测不了。长按的语义就是「我想重新测」，所以顺手把模式也归位。
     */
    static void clear(Context c) {
        p(c).edit().remove("ndstier").remove("ndstierdev").remove("ndsarmed")
                .remove("ndsmode").apply();
    }

    /**
     * 探针待跑标记。载入时「自动档 + 本机还没测」才置位，游戏画面起来后由
     * EmulatorActivity 消耗掉；判定完立刻清位，避免每次进游戏都重测。
     */
    static boolean armed(Context c) {
        return p(c).getBoolean("ndsarmed", false);
    }

    static void setArmed(Context c, boolean on) {
        p(c).edit().putBoolean("ndsarmed", on).apply();
    }

    static String modeLabel(Context c) {
        switch (mode(c)) {
            case MODE_QUALITY: return "画质优先";
            case MODE_FPS: return "帧率优先";
            default: {
                int t = tier(c);
                if (t == TIER_GL2X) return "自动（本机 2x）";
                if (t == TIER_SOFT1X) return "自动（本机 1x 软）";
                return "自动";
            }
        }
    }
}
