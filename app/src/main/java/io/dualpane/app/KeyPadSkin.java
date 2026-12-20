package io.dualpane.app;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.TextView;

/**
 * 虚拟按键统一皮肤（0.1.101）。
 *
 * 模拟器（EmulatorActivity）与内置小游戏（MiniGameActivity）共用同一份外观，
 * 避免两处各写一套颜色/圆角/字号——之前小游戏是蓝色正圆、模拟器是深灰胶囊，
 * 看着像两个不同的 app。改这里一处，两边一起变。
 */
final class KeyPadSkin {

    /** 常态底色：深蓝灰、七成不透明，压在游戏画面上不刺眼 */
    static final String BG = "#B31B2129";
    /** 按下底色：偏绿，给明确的按下反馈（小游戏原来完全靠系统 ripple） */
    static final String BG_DOWN = "#C33E6B4A";
    static final String STROKE = "#FF8FA6B8";
    static final float TEXT_SP = 15f;
    /** 长标签（Select/Start/上屏）用的小字号：34dp 宽装得下，不会压到邻键 */
    static final float TEXT_SP_LONG = 9f;

    // ---- 默认间距（0.1.102）----
    // 原来网格 cell 只有 1dp 边距，相邻两键实际只隔 2dp（约 0.3mm），
    // 30dp 的小键这么挤，按 A 很容易带到 B。这里统一给足间距，两边共用同一份数值。
    /** 网格里每个键四周留的空白：相邻键之间的净间距 = 2 倍 */
    static final int CELL_MARGIN_DP = 4;
    /** 同一列里上下两块之间的间距（L → 摇杆 → 十字）。
     * 14dp 是实测出来的下限：Select/Start 行与下面的 ABXY 网格之间，
     * X 键正好在 Select/Start 正下方，间距小于 12dp 时两个圆的边缘就会碰上。 */
    static final int ROW_GAP_DP = 14;
    /** 并排一对键之间的净间距（Select | Start）。
     * 【1.0.1 复核】6dp 太窄：46dp 的键净距只有 1.5mm 左右，连按「开始/选择」时
     * 指腹一压就是两颗同时触发。抬到 10dp（≈2.6mm），行宽只多 4dp，右列宽度由 ABXY 网格决定，不会被撑开。 */
    static final int PAIR_GAP_DP = 10;

    /**
     * 3×3 网格（十字/ABXY）的总边长 = 3 个键 + 每格两侧各 CELL_MARGIN_DP。
     * 给容器明确高度，别让 GridLayout 的 WRAP_CONTENT 自己去算 ——
     * 之前按内容测量算矮了，下面的键就压上来了。
     */
    static int gridDp(int cellDp) {
        return 3 * (cellDp + 2 * CELL_MARGIN_DP);
    }

    private KeyPadSkin() {
    }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable shape(Context c, boolean round, boolean down) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(dp(c, round ? 24 : 8));
        d.setColor(Color.parseColor(down ? BG_DOWN : BG));
        d.setStroke(Math.max(1, dp(c, 1)), Color.parseColor(STROKE));
        return d;
    }

    /** 造一颗键：外观统一，尺寸由 wDp/hDp 给，布局参数留给调用方（容器类型不同）。 */
    static TextView make(Context c, String label, int wDp, int hDp, boolean round) {
        TextView b = new TextView(c);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        // 字号按标签长度自适应：Select/Start/上屏 这类长标签在 34dp 的键里用 15sp 会溢出到
        // 相邻按键（真机上 Select 和 Start 的文字直接叠在一起）。统一在这里降字号，
        // 调用方不用各自处理，模拟器与小游戏也就不会再出现字号不一致。
        b.setTextSize(label != null && label.length() > 2 ? TEXT_SP_LONG : TEXT_SP);
        b.setSingleLine(true);
        b.setIncludeFontPadding(false);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(c, 1), 0, dp(c, 1), 0);
        b.setBackground(shape(c, round, false));
        b.setLayoutParams(new android.view.ViewGroup.LayoutParams(dp(c, wDp), dp(c, hDp)));
        return b;
    }

    /** 按下 / 抬起：只换底色，圆角与描边保持不变。 */
    static void press(TextView v, boolean down) {
        if (v == null) return;
        Drawable d = v.getBackground();
        if (d instanceof GradientDrawable) {
            ((GradientDrawable) d).setColor(Color.parseColor(down ? BG_DOWN : BG));
        }
    }
}
