package io.dualpane.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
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
    // 【0.1.218】标准布局要用的四个键：位定义与主机 EmulatorActivity/InputMapping 一致
    private static final int R = 1 << 8;
    private static final int L = 1 << 9;
    private static final int X = 1 << 10;
    private static final int Y = 1 << 11;

    private String host = "";
    private int slot = 1;

    private int mask;
    private int lastSent = -1;
    private final AtomicBoolean pending = new AtomicBoolean(false);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor();

    private TextView status, slotBtn, layoutBtn;
    /** 【0.1.218】纯手柄也要能切标准布局（ABXY + L/R），默认简易 */
    private boolean standard;
    private FrameLayout padBox;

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

        // 按键区单独装一层：切布局时整层重建，顶栏不动
        padBox = new FrameLayout(this);
        FrameLayout.LayoutParams boxLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        boxLp.topMargin = dp(44);
        root.addView(padBox, boxLp);
        rebuildPads();

        // 顶栏：地址 / 布局 / 席位 / 退出。透明底，不抢画面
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

        // 【0.1.218】切换标准布局的快捷键：顶栏一颗，和席位/退出同排
        layoutBtn = key(standard ? "标准" : "简易", 0, 52, 30, false);
        layoutBtn.setTextColor(Color.parseColor("#CFEBC8"));
        layoutBtn.setOnClickListener(v -> {
            standard = !standard;
            layoutBtn.setText(standard ? "标准" : "简易");
            send(0, true);                 // 换布局先松键，别把旧掩码留在主机上
            rebuildPads();
        });
        bar.addView(layoutBtn);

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

    /** 布局重建：简易 = 方向 + B/A；标准 = 方向 + L/R + ABXY */
    private void rebuildPads() {
        if (padBox == null) return;
        padBox.removeAllViews();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(10), dp(10), dp(10));
        row.addView(buildLeft(), new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(buildRight(), new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        padBox.addView(row, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private View buildLeft() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setGravity(Gravity.CENTER);
        if (standard) {
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER);
            head.addView(key("L", L, 78, 38, false));
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            hlp.bottomMargin = dp(8);
            v.addView(head, hlp);
        }
        // 【0.1.218】原来是四个分开的方键，拇指从一颗滑到另一颗会断。
        // 换成一块连贯十字盘：按住落点定方向，滑到别的方向就实时换向，抬手清零。
        v.addView(new DpadView(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(standard ? 210 : 240)));
        return v;
    }

    private View buildRight() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setGravity(Gravity.CENTER);

        if (standard) {
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER);
            head.addView(key("R", R, 78, 38, false));
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            hlp.bottomMargin = dp(8);
            v.addView(head, hlp);

            // 标准排布与主机一致：X 上、Y 左、A 右、B 下
            int k = dp(70);
            LinearLayout r1 = rowCentered(null, key("X", X, 70, 70, true), null, k);
            LinearLayout r2 = rowCentered(key("Y", Y, 70, 70, true), null, key("A", A, 70, 70, true), k);
            LinearLayout r3 = rowCentered(null, key("B", B, 70, 70, true), null, k);
            v.addView(r1);
            v.addView(r2);
            v.addView(r3);
        } else {
            LinearLayout pair = new LinearLayout(this);
            pair.setOrientation(LinearLayout.HORIZONTAL);
            pair.setGravity(Gravity.CENTER);
            pair.addView(key("B", B, 78, 78, true));
            pair.addView(spacer(dp(6)));
            pair.addView(key("A", A, 78, 78, true));
            v.addView(pair);
        }

        LinearLayout sys = new LinearLayout(this);
        sys.setOrientation(LinearLayout.HORIZONTAL);
        sys.setGravity(Gravity.CENTER);
        sys.addView(key("SELECT", SELECT, 66, 36, false));
        sys.addView(key("START", START, 66, 36, false));
        LinearLayout.LayoutParams sysLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        // 【0.1.218】与 A/B 拉开，避免按 A/B 时擦到 Select/Start
        sysLp.topMargin = dp(16);
        v.addView(sys, sysLp);
        return v;
    }

    private LinearLayout rowCentered(View left, View mid, View right, int h) {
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

    /**
     * 【0.1.218】连贯十字盘。
     * 不用四颗独立按钮：那样拇指一滑就断键，纯手柄模式握持时很难受。
     * 这里一块 View 自己按落点算方向，滑到另一象限就换向；死区避免中心误触。
     * 输出仍然只有四向位（不像摇杆会产生斜向抖动），主机侧零改动。
     */
    private class DpadView extends View {
        private static final int DEAD_DP = 14;
        private int activeBit;
        private int pointerId = -1;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        DpadView() {
            super(PadClientActivity.this);
            setClickable(true);
        }

        @Override
        protected void onDraw(Canvas cv) {
            int w = getWidth();
            int h = getHeight();
            int s = Math.min(w, h);
            int cx = w / 2;
            int cy = h / 2;
            float arm = s * 0.5f - dp(4);         // 每个臂长
            float t = s * 0.19f;                  // 臂宽
            p.setStyle(Paint.Style.FILL);
            // 底座：四臂 + 中心方块，拼成一个十字
            p.setColor(Color.parseColor("#1B2229"));
            cv.drawRect(cx - arm, cy - t / 2, cx + arm, cy + t / 2, p);
            cv.drawRect(cx - t / 2, cy - arm, cx + t / 2, cy + arm, p);
            // 按下的那一臂高亮
            p.setColor(Color.parseColor("#4A3E1A"));
            float hl = arm;
            if ((activeBit & LEFT) != 0) cv.drawRect(cx - arm, cy - t / 2, cx - t / 2, cy + t / 2, p);
            if ((activeBit & RIGHT) != 0) cv.drawRect(cx + t / 2, cy - t / 2, cx + arm, cy + t / 2, p);
            if ((activeBit & UP) != 0) cv.drawRect(cx - t / 2, cy - arm, cx + t / 2, cy - t / 2, p);
            if ((activeBit & DOWN) != 0) cv.drawRect(cx - t / 2, cy + t / 2, cx + t / 2, cy + arm, p);
            // 文字提示（四个臂尖）
            p.setColor(Color.parseColor("#7F8C99"));
            p.setTextSize(s * 0.075f);
            p.setTextAlign(Paint.Align.CENTER);
            cv.drawText("▲", cx, cy - arm + s * 0.11f, p);
            cv.drawText("▼", cx, cy + arm - s * 0.05f, p);
            cv.drawText("◀", cx - arm + s * 0.10f, cy + s * 0.028f, p);
            cv.drawText("▶", cx + arm - s * 0.10f, cy + s * 0.028f, p);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pointerId = e.getPointerId(0);
                    update(e.getX(0), e.getY(0));
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    int idx = e.findPointerIndex(pointerId);
                    if (idx >= 0) update(e.getX(idx), e.getY(idx));
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    pointerId = -1;
                    setDir(0);
                    return true;
                default:
                    return true;
            }
        }

        private void update(float x, float y) {
            int cx = getWidth() / 2;
            int cy = getHeight() / 2;
            float dx = x - cx;
            float dy = y - cy;
            int dead = dp(DEAD_DP);
            if (Math.abs(dx) < dead && Math.abs(dy) < dead) { setDir(0); return; }
            int bit;
            if (Math.abs(dx) > Math.abs(dy)) bit = dx > 0 ? RIGHT : LEFT;
            else bit = dy > 0 ? DOWN : UP;
            setDir(bit);
        }

        private void setDir(int bit) {
            int old = activeBit;
            if (old == bit) return;
            activeBit = bit;
            if ((old & UP) != 0) setBit(UP, false);
            if ((old & DOWN) != 0) setBit(DOWN, false);
            if ((old & LEFT) != 0) setBit(LEFT, false);
            if ((old & RIGHT) != 0) setBit(RIGHT, false);
            if ((bit & UP) != 0) setBit(UP, true);
            if ((bit & DOWN) != 0) setBit(DOWN, true);
            if ((bit & LEFT) != 0) setBit(LEFT, true);
            if ((bit & RIGHT) != 0) setBit(RIGHT, true);
            invalidate();
        }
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
