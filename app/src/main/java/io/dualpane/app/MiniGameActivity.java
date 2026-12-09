package io.dualpane.app;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * 彩蛋小游戏（0.1.75）：内嵌旧单文件 game.html，加一层虚拟键 + 物理键映射。
 *
 * 布局：上 68% 游戏画面（WebView），下 32% 虚拟键区（左方向 / 右呼吸·爆气·疾行 + Start）。
 * 桥接：JS 调 window.DP.*；成绩由 JS 写 localStorage，也可经 DPBridge.onResult 回传。
 */
public final class MiniGameActivity extends Activity {
    private WebView web;
    private MiniGameMapping mapping;
    private final Set<Integer> heldPhysical = new CopyOnWriteArraySet<>();
    private MiniGameCore miniCore;
    private CoreSource savedCore;

    /** 0.1.101：虚拟键改叠层，布局/拖动/落盘与模拟器共用 KeyPadLayout */
    private KeyPadLayout keyPad;
    private FrameLayout keyLayer;
    private TextView layoutBtn;
    private boolean layoutMode;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("彩蛋小游戏 · 气贯长蛇");
        if (getActionBar() != null) getActionBar().hide();

        mapping = MiniGameMapping.load(this);

        // 0.1.101：叠层结构，和模拟器一致——画面铺满，虚拟键左右贴边压在画面上。
        // 位置/旋转数据走 AdjustBus（与模拟器同一份），方向键与 Start 同名同步。
        AdjustBus.load(this);
        keyPad = new KeyPadLayout(this, msg -> KeyPadLayout.shortToast(this, msg));

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(8, 16, 12));

        // ---- 上：游戏 WebView ----
        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new JsBridge(), "DPBridge");
        web.loadUrl("file:///android_asset/minigame/game.html");
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---- 副屏接入：把 WebView 画面注册成"上屏"帧源，复用现有推流链路 ----
        try {
            savedCore = EmulatorCoreHolder.core();
            miniCore = new MiniGameCore(web);
            EmulatorCoreHolder.set(miniCore);
            MjpegServer srv = MjpegServer.current();
            if (srv != null) {
                srv.attachEmulator(miniCore);
                srv.setKernelInfo("彩蛋小游戏", "气贯长蛇 · 随机关");
            }
            // 副屏默认投上屏（小游戏画面），沿用 RemoteProfile
            RemoteProfile rp = RemoteProfile.get();
            rp.setFromHost(() -> rp.sid = RemoteProfile.SID_TOP);
        } catch (Throwable e) {
            android.util.Log.w("DualPaneMini", "副屏帧源注册失败: " + e);
        }

        // 0.1.101：顶部操作提示条去掉（用户要求）。进游戏时的「玩法说明」面板里仍有一份，
        // 不需要常驻占掉画面高度。

        // ---- 虚拟键层：左右贴边叠在画面上 ----
        keyLayer = buildKeyLayer();
        root.addView(keyLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 空白区域的触摸要能穿透到 WebView，否则游戏手势全被这层吃掉；
        // 只有布局模式下才拦截（拖按键时不该误触游戏）
        keyLayer.setClickable(false);
        keyLayer.setOnTouchListener((v, ev) -> layoutMode);

        buildLayoutToggle(root);
        keyPad.apply();

        setContentView(root);
    }

    // ---- 虚拟键层：外观与位置逻辑与模拟器完全共用（0.1.101） ----

    /**
     * 左右两列贴边：左方向十字，右呼吸 / 爆气 / 疾行 + 暂停 / 退出。
     * 名字与模拟器一致的方向键（dpadP.*）和 Start（startP）会共用位置数据，
     * 所以任一边调完布局，另一边进来就是同步的。
     */
    private FrameLayout buildKeyLayer() {
        FrameLayout layer = new FrameLayout(this);

        // 左：方向十字
        LinearLayout leftCol = new LinearLayout(this);
        leftCol.setOrientation(LinearLayout.VERTICAL);
        leftCol.setGravity(Gravity.CENTER_HORIZONTAL);
        leftCol.addView(reg("dpadP", dpadGrid(60, "dpadP"), 0f), colLp());
        FrameLayout.LayoutParams leftLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        leftLp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        leftLp.setMargins(dp(8), 0, 0, 0);
        layer.addView(leftCol, leftLp);

        // 右：主操作两键 + 系统键
        // 【0.1.205】疾行（DP.boost）不做按钮：用户实测用不上，而且按钮小、拇指要瞄。
        // 现在就是 A=呼吸（按住）、B=爆气（点按），两颗 68dp 方键。
        LinearLayout rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);
        rightCol.setGravity(Gravity.CENTER_HORIZONTAL);

        LinearLayout abRow = new LinearLayout(this);
        abRow.setOrientation(LinearLayout.HORIZONTAL);
        abRow.setGravity(Gravity.CENTER);
        abRow.addView(reg("mg.burst", padKey("B", 64, 64, true,
                () -> js("DP.burst()"), null), 0f), colLp());
        abRow.addView(reg("mg.breath", padKey("A", 64, 64, true,
                () -> js("DP.breathDown()"), () -> js("DP.breathUp()")), 0f), colLp());
        rightCol.addView(abRow, colLp());

        LinearLayout sys = new LinearLayout(this);
        sys.setOrientation(LinearLayout.HORIZONTAL);
        sys.setGravity(Gravity.CENTER);
        sys.addView(reg("startP", padKey("暂停", 52, 44, true,
                () -> js("DP.pause()"), null), 0f), colLp());
        sys.addView(reg("mg.exit", padKey("退出", 52, 44, true,
                null, this::finish), 0f), colLp());
        rightCol.addView(sys, colLp());

        FrameLayout.LayoutParams rightLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rightLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        rightLp.setMargins(0, 0, dp(8), 0);
        layer.addView(rightCol, rightLp);

        noClip(layer);
        return layer;
    }

    private View reg(String name, View v, float baseRot) {
        return keyPad.reg(name, v, baseRot);
    }

    private GridLayout dpadGrid(int cell, String prefix) {
        GridLayout g = new GridLayout(this);
        g.setColumnCount(3);
        g.setRowCount(3);
        g.addView(reg(prefix + ".up", padKey("▲", cell, cell, true,
                () -> js("DP.dir('up')"), null), 0f), cellLp(1, 0, cell));
        g.addView(reg(prefix + ".left", padKey("◀", cell, cell, true,
                () -> js("DP.dir('left')"), null), 0f), cellLp(0, 1, cell));
        g.addView(reg(prefix + ".right", padKey("▶", cell, cell, true,
                () -> js("DP.dir('right')"), null), 0f), cellLp(2, 1, cell));
        g.addView(reg(prefix + ".down", padKey("▼", cell, cell, true,
                () -> js("DP.dir('down')"), null), 0f), cellLp(1, 2, cell));
        return g;
    }

    private GridLayout.LayoutParams cellLp(int col, int row, int cell) {
        GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                GridLayout.spec(row), GridLayout.spec(col));
        lp.width = dp(cell);
        lp.height = dp(cell);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        return lp;
    }

    private LinearLayout.LayoutParams colLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        return lp;
    }

    /**
     * 一颗虚拟键：外观统一走 KeyPadSkin。
     * down 为空表示只认抬起（退出这类误触代价高的键），up 为空表示只认按下。
     */
    private TextView padKey(String label, int wDp, int hDp, boolean round,
                            Runnable down, Runnable up) {
        TextView b = KeyPadSkin.make(this, label, wDp, hDp, round);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(wDp), dp(hDp));
        lp.setMargins(dp(2), 0, dp(2), 0);
        b.setLayoutParams(lp);
        b.setOnTouchListener((v, ev) -> {
            if (layoutMode) return keyPad.onTouch(v, (String) v.getTag(), ev);
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    KeyPadSkin.press(b, true);
                    if (down != null) down.run();
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    KeyPadSkin.press(b, false);
                    if (up != null) up.run();
                    return true;
                default:
                    return true;
            }
        });
        return b;
    }

    private void noClip(View v) {
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            g.setClipChildren(false);
            g.setClipToPadding(false);
            for (int i = 0; i < g.getChildCount(); i++) noClip(g.getChildAt(i));
        }
    }

    /** 左上角小按钮：进入/退出布局模式（长按按键可拖动，松手即落盘） */
    private void buildLayoutToggle(FrameLayout root) {
        layoutBtn = new TextView(this);
        layoutBtn.setText("布局");
        layoutBtn.setTextColor(Color.parseColor("#CCFFFFFF"));
        layoutBtn.setTextSize(11f);
        layoutBtn.setGravity(Gravity.CENTER);
        layoutBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(8));
        bg.setColor(Color.parseColor("#99000000"));
        bg.setStroke(Math.max(1, dp(1)), Color.parseColor("#66FFFFFF"));
        layoutBtn.setBackground(bg);
        layoutBtn.setOnClickListener(v -> toggleLayoutMode());
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.setMargins(dp(8), dp(6), 0, 0);
        root.addView(layoutBtn, lp);
    }

    private void toggleLayoutMode() {
        layoutMode = !layoutMode;
        keyPad.setMode(layoutMode);
        if (layoutBtn != null) {
            layoutBtn.setText(layoutMode ? "布局 ON" : "布局");
            layoutBtn.setTextColor(Color.parseColor(layoutMode ? "#FF7CFF9B" : "#CCFFFFFF"));
        }
        KeyPadLayout.shortToast(this, layoutMode
                ? "布局模式：长按按键后拖动，松手保存（与模拟器同步）"
                : "布局模式已关闭");
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---- JS 调用 ----
    private void js(String expr) {
        web.evaluateJavascript("javascript:" + expr, null);
    }

    /** 物理键：走映射表 → JS 桥，按住类键做去重（按下沿触发一次 down/up） */
    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        // 录制模式：先截获按键（含 Esc 取消），不进游戏
        if (recording != null && ev.getAction() == KeyEvent.ACTION_DOWN) {
            String nm = recording;
            recording = null;
            if (ev.getKeyCode() != KeyEvent.KEYCODE_ESCAPE) {
                mapping.bind(nm, ev.getKeyCode());
                mapping.save(this);
                Toast.makeText(this, nm + " → " + KeyEvent.keyCodeToString(ev.getKeyCode()), Toast.LENGTH_SHORT).show();
            }
            return true;
        }
        if (MiniGameMapping.isPhysical(ev)) {
            int act = mapping.actionFor(ev);
            if (act != 0) {
                boolean down = ev.getAction() == KeyEvent.ACTION_DOWN;
                int code = ev.getKeyCode();
                if (down && !heldPhysical.contains(code)) {
                    heldPhysical.add(code);
                    fireAction(act, true);
                } else if (!down && heldPhysical.contains(code)) {
                    heldPhysical.remove(code);
                    fireAction(act, false);
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(ev);
    }

    private void fireAction(int act, boolean down) {
        switch (act) {
            case MiniGameMapping.UP: if (down) js("DP.dir('up')"); break;
            case MiniGameMapping.DOWN: if (down) js("DP.dir('down')"); break;
            case MiniGameMapping.LEFT: if (down) js("DP.dir('left')"); break;
            case MiniGameMapping.RIGHT: if (down) js("DP.dir('right')"); break;
            case MiniGameMapping.BREATH:
                js(down ? "DP.breathDown()" : "DP.breathUp()"); break;
            case MiniGameMapping.BURST: if (down) js("DP.burst()"); break;
            case MiniGameMapping.BOOST: js(down ? "DP.boost(true)" : "DP.boost(false)"); break;
            case MiniGameMapping.PAUSE: if (down) js("DP.pause()"); break;
            default: break;
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        js("DP.boost(false)");
    }

    /** 退出时恢复原来的内核帧源，避免影响之后载入 ROM */
    private void restoreCore() {
        if (miniCore == null) return;
        miniCore.close();
        try {
            EmulatorCoreHolder.set(savedCore);
            MjpegServer srv = MjpegServer.current();
            if (srv != null) {
                srv.attachEmulator(savedCore);
                srv.setKernelInfo("", "");
            }
        } catch (Throwable ignored) {
        }
        miniCore = null;
    }

    @Override
    public void onBackPressed() {
        restoreCore();
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        restoreCore();
        super.onDestroy();
    }

    /** 键位设置面板：列表 + 点按录制（复用 3DS 按键映射页的交互，动作集换成小游戏的） */
    private void showKeyMap() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(20), dp(16), dp(20), dp(16));
        TextView t = new TextView(this);
        t.setText("按键设置（点动作后按新键，Esc 取消）");
        t.setTextColor(Color.rgb(240, 192, 96));
        t.setTextSize(16);
        panel.addView(t);
        for (String name : MiniGameMapping.NAMES) {
            Button b = new Button(this);
            final String nm = name;
            b.setText(name + "：" + mapping.boundKeys(name));
            b.setOnClickListener(v -> {
                recording = nm;
                Toast.makeText(this, "按一个键绑定到「" + nm + "」…", Toast.LENGTH_SHORT).show();
            });
            panel.addView(b);
        }
        Button reset = new Button(this);
        reset.setText("恢复默认");
        reset.setOnClickListener(v -> { mapping.reset(this); showKeyMap(); });
        panel.addView(reset);
        new android.app.AlertDialog.Builder(this)
                .setTitle("小游戏键位")
                .setView(panel)
                .setPositiveButton("关闭", null)
                .show();
    }
    private String recording; // 正在录制的动作名

    private void showScores() {
        web.evaluateJavascript("javascript:(function(){var a=JSON.parse(DP.getScores());" +
                "var s='坚持时间排行\\n';if(!a.length)s+='暂无成绩';else a.forEach(function(r,i){" +
                "s+=(i+1)+'. '+Math.floor(r.t/1000)+'秒 / '+r.l+'节\\n';});alert(s);})()", null);
    }

    /** JS → Android 桥：成绩回执 + 主页的「键位」入口（0.1.101） */
    private final class JsBridge {
        @JavascriptInterface
        public void onResult(String json) {
            android.util.Log.i("DualPaneMini", "result=" + json);
        }

        /**
         * 主页「键位」按钮：录物理键 → 小游戏动作。
         * 这个必须在 Android 侧做（要截获 KeyEvent），所以从 JS 回调过来。
         */
        @JavascriptInterface
        public void openKeyMap() {
            runOnUiThread(() -> showKeyMap());
        }
    }
}
