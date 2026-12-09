package io.dualpane.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 【0.1.209】纯手柄：本机不跑内核，只当另一台主机的虚拟手柄。
 *
 * 和浏览器 `pad` 页是同一份语义：POST /api/key，cid=padN，掩码位与内核一致
 * （A=1 B=2 SELECT=4 START=8 RIGHT=16 LEFT=32 UP=64 DOWN=128）。
 * 区别在于这里是个真 Activity：全屏、常亮、不经过浏览器底栏，手指按下去就是一次网络包。
 *
 * 为什么不做成"连上就发 60Hz"：只在掩码变化时发（并做 12ms 合并），
 * 静默时零流量 —— 局域网里一次按键 1 个包，延迟才是最小的一档。
 */
public class PadClientActivity extends Activity {

    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_SLOT = "slot";

    private static final String PREFS = "dp_pad_client";
    private static final String KEY_HOST = "host";
    private static final String KEY_SLOT = "slot";

    private static final int A = 1;
    private static final int B = 1 << 1;
    private static final int SELECT = 1 << 2;
    private static final int START = 1 << 3;
    private static final int RIGHT = 1 << 4;
    private static final int LEFT = 1 << 5;
    private static final int UP = 1 << 6;
    private static final int DOWN = 1 << 7;

    private String host = "";
    private int slot = 1;

    private int mask;
    private int lastSent = -1;
    private final AtomicBoolean pending = new AtomicBoolean(false);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor();

    private TextView status, slotBtn;

    // ---- 记住地址与席位：下次进来直接回填，别让用户每次输 IP ----

    static String host(Context c) {
        return c.getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_HOST, "");
    }

    static int slot(Context c) {
        return c.getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_SLOT, 1);
    }

    static void save(Context c, String h, int s) {
        SharedPreferences.Editor e = c.getSharedPreferences(PREFS, MODE_PRIVATE).edit();
        e.putString(KEY_HOST, h).putInt(KEY_SLOT, s).apply();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        host = getIntent().getStringExtra(EXTRA_HOST);
        if (host == null || host.trim().isEmpty()) host = host(this);
        host = host.trim();
        slot = getIntent().getIntExtra(EXTRA_SLOT, slot(this));
        if (slot < 1 || slot > Devices.MAX_SLOT) slot = 1;

        setContentView(buildUi());

        // 一进来先把手里的键全部松开，避免上一次残留的掩码把别人按着的键清掉
        send(0, true);
    }

    @Override
    protected void onStop() {
        super.onStop();
        mask = 0;
        send(0, true);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        net.shutdownNow();
    }

    // ---------------------------------------------------------------- 界面

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(10, 12, 15));

        // 左：十字；右：A/B + Start/Select。整体贴边，中间留空（手柄握持时拇指落点）
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(10), dp(10), dp(10));
        FrameLayout.LayoutParams rowLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        rowLp.topMargin = dp(44);
        root.addView(row, rowLp);

        row.addView(buildDpad(), new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(buildRight(), new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // 顶栏：地址 / 席位 / 退出。透明底，不抢画面
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(10), dp(6), dp(10), dp(6));
        bar.setBackgroundColor(Color.parseColor("#CC12171D"));

        status = new TextView(this);
        status.setTextSize(11f);
        status.setTextColor(Color.parseColor("#9FB0C0"));
        status.setText("手柄 · " + host + " · 连接中");
        bar.addView(status, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        slotBtn = key("P" + slot, 0, 44, 30, false);
        slotBtn.setTextColor(Color.parseColor("#CFEBC8"));
        slotBtn.setOnClickListener(v -> switchSlot());
        bar.addView(slotBtn);

        TextView exit = key("✕ 退出", 0, 62, 30, false);
        exit.setOnClickListener(v -> finish());
        bar.addView(exit);

        root.addView(bar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(40)));
        return root;
    }

    private View buildDpad() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setGravity(Gravity.CENTER);

        int s = dp(74);
        v.addView(rowOf(null, key("▲", UP, 74, 74, true), null, s));
        v.addView(rowOf(key("◀", LEFT, 74, 74, true), spacer(dp(8)), key("▶", RIGHT, 74, 74, true), s));
        v.addView(rowOf(null, key("▼", DOWN, 74, 74, true), null, s));
        return v;
    }

    private View buildRight() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setGravity(Gravity.CENTER);

        LinearLayout pair = new LinearLayout(this);
        pair.setOrientation(LinearLayout.HORIZONTAL);
        pair.setGravity(Gravity.CENTER);
        pair.addView(key("B", B, 78, 78, true));
        pair.addView(spacer(dp(6)));
        pair.addView(key("A", A, 78, 78, true));
        v.addView(pair);

        LinearLayout sys = new LinearLayout(this);
        sys.setOrientation(LinearLayout.HORIZONTAL);
        sys.setGravity(Gravity.CENTER);
        sys.addView(key("SELECT", SELECT, 66, 36, false));
        sys.addView(key("START", START, 66, 36, false));
        LinearLayout.LayoutParams sysLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sysLp.topMargin = dp(10);
        v.addView(sys, sysLp);
        return v;
    }

    private View rowOf(View left, View mid, View right, int h) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER);
        r.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, h));
        r.addView(left == null ? spacer(h) : left);
        r.addView(mid);
        r.addView(right == null ? spacer(h) : right);
        return r;
    }

    private View spacer(int px) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(px, px));
        return v;
    }

    /** 一个可按键：bit=0 表示纯按钮（顶栏那些，不参与掩码） */
    private TextView key(String label, final int bit, int w, int h, boolean round) {
        final TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(bit == 0 ? 11f : (round ? 22f : 13f));
        t.setTextColor(Color.parseColor("#E6EDF3"));
        t.setGravity(Gravity.CENTER);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, bg("#4A3E1A", "#8C7A2A"));
        sld.addState(new int[]{}, bg("#1B2229", "#2C3642"));
        t.setBackground(sld);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(w), dp(h));
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        t.setLayoutParams(lp);

        if (bit != 0) {
            t.setOnTouchListener((v, e) -> {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        v.setPressed(true);
                        setBit(bit, true);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        setBit(bit, false);
                        return true;
                    default:
                        return true;
                }
            });
        }
        return t;
    }

    private GradientDrawable bg(String fill, String stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.parseColor(fill));
        g.setCornerRadius(dp(12));
        g.setStroke(dp(1), Color.parseColor(stroke));
        return g;
    }

    // ---------------------------------------------------------------- 输入

    private void setBit(int bit, boolean on) {
        int now;
        synchronized (this) {
            now = on ? (mask | bit) : (mask & ~bit);
            if (now == mask) return;
            mask = now;
        }
        send(now, false);
    }

    private void switchSlot() {
        send(0, true);                       // 先松开旧席位，否则新席位上会带着旧键
        slot = slot == 1 ? 2 : 1;
        lastSent = -1;
        save(this, host, slot);
        slotBtn.setText("P" + slot);
        send(mask, true);
    }

    /**
     * 发一次掩码。12ms 内的连续变化合并成一包（快速连点时不会打出一串包），
     * 但按下/抬起的第一下必须立刻走，不能等合并窗口。
     */
    private void send(int m, boolean immediate) {
        if (!immediate) {
            if (pending.getAndSet(true)) return;
            ui.postDelayed(() -> {
                pending.set(false);
                doSend(mask);
            }, 12);
            return;
        }
        doSend(m);
    }

    private void doSend(int m) {
        if (m == lastSent) return;
        lastSent = m;
        final String cid = "pad" + slot;
        final int value = m;
        net.execute(() -> {
            boolean ok = post(cid, value);
            ui.post(() -> {
                if (status == null) return;
                status.setText((ok ? "手柄 · " : "连不上 · ") + host + " · P" + slot
                        + " · 掩码 " + value);
                if (!ok) Toast.makeText(PadClientActivity.this,
                        "连不上 " + host, Toast.LENGTH_SHORT).show();
            });
        });
    }

    private boolean post(String cid, int m) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://" + host + "/api/key").openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(1200);
            c.setReadTimeout(1200);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            byte[] body = ("cid=" + cid + "&mask=" + m).getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = c.getOutputStream()) {
                os.write(body);
            }
            return c.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
