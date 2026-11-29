package io.dualpane.app;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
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
    private TextView statusText;
    private MiniGameCore miniCore;
    private CoreSource savedCore;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("彩蛋小游戏 · 气贯长蛇");
        if (getActionBar() != null) getActionBar().hide();

        mapping = MiniGameMapping.load(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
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
        root.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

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

        // ---- 状态条 ----
        statusText = new TextView(this);
        statusText.setTextColor(Color.rgb(200, 225, 210));
        statusText.setTextSize(12);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(8, 4, 8, 4);
        statusText.setBackgroundColor(Color.rgb(18, 32, 25));
        statusText.setText("方向=十字键/WASD · 呼吸=A/Space · 爆气=B/X · 疾行=Shift · 暂停=Esc/Start（可在下方「键位」改）");
        root.addView(statusText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- 下：虚拟键区 ----
        root.addView(buildControls(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    /** 虚拟键区：左方向十字 + 右三键（呼吸/爆气/疾行）+ Start 暂停 + 三个功能键 */
    private View buildControls() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(dp(8), dp(6), dp(8), dp(10));
        bar.setBackgroundColor(Color.rgb(14, 26, 20));

        // 左：方向十字
        LinearLayout dpad = new LinearLayout(this);
        dpad.setOrientation(LinearLayout.VERTICAL);
        dpad.setGravity(Gravity.CENTER);
        LinearLayout rowU = row();
        rowU.addView(space());
        rowU.addView(holdBtn("▲", 52, v -> js("DP.dir('up')")));
        rowU.addView(space());
        LinearLayout rowM = row();
        rowM.addView(holdBtn("◀", 52, v -> js("DP.dir('left')")));
        rowM.addView(space(14));
        rowM.addView(holdBtn("▶", 52, v -> js("DP.dir('right')")));
        LinearLayout rowD = row();
        rowD.addView(space());
        rowD.addView(holdBtn("▼", 52, v -> js("DP.dir('down')")));
        rowD.addView(space());
        dpad.addView(rowU); dpad.addView(rowM); dpad.addView(rowD);
        bar.addView(dpad, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 右：呼吸 / 爆气 / 疾行（用户定稿三键）+ Start
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setGravity(Gravity.CENTER);
        LinearLayout keys = row();
        keys.setGravity(Gravity.CENTER);
        keys.addView(holdBtn("呼吸", 74,
                v -> js("DP.breathDown()"), v -> js("DP.breathUp()")));
        keys.addView(tapBtn("爆气", 68, v -> js("DP.burst()")));
        keys.addView(holdBtn("疾行", 68,
                v -> js("DP.boost(true)"), v -> js("DP.boost(false)")));
        right.addView(keys);
        LinearLayout keys2 = row();
        keys2.setGravity(Gravity.CENTER);
        keys2.addView(tapBtn("Start", 62, v -> js("DP.pause()")));
        keys2.addView(tapBtn("键位", 62, v -> showKeyMap()));
        keys2.addView(tapBtn("说明", 62, v -> js("DP.showHelp()")));
        keys2.addView(tapBtn("排行", 62, v -> showScores()));
        keys2.addView(tapBtn("退出", 62, v -> finish()));
        right.addView(keys2);
        bar.addView(right, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 2f));
        return bar;
    }

    // ---- 按钮工厂 ----
    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER);
        return r;
    }
    private View space() { return space(52); }
    private View space(int w) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(w), dp(52)));
        return v;
    }
    private Button tapBtn(String label, int sizeDp, View.OnClickListener tap) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(13);
        b.setTextColor(Color.rgb(235, 250, 240));
        b.setBackground(circleDrawable(Color.rgb(38, 78, 110)));
        int s = dp(sizeDp);
        b.setLayoutParams(new LinearLayout.LayoutParams(s, dp(48)));
        b.setOnClickListener(tap);
        return b;
    }
    /** 按住型：down/up 分别触发（呼吸/疾行/方向），松手立刻停 */
    private Button holdBtn(String label, int sizeDp, View.OnClickListener down) {
        return holdBtn(label, sizeDp, down, null);
    }
    private Button holdBtn(String label, int sizeDp, final View.OnClickListener down, final View.OnClickListener up) {
        Button b = tapBtn(label, sizeDp, null);
        b.setOnTouchListener((v, ev) -> {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) { down.onClick(v); return true; }
            if ((a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) && up != null) {
                up.onClick(v); return true;
            }
            return true;
        });
        return b;
    }
    private android.graphics.drawable.Drawable circleDrawable(int color) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        d.setColor(color);
        d.setStroke(dp(1), Color.rgb(90, 140, 120));
        return d;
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

    /** JS → Android 成绩回执（可选，当前仅日志；主成绩在 localStorage） */
    private final class JsBridge {
        @JavascriptInterface
        public void onResult(String json) {
            android.util.Log.i("DualPaneMini", "result=" + json);
        }
    }
}
