package io.dualpane.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 副机模式：本质就是一台「全屏浏览器」，直接打开主机的网页。
 *
 * 这样同一份 APK 既能当主机（跑内核 + 分发），也能当副屏（显示 + 回传输入），
 * 不用为副机单独维护一套渲染/输入代码——网页那套触摸、按键、摇杆、WebRTC 降级全都现成。
 * 传进来的是完整 URL，主机地址由主界面弹窗填（会记住上次的）。
 *
 * 【0.1.305】以前这里连不上就只剩一块白屏：没有提示、没有重试、没有改地址的入口，
 * 用户只能退出去猜。现在加了兜底层：连接超时 / 网络错误 / HTTP 错误 / 渲染进程崩溃
 * 都会落到同一张卡片上，给出原因 + 地址 + 四个出口（重试、改地址、扫描、用浏览器打开）。
 * 顺带补了 WebChromeClient：没有它 WebView 既进不了 <video> 全屏，也吐不出 console。
 */
public class ClientActivity extends Activity {

    public static final String EXTRA_URL = "url";
    public static final String PREF = "dp_client";
    public static final String KEY_HOST = "host";
    /** 0.1.193：副屏方向三档 —— land（默认，车机横屏才铺满）/ port / auto */
    public static final String KEY_ORIENT = "orient";

    private static final String TAG = "DpClient";
    private static final int LOAD_TIMEOUT_MS = 12000;
    /** 【0.1.305】页面里 <input type=file> 的文件选择回调（/emu 本机 ROM 导入用） */
    private ValueCallback<Uri[]> fileCb;
    private static final int REQ_PICK_FILE = 1401;

    private WebView web;
    private FrameLayout root;
    private LinearLayout cover;
    private TextView coverTitle;
    private TextView coverMsg;
    private LinearLayout coverBtns;

    private String curUrl = "";
    /** 页面已经渲染成功（用来区分「慢」和「连不上」） */
    private boolean pageShown;
    /** 已经报错过，等用户动作；此时 onPageFinished 不许把兜底层收掉 */
    private boolean errored;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Runnable watch;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        applyOrientation();

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        web.setBackgroundColor(0xFF000000);
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));

        buildCover();
        root.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        immerse();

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
        String h0 = host();
        if ((url == null || url.isEmpty()) && !h0.isEmpty()) url = buildUrl(h0);
        if (url == null || url.isEmpty()) {
            // 0.1.305：没有记住过主机、也不是 deep link 进来 —— 别再赌一个写死的地址
            showCover("还没连过主机", "先点「扫描」找同一网络里的主机，或者手动填地址。", true);
            web.loadUrl("about:blank");
            return;
        }
        load(url);
    }

    // ------------------------------------------------------- 内核能力 → 页面档

    /** 本机 WebView 的 Chromium 主版本；老 WebView（Version/4.0 那种）或提取不到返回 -1。 */
    private int webViewChromeMajor() {
        try {
            String ua = web.getSettings().getUserAgentString();
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(?:chrome|crios)/(\\d+)")
                    .matcher(ua == null ? "" : ua.toLowerCase(java.util.Locale.US));
            if (m.find()) return Integer.parseInt(m.group(1));
        } catch (Throwable ignored) {
        }
        return -1;
    }

    /**
     * 【1.1.1】按本机 WebView 的内核能力挑页面档。
     *
     * 为什么需要：车机上的「app 自带副屏」= 这台车的系统 WebView，版本常常停在 Chrome/6x~8x；
     * 同一台车上用**浏览器**打开却是好的，因为浏览器是另一套更晚的内核。
     * rtc.html 的布局靠 inset(87) / flex gap(84) / clamp·min·max(79)，版本不够时这些声明
     * 整条失效 —— 页面不白屏，而是按钮挤成一团压住左上 HUD（用户车机现场照）。
     *
     * 判不出来（-1）也按老内核走：宁可少几个功能，也不要给用户一片叠在一起的按钮。
     */
    private String normalizeForEngine(String url) {
        if (url == null || url.isEmpty()) return url;
        int major = webViewChromeMajor();
        if (major >= 88) return url;
        String low = url.toLowerCase(java.util.Locale.US);
        if (low.contains("/pad-legacy")) return url;      // 已经是兼容版
        if (low.contains("/rtc-page")) return url;        // 显式点名新页，尊重
        int from = url.indexOf("://");
        int slash = from > 0 ? url.indexOf('/', from + 3) : -1;
        String root = slash > 0 ? url.substring(0, slash) : url;
        return root + "/pad-legacy";
    }

    // ------------------------------------------------------------------ 兜底层

    private void buildCover() {
        cover = new LinearLayout(this);
        cover.setOrientation(LinearLayout.VERTICAL);
        cover.setGravity(android.view.Gravity.CENTER);
        cover.setBackgroundColor(0xF2000000);
        int pad = (int) (28 * getResources().getDisplayMetrics().density);
        cover.setPadding(pad, pad, pad, pad);
        cover.setVisibility(View.GONE);

        coverTitle = new TextView(this);
        coverTitle.setTextColor(0xFFFFFFFF);
        coverTitle.setTextSize(24f);
        coverTitle.setGravity(android.view.Gravity.CENTER);
        cover.addView(coverTitle);

        coverMsg = new TextView(this);
        coverMsg.setTextColor(0xFFB8C4CE);
        coverMsg.setTextSize(14f);
        coverMsg.setGravity(android.view.Gravity.CENTER);
        coverMsg.setPadding(0, pad / 2, 0, pad / 2);
        cover.addView(coverMsg);

        coverBtns = new LinearLayout(this);
        coverBtns.setOrientation(LinearLayout.HORIZONTAL);
        coverBtns.setGravity(android.view.Gravity.CENTER);
        cover.addView(coverBtns);

        coverBtns.addView(mkBtn("重试", v -> {
            errored = false;
            if (curUrl.isEmpty()) {
                scanAndPick();
            } else {
                load(curUrl);
            }
        }));
        coverBtns.addView(mkBtn("改地址", v -> askHost()));
        coverBtns.addView(mkBtn("扫描", v -> scanAndPick()));
        coverBtns.addView(mkBtn("用浏览器打开", v -> openInBrowser()));
    }

    private Button mkBtn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15f);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(6, 0, 6, 0);
        b.setLayoutParams(lp);
        return b;
    }

    private void showCover(String title, String msg, boolean isError) {
        if (cover == null) return;
        coverTitle.setText(title);
        coverMsg.setText(msg);
        coverBtns.setVisibility(isError ? View.VISIBLE : View.GONE);
        cover.setVisibility(View.VISIBLE);
        cover.bringToFront();
    }

    private void hideCover() {
        if (cover != null) cover.setVisibility(View.GONE);
    }

    /** 统一的失败入口：只保留最后一次原因，避免 WebView 连发几条把提示刷花 */
    private void fail(String title, String reason) {
        errored = true;
        pageShown = false;
        cancelWatch();
        String addr = curUrl.isEmpty() ? "（还没填地址）" : curUrl;
        showCover(title, reason + "\n\n地址：" + addr, true);
        Log.i(TAG, "fail: " + title + " / " + reason + " / " + addr);
    }

    private void cancelWatch() {
        if (watch != null) {
            ui.removeCallbacks(watch);
            watch = null;
        }
    }

    @Override
    public void onBackPressed() {
        // 兜底层开着的时候，返回键先退回主机列表，而不是直接把整页关掉
        if (cover != null && cover.getVisibility() == View.VISIBLE && errored) {
            finish();
            return;
        }
        if (web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        super.onBackPressed();
    }

    // ------------------------------------------------------------------ 加载

    private void load(String url) {
        // 【1.1.1】统一在这里换档：重连、扫描命中、deep link 三条入口都过这里，
        // 老 WebView 一律落到 /pad-legacy（画面 + 手柄），不靠服务端按 UA 猜。
        url = normalizeForEngine(url);
        curUrl = url;
        pageShown = false;
        errored = false;
        showCover("正在连接…", url, false);
        cancelWatch();
        watch = () -> {
            if (!pageShown) {
                fail("连不上主机", "12 秒内没有收到页面。常见原因：主机没开这个服务、IP 填错、两台设备不在同一个 Wi-Fi。");
            }
        };
        ui.postDelayed(watch, LOAD_TIMEOUT_MS);
        web.loadUrl(url);
    }

    private void askHost() {
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(host());
        input.setHint("主机地址，如 192.168.3.106 或 192.168.3.106:8080");
        new AlertDialog.Builder(this)
                .setTitle("改主机地址")
                .setView(input)
                .setPositiveButton("连接", (d, w) -> {
                    String h = input.getText().toString().trim();
                    if (h.isEmpty()) {
                        Toast.makeText(this, "地址不能为空", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    setHost(this, h);
                    load(buildUrl(h));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void openInBrowser() {
        String u = curUrl.isEmpty() ? (host().isEmpty() ? null : buildUrl(host())) : curUrl;
        if (u == null) {
            Toast.makeText(this, "先填一个主机地址", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(u)));
        } catch (Exception e) {
            Toast.makeText(this, "没有可用的浏览器", Toast.LENGTH_SHORT).show();
        }
    }

    private void scanAndPick() {
        showCover("正在扫描局域网…", "同一网络里装着 DualPane 的设备会被找出来，直接认设备名，不用猜 IP。", false);
        new Thread(() -> {
            final List<Peer> hits = scanHosts();
            ui.post(() -> {
                if (hits.isEmpty()) {
                    fail("没扫到主机", "确认对方装着 DualPane、两台设备连的是同一个 Wi-Fi，且对方 app 还活着。也可以手动填地址。");
                    return;
                }
                hideCover();
                new AlertDialog.Builder(this)
                        .setTitle("找到 " + hits.size() + " 台设备")
                        .setItems(labels(hits), (d, i) -> {
                            setHost(this, hits.get(i).host());
                            load(buildUrl(hits.get(i).host()));
                        })
                        .setNegativeButton("取消", (d, w) -> hideCover())
                        .show();
            });
        }, "dp-scan").start();
    }

    /** 【0.1.319】扫描命中的一台设备。/api/peer 答得上来的带 id 和名字，只答 /api/time 的标 legacy。 */
    static final class Peer {
        String id = "";
        String name = "";
        String ip = "";
        int port = MjpegServer.PORT;
        int lib = 0;
        boolean legacy = false;

        String host() { return ip + ":" + port; }

        String label() {
            String n = (name == null || name.isEmpty())
                    ? (legacy ? "旧版本主机" : "未命名设备") : name;
            return n + "  ·  " + host() + (legacy ? "  ·  旧版" : "");
        }

        @Override
        public String toString() { return label(); }
    }

    static String[] labels(List<Peer> peers) {
        String[] a = new String[peers.size()];
        for (int i = 0; i < a.length; i++) a[i] = peers.get(i).label();
        return a;
    }

    /** 一次轻量 GET，拿响应体；非 200、连不上、超时都给 null。 */
    private static String httpGet(String ip, int port, String path, int readTimeout) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, port), 320);
            s.setSoTimeout(readTimeout);
            String req = "GET " + path + " HTTP/1.0\r\nHost: " + ip + "\r\nConnection: close\r\n\r\n";
            s.getOutputStream().write(req.getBytes("UTF-8"));
            s.getOutputStream().flush();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = s.getInputStream().read(buf)) >= 0) {
                bo.write(buf, 0, n);
                if (bo.size() > 8192) break;
            }
            String r = new String(bo.toByteArray(), "UTF-8");
            if (!r.startsWith("HTTP/1.") || !r.contains(" 200")) return null;
            int sep = r.indexOf("\r\n\r\n");
            return sep >= 0 ? r.substring(sep + 4) : "";
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 旁路判定：/api/time 从 0.1.138 起就有，返回一串纯数字。
     * 新版本先用 /api/peer 拿身份，取不到再走这里 —— 旧主机仍能被找到，只是标「旧版」。
     */
    private static boolean probe(String ip) {
        String body = httpGet(ip, MjpegServer.PORT, "/api/time", 500);
        return body != null && !body.trim().isEmpty();
    }

    /** 探一台设备：优先 /api/peer（认名字/id/端口），退回 /api/time。 */
    private static Peer probePeer(String ip) {
        String body = httpGet(ip, MjpegServer.PORT, "/api/peer", 700);
        if (body != null) {
            try {
                int b = body.indexOf('{');
                if (b >= 0) {
                    org.json.JSONObject o = new org.json.JSONObject(body.substring(b));
                    Peer p = new Peer();
                    p.ip = ip;
                    p.id = o.optString("id", "");
                    p.name = o.optString("name", "");
                    p.port = o.optInt("port", MjpegServer.PORT);
                    p.lib = o.optInt("lib", 0);
                    if (o.optBoolean("ok", false) && p.port > 0) return p;
                }
            } catch (Throwable ignored) {
            }
        }
        if (probe(ip)) {
            Peer p = new Peer();
            p.ip = ip;
            p.port = MjpegServer.PORT;
            p.legacy = true;
            return p;
        }
        return null;
    }

    /** 本机所有非回环 IPv4：扫描时要把自己剔掉，否则「自己」也会进候选。 */
    private static java.util.Set<String> localAddrs() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        out.add(a.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * 【0.1.319】扫本机所在的所有 /24 网段，**认设备而不是认 IP**。
     *
     * 针对「一台设备列出好几个 IP、不知道选哪个」修三点：
     *  1. 本机地址一律剔掉 —— 副屏机视角下自己永远不该是候选；
     *  2. 按 /api/peer 的 id 去重，同一台机器两个网段都答也只留一条；
     *  3. 列表带设备名，不用再拿 IP 反推是谁。
     */
    static List<Peer> scanHosts() {
        final List<Peer> hits = Collections.synchronizedList(new ArrayList<Peer>());
        LinkedHashSet<String> bases = new LinkedHashSet<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a == null || !(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    byte[] b = a.getAddress();
                    bases.add((b[0] & 0xFF) + "." + (b[1] & 0xFF) + "." + (b[2] & 0xFF) + ".");
                }
            }
        } catch (Exception ignored) {
        }
        if (bases.isEmpty()) return hits;

        final java.util.Set<String> self = localAddrs();
        ExecutorService pool = Executors.newFixedThreadPool(24);
        for (final String base : bases) {
            for (int i = 1; i <= 254; i++) {
                final String ip = base + i;
                if (self.contains(ip)) continue;
                pool.submit(() -> {
                    Peer p = probePeer(ip);
                    if (p != null) hits.add(p);
                });
            }
        }
        pool.shutdown();
        try {
            pool.awaitTermination(7, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }

        java.util.Map<String, Peer> uniq = new java.util.LinkedHashMap<>();
        for (Peer p : hits) {
            if (p == null) continue;
            String key = (p.id == null || p.id.isEmpty()) ? "ip:" + p.ip : "id:" + p.id;
            Peer old = uniq.get(key);
            if (old == null || (old.legacy && !p.legacy)) uniq.put(key, p);
        }
        List<Peer> out = new ArrayList<>(uniq.values());
        Collections.sort(out, (x, y) -> x.label().compareTo(y.label()));
        return out;
    }

    // ------------------------------------------------------------------ WebView 回调

    private final class Client extends WebViewClient {

        @Override
        public void onPageFinished(WebView v, String url) {
            pageShown = true;
            cancelWatch();
            if (!errored) hideCover();
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
            if (req != null && !req.isForMainFrame()) return;   // 废弃子资源不影响出画
            String desc = err == null ? "" : (err.getDescription() + " (" + err.getErrorCode() + ")");
            fail("连不上主机", desc.isEmpty() ? "网络请求失败。" : desc);
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onReceivedError(WebView v, int code, String desc, String failingUrl) {
            // API 23 以下走这条；本项目 minSdk 24，留着兜旧机型
            if (Build.VERSION.SDK_INT < 23) fail("连不上主机", desc + " (" + code + ")");
        }

        @Override
        public void onReceivedHttpError(WebView v, WebResourceRequest req, WebResourceResponse res) {
            if (req != null && !req.isForMainFrame()) return;
            if (res != null && res.getStatusCode() >= 400) {
                fail("主机返回错误", "HTTP " + res.getStatusCode());
            }
        }

        @Override
        public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
            // 渲染进程被系统杀掉（内存紧张时常见）：把这个 WebView 从布局里摘掉，给兜底层
            try {
                root.removeView(v);
                v.destroy();
            } catch (Throwable ignored) {
            }
            web = null;
            fail("页面渲染进程崩了", "多半是内存紧张。点「重试」会重新建一个页面。");
            return true;
        }
    }

    private final class Chrome extends WebChromeClient {
        @Override
        public boolean onConsoleMessage(ConsoleMessage m) {
            if (m != null) {
                Log.i(TAG, "console " + m.messageLevel() + " @" + m.lineNumber() + ": " + m.message());
            }
            return true;   // 吃掉，别让 WebView 再打一遍
        }

        /**
         * 【0.1.305】<input type=file> 支持：/emu 页「从本机选 ROM」就是在页面里点选择文件。
         * WebView 默认不接管文件选择，点了没反应——副屏上等于按钮是死的。
         */
        @Override
        public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
            if (fileCb != null) {
                try { fileCb.onReceiveValue(null); } catch (Throwable ignored) {}
                fileCb = null;
            }
            fileCb = cb;
            try {
                Intent i = params != null ? params.createIntent() : null;
                if (i == null) throw new IllegalStateException("no intent");
                i.addCategory(Intent.CATEGORY_OPENABLE);
                startActivityForResult(i, REQ_PICK_FILE);
                return true;
            } catch (Throwable e) {
                // 个别机型 createIntent 给的多选参数不被系统选择器认，退一手手写 ACTION_GET_CONTENT
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    startActivityForResult(Intent.createChooser(i, "选择 ROM 文件"), REQ_PICK_FILE);
                    return true;
                } catch (Throwable e2) {
                    fileCb = null;
                    Toast.makeText(ClientActivity.this, "这台设备没有可用的文件选择器", Toast.LENGTH_LONG).show();
                    return false;
                }
            }
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_PICK_FILE) {
            Uri[] out = null;
            if (res == RESULT_OK && data != null) {
                android.content.ClipData cd = data.getClipData();
                if (cd != null && cd.getItemCount() > 0) {
                    out = new Uri[cd.getItemCount()];
                    for (int i = 0; i < cd.getItemCount(); i++) out[i] = cd.getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    out = new Uri[]{data.getData()};
                }
            }
            ValueCallback<Uri[]> cb = fileCb;
            fileCb = null;
            if (cb != null) {
                try { cb.onReceiveValue(out); } catch (Throwable ignored) {}
            }
            return;
        }
        super.onActivityResult(req, res, data);
    }

    /** 副屏方向：默认横屏。车机横屏才可能铺满，竖屏留给手机端着看。 */
    private void applyOrientation() {
        SharedPreferences sp = getSharedPreferences(PREF, MODE_PRIVATE);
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
            load(url);
        }
    }

    /** 记住的主机地址（可以是 192.168.1.8，也可以带 :端口）。
     *  0.1.305 起默认空着：以前写死 192.168.1.8，用户不填就必然连不上还查不出原因。 */
    static String host(Activity act) {
        SharedPreferences sp = act.getSharedPreferences(PREF, MODE_PRIVATE);
        return sp.getString(KEY_HOST, "");
    }

    private String host() {
        return host(this);
    }

    static void setHost(Activity act, String host) {
        act.getSharedPreferences(PREF, MODE_PRIVATE).edit().putString(KEY_HOST, host).apply();
    }

    static String buildUrl(String host) {
        String h = host == null ? "" : host.trim();
        if (h.isEmpty()) return "";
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
        cancelWatch();
        if (web != null) {
            web.loadUrl("about:blank");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
