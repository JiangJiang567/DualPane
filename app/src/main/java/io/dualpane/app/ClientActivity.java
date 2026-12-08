package io.dualpane.app;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/**
 * 副机模式：本质就是一台「全屏浏览器」，直接打开主机的网页。
 *
 * 这样同一份 APK 既能当主机（跑内核 + 分发），也能当副屏（显示 + 回传输入），
 * 不用为副机单独维护一套渲染/输入代码——网页那套触摸、按键、摇杆、WebRTC 降级全都现成。
 * 传进来的是完整 URL，主机地址由主界面弹窗填（会记住上次的）。
 */
public class ClientActivity extends Activity {

    public static final String EXTRA_URL = "url";
    public static final String PREF = "dp_client";
    public static final String KEY_HOST = "host";
    /** 0.1.193：副屏方向三档 —— land（默认，车机横屏才铺满）/ port / auto */
    public static final String KEY_ORIENT = "orient";

    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        applyOrientation();

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        web.setBackgroundColor(0xFF000000);
        web.setWebViewClient(new WebViewClient());
        setContentView(web);

        String url = getIntent().getStringExtra(EXTRA_URL);
        android.net.Uri data = getIntent().getData();
        if ((url == null || url.isEmpty()) && data != null) {
            // dualpane://connect?host=192.168.x.x:8080 —— 副屏页「装好后直连」走这条
            String h = data.getQueryParameter("host");
            if (h != null && !h.isEmpty()) {
                setHost(this, h);
                url = buildUrl(h);
            }
        }
        if (url == null || url.isEmpty()) {
            url = buildUrl(host());
        }
        web.loadUrl(url);
        immerse();
    }

    /** 副屏方向：默认横屏。车机横屏才可能铺满，竖屏留给手机端着看。 */
    private void applyOrientation() {
        android.content.SharedPreferences sp = getSharedPreferences(PREF, MODE_PRIVATE);
        String o = sp.getString(KEY_ORIENT, "land");
        int sc;
        if ("port".equals(o)) {
            sc = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
        } else if ("auto".equals(o)) {
            sc = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR;
        } else {
            sc = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        }
        try {
            setRequestedOrientation(sc);
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String url = intent.getStringExtra(EXTRA_URL);
        android.net.Uri data = intent.getData();
        if ((url == null || url.isEmpty()) && data != null) {
            String h = data.getQueryParameter("host");
            if (h != null && !h.isEmpty()) {
                setHost(this, h);
                url = buildUrl(h);
            }
        }
        if (web != null && url != null && !url.isEmpty()) {
            web.loadUrl(url);
        }
    }

    /** 记住的主机地址（可以是 192.168.1.8，也可以带 :端口） */
    static String host(Activity act) {
        SharedPreferences sp = act.getSharedPreferences(PREF, MODE_PRIVATE);
        return sp.getString(KEY_HOST, "192.168.1.8");
    }

    private String host() {
        return host(this);
    }

    static void setHost(Activity act, String host) {
        act.getSharedPreferences(PREF, MODE_PRIVATE).edit().putString(KEY_HOST, host).apply();
    }

    static String buildUrl(String host) {
        String h = host.trim();
        if (!h.startsWith("http://") && !h.startsWith("https://")) h = "http://" + h;
        if (!h.contains(":8080") && !h.matches(".*:\\d+.*")) h = h + ":8080";
        // 副机默认落在可触摸的下屏，双屏/上屏由页面上的按钮自己切
        return h + "/?sid=bottom&mode=bottom";
    }

    private void immerse() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            android.view.WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(android.view.WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) immerse();
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            web.loadUrl("about:blank");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
