package io.dualpane.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.opengl.GLES30;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * M1 画质实验室（隐藏入口，从 MainActivity 设置页进入）。
 *
 * 两个独立测试并列，都不改主渲染路径：
 *  1) SGSR1 GPU 微基准：GLES3 上跑高通官方 SGSR1 shader，NEAREST/BILINEAR/SGSR1
 *     同帧对比，P50/P95 + A/B 输出图。3DS 用 4x（400×240→1600×960 近似），NDS 用 4x。
 *  2) LiteRT NPU 可达性：反射探测 Play services 能否下发 Environment（见 NpuProbe）。
 */
public class QualityLabActivity extends Activity {
    private static final int REQ_EXPORT_JSON = 3101;
    private static final int REQ_EXPORT_PNG = 3102;

    private GLSurfaceView glView;
    private LabRenderer renderer;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView resultText;
    private TextView npuText;
    private TextView selfCheckText;
    /** 按钮下方的常驻状态行：不用滚动就能看到「点了有没有反应」 */
    private TextView statusText;
    /** 关键步骤留痕，出问题直接看这段（同时写 logcat） */
    private final StringBuilder diagLog = new StringBuilder();
    private LinearLayout abRow;
    private Button btnSample, btnRun, btnNpu, btnExport, btnLong;
    private Button[] sampleBtns;
    /** 结果区里的 1:1 放大镜（三后端 × 三区域，原尺寸不缩放） */
    private ImageView zoomView;
    private TextView longText;

    /**
     * 样本来源：两张合成图（只看算法本身）+ 一张 NDS 真帧（像素画/菜单文字的真实表现）
     * + 相册任选（3DS 真帧由用户自己出图，避免拿别人的截图特征当结论）。
     *
     * 早先为了「别让人误以为进了游戏」把真帧样本关掉了；M1 收尾要的是真帧 A/B，
     * 所以恢复，并在标签里写明是「真帧样本」而不是游戏画面。
     */
    private static final String[] SAMPLES = {
            "A 色条+网格", "B 文字+斜线", "NDS 真帧", "相册选图"
    };
    private static final String[] SAMPLE_ASSETS = {
            "srlab/sample_nds_top.png", "srlab/sample_nds_bottom.png"
    };
    /** 相册来图的像素上限：4x 后不超过 2048，既看得清，又不会在低端机上 OOM。 */
    private static final int SAMPLE_MAX_SIDE = 512;
    private int sampleIndex = 0;
    private Bitmap pickedBitmap;
    private String pickedLabel = "";
    /** NDS 真帧（assets 里的 256×192 实拍），懒加载后复用 */
    private Bitmap ndsFrame;
    /** 相册选图请求码（与导出的 3101/3102 区分开） */
    private static final int REQ_PICK_IMAGE = 3103;

    private final List<SgsrBenchmark.Result> lastResults = new ArrayList<>();
    private final List<SgsrBenchmark.SegResult> longSegs = new ArrayList<>();
    private String lastNpuLog = "";

    /** 跑分：预热/计时帧数。原来 30+200，帧数只影响统计稳定度，降到 20+120 让首轮结果快一倍。 */
    private static final int BENCH_WARMUP = 20;
    private static final int BENCH_FRAMES = 120;
    /** 长跑：30 秒分 3 段（0-10 / 10-20 / 20-30），段间 P50 抬升即热降频。 */
    private static final int LONG_SECONDS = 30;
    private static final int LONG_SEGMENTS = 3;
    /** 看门狗：超过这个时间没拿到结果，就明确告诉用户超时，而不是一直「跑分中…」 */
    private static final long BENCH_TIMEOUT_MS = 90_000L;

    private static final String TAG = "DualPaneLab";

    /** 正在跑分的工作线程；非空且存活时忽略重复点击 */
    private Thread benchThread;
    /** 本次跑分是否已经出结论（用于看门狗判断） */
    private volatile boolean benchDone = true;
    /** 长跑是否在跑（长跑有独立看门狗，阈值不同） */
    private volatile boolean longRunning = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("画质实验室 M1");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(24, 24, 28));

        // 页头：明确告诉用户这是测试页，不是游戏画面；带返回按钮。
        LinearLayout header = row();
        header.setBackgroundColor(Color.rgb(32, 38, 46));
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), 0, dp(12), 0);
        Button back = smallBtn("← 返回", v -> finish());
        back.setTextColor(Color.WHITE);
        header.addView(back, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        TextView title = new TextView(this);
        title.setText("画质实验室 M1");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        title.setPadding(dp(10), 0, 0, 0);
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        TextView sub = new TextView(this);
        sub.setText("测试面板 · 不改游戏渲染");
        sub.setTextColor(Color.rgb(140, 190, 230));
        sub.setTextSize(11);
        header.addView(sub, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(50)));

        // GL 预览缩到首屏可见高度（200px 上限），用中性测试图，且 UV 已翻转正立。
        glView = new GLSurfaceView(this);
        glView.setEGLContextClientVersion(3);
        renderer = new LabRenderer();
        glView.setRenderer(renderer);
        glView.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);
        root.addView(glView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(190)));

        // 样本切换 + 跑分按钮固定在预览下方，首屏一定看得到。
        sampleBtns = new Button[SAMPLES.length];
        LinearLayout sampleRow = row();
        sampleRow.setPadding(dp(12), dp(4), dp(12), dp(4));
        for (int i = 0; i < SAMPLES.length; i++) {
            final int idx = i;
            sampleBtns[i] = smallBtn(SAMPLES[i], v -> selectSample(idx));
            sampleBtns[i].setMaxLines(1);
            sampleBtns[i].setPadding(dp(2), 0, dp(2), 0);
            sampleRow.addView(sampleBtns[i], lpWeight());
        }
        root.addView(sampleRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        btnRun = bigBtn("▶ 开始跑分（预热 " + BENCH_WARMUP + " 帧 + 计时 " + BENCH_FRAMES + " 帧）",
                v -> runBench());
        btnRun.setTextColor(Color.WHITE);
        btnRun.setBackgroundColor(Color.rgb(46, 104, 168));
        root.addView(btnRun, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 长跑：单帧 P50 看不出降频，连续跑 30 秒、分 3 段各取 P50 才看得出来。
        btnLong = bigBtn("⏱ 长跑 " + LONG_SECONDS + " 秒（稳定性 / 热降频，只跑 SGSR1）",
                v -> runLongRun());
        btnLong.setTextColor(Color.WHITE);
        btnLong.setBackgroundColor(Color.rgb(58, 96, 66));
        root.addView(btnLong, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 自检行：进页面就跑一次离屏 GL，把「能不能跑」直接写在按钮下面，
        // 以后不用猜「点了没反应」到底是没触发还是卡住了。
        selfCheckText = new TextView(this);
        selfCheckText.setTextSize(11);
        selfCheckText.setTextColor(Color.rgb(140, 190, 160));
        selfCheckText.setPadding(dp(14), dp(2), dp(14), dp(2));
        selfCheckText.setText("自检：正在检查离屏 GL…");
        root.addView(selfCheckText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 常驻状态行：点按钮后立刻有字，跑起来会一格格走，失败会把原因直接写出来。
        statusText = new TextView(this);
        statusText.setTextSize(12);
        statusText.setTextColor(Color.rgb(255, 208, 120));
        statusText.setPadding(dp(14), dp(3), dp(14), dp(3));
        statusText.setText("状态：就绪（点「开始跑分」后这里会实时变化）");
        root.addView(statusText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        runSelfCheck();

        ScrollView scroll = new ScrollView(this);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(16), dp(8), dp(16), dp(24));

        panel.addView(section("① 跑分结果（NEAREST / BILINEAR / SGSR1，P50/P95 越低越好）"));
        resultText = monoText("尚未跑分。\n点上方按钮开始；结果会显示 P50/P95 与放大倍率。");
        panel.addView(resultText);

        abRow = new LinearLayout(this);
        abRow.setOrientation(LinearLayout.HORIZONTAL);
        HorizontalScrollView abScroll = new HorizontalScrollView(this);
        // WRAP_CONTENT 而不是默认的 MATCH_PARENT：否则横排缩略图会被父容器宽度裁掉
        abScroll.addView(abRow, new HorizontalScrollView.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        panel.addView(abScroll);

        // 三张整图缩到 240 宽看的是「整体观感」，判断伪影必须看 1:1 原尺寸裁切。
        panel.addView(section("② 1:1 放大镜（原尺寸裁切不缩放 —— 看伪影看这张）"));
        zoomView = new ImageView(this);
        zoomView.setAdjustViewBounds(true);
        zoomView.setBackgroundColor(Color.rgb(12, 12, 14));
        HorizontalScrollView zoomScroll = new HorizontalScrollView(this);
        zoomScroll.addView(zoomView, new HorizontalScrollView.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        panel.addView(zoomScroll);

        panel.addView(section("③ 长跑 " + LONG_SECONDS + " 秒（段间 P50 抬升 = 热降频）"));
        longText = monoText("尚未长跑。\n点上方绿色按钮，只用 SGSR1 连续绘制 "
                + LONG_SECONDS + " 秒，按 " + (LONG_SECONDS / LONG_SEGMENTS) + " 秒分段给 P50/P95。");
        panel.addView(longText);

        panel.addView(section("④ LiteRT NPU 可达性探测（Play services / Hexagon）"));
        btnNpu = bigBtn("探测 NPU delegate 是否可达", v -> runNpuProbe());
        panel.addView(btnNpu);
        npuText = monoText("尚未探测。\n探测只读设备状态，不改任何设置。");
        panel.addView(npuText);

        panel.addView(section("⑤ 导出（回传给开发者）"));
        btnExport = bigBtn("导出结果 JSON + 放大镜对比图", v -> exportAll());
        btnExport.setEnabled(false);
        panel.addView(btnExport);

        TextView tip = new TextView(this);
        tip.setTextColor(Color.rgb(150, 150, 160));
        tip.setTextSize(12);
        tip.setPadding(0, dp(20), 0, 0);
        tip.setText("说明：这是并列的测试面板，不会改动游戏主渲染。\n" +
                "SGSR1 shader 来自高通官方 snapdragon-gsr（BSD-3），未改算法。\n" +
                "微基准只测 shader 本身，整机帧率影响属 M2。");
        panel.addView(tip);

        scroll.addView(panel, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // 0.1.85 修「点了没反应」：这里原来是 LayoutParams(0, 0, 1f)。
        // 竖向 LinearLayout 里 weight 只分高度，宽度给 0 就等于宽度 0 —— 结果区整块不可见，
        // 跑分其实在跑、结果也写进去了，屏幕上却只有一片黑。宽度必须是 MATCH_PARENT。
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        updateSampleButtons();
        loadSampleIntoRenderer();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView section(String t) {
        TextView tv = new TextView(this);
        tv.setText(t);
        tv.setTextColor(Color.rgb(120, 200, 255));
        tv.setTextSize(15);
        tv.setPadding(0, 18, 0, 8);
        return tv;
    }

    private TextView monoText(String t) {
        TextView tv = new TextView(this);
        tv.setText(t);
        tv.setTextColor(Color.rgb(220, 220, 225));
        tv.setTextSize(12);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setPadding(8, 10, 8, 10);
        tv.setBackgroundColor(Color.rgb(34, 34, 40));
        return tv;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private LinearLayout.LayoutParams lpWeight() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private Button smallBtn(String text, android.view.View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(11);
        b.setOnClickListener(l);
        return b;
    }

    private Button bigBtn(String text, android.view.View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(l);
        return b;
    }

    private void updateSampleButtons() {
        for (int i = 0; i < sampleBtns.length; i++) {
            sampleBtns[i].setBackgroundColor(i == sampleIndex
                    ? Color.rgb(60, 110, 170) : Color.rgb(50, 50, 58));
            sampleBtns[i].setTextColor(i == sampleIndex ? Color.WHITE : Color.rgb(180, 180, 190));
        }
    }

    private void selectSample(int idx) {
        // 「相册选图」是先选后切：用户在系统相册取消，就留在原来的样本上
        if (idx == 3) {
            Intent it = new Intent(Intent.ACTION_GET_CONTENT);
            it.setType("image/*");
            it.addCategory(Intent.CATEGORY_OPENABLE);
            try {
                startActivityForResult(Intent.createChooser(it, "选一张真帧（3DS 截图）"),
                        REQ_PICK_IMAGE);
            } catch (Throwable t) {
                Toast.makeText(this, "打不开相册：" + t, Toast.LENGTH_LONG).show();
            }
            return;
        }
        sampleIndex = idx;
        updateSampleButtons();
        loadSampleIntoRenderer();
        Toast.makeText(this, "已选：" + currentSampleLabel(), Toast.LENGTH_SHORT).show();
    }

    /** 当前样本位图（每次现取，避免位图被回收后再用）。 */
    private Bitmap currentSample() {
        switch (sampleIndex) {
            case 0:
            case 1:
                return testPattern(sampleIndex);
            case 2:
                if (ndsFrame == null) ndsFrame = loadAssetBitmap(SAMPLE_ASSETS[0]);
                return ndsFrame != null ? ndsFrame : testPattern(0);
            default:
                return pickedBitmap != null ? pickedBitmap : testPattern(1);
        }
    }

    private String currentSampleLabel() {
        switch (sampleIndex) {
            case 0: return "测试图 A：色条+网格 256x192";
            case 1: return "测试图 B：文字+斜线 256x192";
            case 2: {
                if (ndsFrame == null) ndsFrame = loadAssetBitmap(SAMPLE_ASSETS[0]);
                return ndsFrame == null ? "NDS 真帧（资源缺失）"
                        : "NDS 真帧·上屏 " + ndsFrame.getWidth() + "x" + ndsFrame.getHeight();
            }
            default:
                return pickedBitmap == null ? "相册图（未选）" : pickedLabel;
        }
    }

    private Bitmap loadAssetBitmap(String name) {
        try (InputStream in = getAssets().open(name)) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeStream(in, null, o);
        } catch (Throwable t) {
            Log.w(TAG, "load asset failed: " + name, t);
            return null;
        }
    }

    /** 相册大图先按「最长边 ≤ maxSide」收一遍：4x 之后才不会爆掉显存。 */
    private Bitmap decodeBounded(Uri uri, int maxSide) throws Exception {
        BitmapFactory.Options b = new BitmapFactory.Options();
        b.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, b);
        }
        int sample = 1;
        while (Math.max(b.outWidth, b.outHeight) / sample > maxSide * 2) sample *= 2;
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = Math.max(1, sample);
        d.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            bmp = BitmapFactory.decodeStream(in, null, d);
        }
        if (bmp == null) return null;
        int m = Math.max(bmp.getWidth(), bmp.getHeight());
        if (m > maxSide) {
            float s = (float) maxSide / m;
            Bitmap sc = Bitmap.createScaledBitmap(bmp,
                    Math.max(1, Math.round(bmp.getWidth() * s)),
                    Math.max(1, Math.round(bmp.getHeight() * s)), true);
            if (sc != bmp) bmp.recycle();
            bmp = sc;
        }
        return bmp;
    }

    /** 中性测试图（256×192），不加载游戏截图，避免误判为进入游戏画面。 */
    private static Bitmap testPattern(int idx) {
        final int w = 256, h = 192;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        if (idx == 0) {
            c.drawColor(Color.rgb(30, 32, 38));
            int[] bars = {0xFFFF5555, 0xFFFFAA00, 0xFFFFEE33, 0xFF66DD55,
                    0xFF44CCFF, 0xFF5566FF, 0xFFBB66FF, 0xFFFF66BB};
            for (int i = 0; i < bars.length; i++) {
                p.setColor(bars[i]);
                p.setStyle(android.graphics.Paint.Style.FILL);
                c.drawRect(i * 32, 0, (i + 1) * 32, 48, p);
            }
            p.setColor(Color.rgb(90, 96, 110));
            p.setStyle(android.graphics.Paint.Style.STROKE);
            p.setStrokeWidth(1);
            for (int x = 0; x <= w; x += 16) c.drawLine(x, 48, x, h, p);
            for (int y = 48; y <= h; y += 16) c.drawLine(0, y, w, y, p);
            p.setColor(Color.WHITE);
            p.setStyle(android.graphics.Paint.Style.FILL);
            p.setTextSize(20);
            c.drawText("TEST 256x192", 12, 84, p);
            p.setTextSize(14);
            c.drawText("COLOR / GRID", 12, 108, p);
            p.setColor(Color.rgb(255, 220, 80));
            c.drawLine(12, 170, 244, 122, p);
            c.drawCircle(196, 150, 18, p);
        } else {
            c.drawColor(Color.rgb(18, 24, 34));
            p.setStyle(android.graphics.Paint.Style.STROKE);
            for (int r = 12; r <= 68; r += 12) {
                p.setColor(r % 24 == 0 ? Color.rgb(90, 180, 255) : Color.rgb(70, 90, 120));
                p.setStrokeWidth(r % 24 == 0 ? 2 : 1);
                c.drawCircle(128, 86, r, p);
            }
            p.setColor(Color.rgb(120, 150, 190));
            p.setStrokeWidth(1);
            for (int i = 0; i < 12; i++) {
                double a = i * Math.PI / 6;
                c.drawLine(128, 86, (float) (128 + 74 * Math.cos(a)),
                        (float) (86 + 74 * Math.sin(a)), p);
            }
            p.setStyle(android.graphics.Paint.Style.FILL);
            p.setColor(Color.WHITE);
            p.setTextSize(18);
            c.drawText("SGSR1 / 4x", 10, 158, p);
            p.setTextSize(12);
            c.drawText("TEXT EDGE 12px", 10, 178, p);
        }
        return bmp;
    }

    private void loadSampleIntoRenderer() {
        renderer.setPreview(currentSample());
    }

    /** 进页面即自检：离屏 GL 能不能建起来 + GLES 版本/渲染器，直接写在按钮下面。 */
    private void runSelfCheck() {
        new Thread(() -> {
            OffscreenGl gl = new OffscreenGl();
            String msg;
            try {
                if (!gl.init()) {
                    msg = "✗ 离屏 GL 不可用：" + gl.error;
                } else {
                    String ver = GLES30.glGetString(GLES30.GL_VERSION);
                    String ren = GLES30.glGetString(GLES30.GL_RENDERER);
                    msg = "✓ 离屏 GL 可用  " + ver + " / " + ren;
                }
            } catch (Throwable t) {
                msg = "✗ 自检异常：" + t;
            } finally {
                gl.release();
            }
            final String m = msg;
            Log.i(TAG, "self check: " + m);
            ui.post(() -> {
                if (selfCheckText != null) selfCheckText.setText("自检：" + m);
            });
        }, "lab-selfcheck").start();
    }

    /**
     * 跑分。**不再依赖 GLSurfaceView 的 onDrawFrame**：自建离屏 EGL 上下文，在独立线程跑完，
     * 结果回主线程。这样即使渲染回调因为暂停/surface 重建没来，也不会卡在「跑分中…」。
     */
    private void runBench() {
        if (benchThread != null && benchThread.isAlive()) {
            setStatus("状态：上一轮还在跑，先等它结束");
            return;
        }
        try {
            benchDone = false;
            diagLog.setLength(0);
            diag("click run, sample=" + currentSampleLabel());
            btnRun.setEnabled(false);
            btnExport.setEnabled(false);
            btnRun.setText("⏳ 跑分中…（预热 " + BENCH_WARMUP + " 帧 + 计时 " + BENCH_FRAMES + " 帧）");
            setStatus("状态：已开始，正在创建离屏 GL 上下文…");
            Toast.makeText(this, "开始跑分…", Toast.LENGTH_SHORT).show();
            resultText.setText("跑分中…\n① 正在创建离屏 GL 上下文（EGL14 / GLES3 / pbuffer）");
            ui.postDelayed(benchWatchdog, BENCH_TIMEOUT_MS);

            final Bitmap sample = currentSample();
            final String sampleName = currentSampleLabel();
            final long t0 = System.currentTimeMillis();

            benchThread = new Thread(() -> {
                List<SgsrBenchmark.Result> results;
                OffscreenGl gl = new OffscreenGl();
                try {
                    String src = readAssetText("srlab/sgsr1.frag");
                    diag("shader loaded, len=" + (src == null ? -1 : src.length()));
                    if (!gl.init()) throw new RuntimeException("离屏 GL 初始化失败：" + gl.error);
                    diag("offscreen GL ready");
                    ui.post(() -> setStatus("状态：GL 就绪，开始测 NEAREST / BILINEAR / SGSR1…"));
                    results = SgsrBenchmark.run(src, sample, 4, BENCH_WARMUP, BENCH_FRAMES,
                            (done) -> {
                                // 每完成一项就刷一次中间结果，用户能看出它在动
                                final String txt = progressText(done);
                                final int n = done.size();
                                diag("progress " + n + "/3");
                                ui.post(() -> {
                                    if (benchDone) return;
                                    resultText.setText(txt);
                                    setStatus("状态：已完成 " + n + "/3 项…");
                                });
                            });
                    diag("bench done in " + (System.currentTimeMillis() - t0) + " ms");
                } catch (Throwable t) {
                    Log.e(TAG, "bench failed", t);
                    diag("bench failed: " + t);
                    results = new ArrayList<>();
                    SgsrBenchmark.Result er = new SgsrBenchmark.Result();
                    er.backend = "ALL";
                    er.error = String.valueOf(t);
                    results.add(er);
                } finally {
                    gl.release();
                }
                final List<SgsrBenchmark.Result> out = results;
                ui.post(() -> finishBench(out, sampleName));
            }, "lab-bench");
            benchThread.start();
        } catch (Throwable t) {
            // 连线程都没起来（极少数机型会这样），也要把原因摆到屏幕上
            Log.e(TAG, "runBench threw", t);
            diag("runBench threw: " + t);
            finishBench(new ArrayList<>(), currentSampleLabel());
            setStatus("状态：启动失败 —— " + t);
        }
    }

    /** 状态行：始终可见，不依赖滚动 */
    private void setStatus(String s) {
        if (statusText != null) statusText.setText(s);
    }

    private void diag(String s) {
        Log.i(TAG, s);
        diagLog.append(s).append('\n');
    }

    private String progressText(List<SgsrBenchmark.Result> done) {
        StringBuilder sb = new StringBuilder("跑分中…（已完成 ")
                .append(done.size()).append("/3）\n");
        for (SgsrBenchmark.Result r : done) sb.append(r).append('\n');
        if (done.size() < 3) sb.append("剩余：").append(3 - done.size()).append(" 项");
        return sb.toString();
    }

    /** 统一收尾：无论成功/失败/超时，按钮都要恢复，结果都要上屏。 */
    private void finishBench(List<SgsrBenchmark.Result> results, String sampleName) {
        benchDone = true;
        ui.removeCallbacks(benchWatchdog);
        lastResults.clear();
        lastResults.addAll(results);
        StringBuilder sb = new StringBuilder();
        sb.append("样本：").append(sampleName).append('\n');
        for (SgsrBenchmark.Result r : results) sb.append(r).append('\n');
        if (results.isEmpty()) sb.append("⚠ 没有任何后端返回结果，见下方诊断。\n");
        sb.append("\n— 诊断 —\n").append(diagLog);
        resultText.setText(sb.toString());
        try {
            showAB(results);
        } catch (Throwable t) {
            Log.e(TAG, "showAB failed", t);
        }
        try {
            showZoom(results);
        } catch (Throwable t) {
            Log.e(TAG, "showZoom failed", t);
        }
        btnExport.setEnabled(true);
        btnRun.setEnabled(true);
        btnRun.setText("▶ 开始跑分（预热 " + BENCH_WARMUP + " 帧 + 计时 " + BENCH_FRAMES + " 帧）");
        boolean ok = false;
        for (SgsrBenchmark.Result r : results) if (r.error == null) ok = true;
        setStatus(ok ? "状态：完成，结果见下方「① 跑分结果」（可点「导出」回传 JSON）"
                : "状态：未拿到有效结果 —— 详情见下方「① 跑分结果」里的错误行");
        if (glView != null) glView.requestRender();
    }

    /** 看门狗：卡住也要给结论，绝不无声无息。 */
    private final Runnable benchWatchdog = new Runnable() {
        @Override public void run() {
            if (benchDone) return;
            Log.w(TAG, "bench watchdog fired");
            diag("watchdog fired");
            resultText.setText(resultText.getText()
                    + "\n\n⚠ 超时：" + (BENCH_TIMEOUT_MS / 1000) + " 秒内没有返回结果。\n"
                    + "可能卡在 shader 编译或 glFinish。请把这段文字截图反馈。\n"
                    + "\n— 诊断 —\n" + diagLog);
            btnRun.setEnabled(true);
            btnRun.setText("▶ 开始跑分（预热 " + BENCH_WARMUP + " 帧 + 计时 " + BENCH_FRAMES + " 帧）");
            setStatus("状态：超时（" + (BENCH_TIMEOUT_MS / 1000) + " 秒）—— 详情见下方结果区");
        }
    };

    private void showAB(List<SgsrBenchmark.Result> results) {
        abRow.removeAllViews();
        for (SgsrBenchmark.Result r : results) {
            if (r.preview == null) continue;
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setAdjustViewBounds(true);
            Bitmap thumb = Bitmap.createScaledBitmap(r.preview, 240,
                    r.preview.getHeight() * 240 / r.preview.getWidth(), true);
            iv.setImageBitmap(thumb);
            TextView label = new TextView(this);
            label.setText(r.backend + " " + String.format("%.2fms", r.p50Us / 1000f));
            label.setTextColor(Color.WHITE);
            label.setGravity(Gravity.CENTER);
            label.setTextSize(11);
            col.addView(iv, new LinearLayout.LayoutParams(240, ViewGroup.LayoutParams.WRAP_CONTENT));
            col.addView(label, new LinearLayout.LayoutParams(240, ViewGroup.LayoutParams.WRAP_CONTENT));
            abRow.addView(col);
        }
    }

    /**
     * 1:1 放大镜：三个后端在同一坐标各裁一块**原尺寸**图，横排成表。
     *
     * 为什么必须 1:1：整图缩到 480 宽导出去看，等于先把差异平均掉了 —— 上次回传的
     * 那张 A/B 拼图三块几乎一模一样，就是 2 倍下采样的结果，证明不了任何事。
     * 裁块不缩放，才能在手机屏幕上直接看出「锯齿 / 糊 / 锐化白边」。
     */
    private Bitmap buildZoomSheet() {        List<SgsrBenchmark.Result> rs = new ArrayList<>();
        for (SgsrBenchmark.Result r : lastResults) if (r.preview != null) rs.add(r);
        if (rs.isEmpty()) return null;
        int outW = rs.get(0).preview.getWidth();
        int outH = rs.get(0).preview.getHeight();
        int S = Math.max(96, Math.min(320, Math.min(outW, outH) / 2));
        // 三个采样点（相对坐标）：合成图的文字在左下、真帧的 UI 多在中部、边缘斜线在右下
        float[][] anchors = {{0.10f, 0.82f}, {0.50f, 0.45f}, {0.78f, 0.68f}};
        String[] names = {"文字/UI", "中心", "斜线/边缘"};
        int labelW = 78, headH = 28, gap = 4;
        int cols = rs.size();
        int W = labelW + cols * (S + gap);
        int H = headH + anchors.length * (S + gap) + 8;
        Bitmap sheet = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(sheet);
        c.drawColor(Color.rgb(16, 16, 20));
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setTextSize(13);
        for (int i = 0; i < cols; i++) {
            SgsrBenchmark.Result r = rs.get(i);
            c.drawText(r.backend + "  " + String.format("%.2fms", r.p50Us / 1000f),
                    labelW + i * (S + gap) + 3, 18, p);
        }
        p.setTextSize(12);
        p.setColor(Color.rgb(150, 195, 235));
        for (int row = 0; row < anchors.length; row++) {
            int y0 = headH + row * (S + gap);
            int cx = (int) (outW * anchors[row][0]);
            int cy = (int) (outH * anchors[row][1]);
            int left = Math.max(0, Math.min(outW - S, cx - S / 2));
            int top = Math.max(0, Math.min(outH - S, cy - S / 2));
            c.drawText(names[row], 4, y0 + S / 2f, p);
            for (int i = 0; i < cols; i++) {
                Bitmap crop = Bitmap.createBitmap(rs.get(i).preview, left, top, S, S);
                c.drawBitmap(crop, labelW + i * (S + gap), y0, null);
                // 不 recycle：部分版本的子图与原图共享像素，回收会连带毁掉 preview
            }
        }
        return sheet;
    }

    private void showZoom(List<SgsrBenchmark.Result> results) {
        if (zoomView == null) return;
        Bitmap z = buildZoomSheet();
        if (z == null) {
            zoomView.setImageDrawable(null);
            return;
        }
        zoomView.setImageBitmap(z);
    }

    /**
     * 长跑：只跑 SGSR1，连续 {@link #LONG_SECONDS} 秒，按段统计。
     *
     * 它回答的是 M1 方案里「连续跑上千帧会不会崩/花屏/降频」这一项。
     * 单次 120 帧的 P50 看不出一台机器有没有热降频；连续 30 秒分段才看得出来。
     */
    private void runLongRun() {
        if (benchThread != null && benchThread.isAlive()) {
            setStatus("状态：上一轮还在跑，先等它结束");
            return;
        }
        benchDone = false;
        longRunning = true;
        diagLog.setLength(0);
        diag("long run, sample=" + currentSampleLabel());
        btnLong.setEnabled(false);
        btnRun.setEnabled(false);
        btnLong.setText("⏳ 长跑中… 0/" + LONG_SECONDS + " 秒");
        setStatus("状态：长跑开始（" + LONG_SECONDS + " 秒；期间别切后台，切了会掉帧）");
        longText.setText("长跑中…\n每 " + (LONG_SECONDS / LONG_SEGMENTS) + " 秒一段，跑完给三段 P50。");
        final Bitmap sample = currentSample();
        final String sampleName = currentSampleLabel();
        final long t0 = System.currentTimeMillis();
        ui.postDelayed(longWatchdog, (LONG_SECONDS + 45) * 1000L);
        try {
            benchThread = new Thread(() -> {
                List<SgsrBenchmark.SegResult> segs;
                OffscreenGl gl = new OffscreenGl();
                try {
                    String src = readAssetText("srlab/sgsr1.frag");
                    if (!gl.init()) throw new RuntimeException("离屏 GL 初始化失败：" + gl.error);
                    segs = SgsrBenchmark.longRun(src, sample, 4, LONG_SECONDS, LONG_SEGMENTS, sec -> {
                        final int s = sec;
                        ui.post(() -> {
                            if (!longRunning) return;
                            btnLong.setText("⏳ 长跑中… " + s + "/" + LONG_SECONDS + " 秒");
                            setStatus("状态：长跑 " + s + "/" + LONG_SECONDS + " 秒");
                        });
                    });
                    diag("long run done in " + (System.currentTimeMillis() - t0) + " ms");
                } catch (Throwable t) {
                    Log.e(TAG, "long run failed", t);
                    diag("long run failed: " + t);
                    segs = new ArrayList<>();
                    SgsrBenchmark.SegResult er = new SgsrBenchmark.SegResult();
                    er.label = "长跑";
                    er.error = String.valueOf(t);
                    segs.add(er);
                } finally {
                    gl.release();
                }
                final List<SgsrBenchmark.SegResult> out = segs;
                ui.post(() -> finishLong(out, sampleName));
            }, "lab-longrun");
            benchThread.start();
        } catch (Throwable t) {
            Log.e(TAG, "runLongRun threw", t);
            longRunning = false;
            finishLong(new ArrayList<>(), currentSampleLabel());
            setStatus("状态：长跑启动失败 —— " + t);
        }
    }

    private void finishLong(List<SgsrBenchmark.SegResult> segs, String sampleName) {
        longRunning = false;
        benchDone = true;
        ui.removeCallbacks(longWatchdog);
        longSegs.clear();
        longSegs.addAll(segs);
        StringBuilder sb = new StringBuilder();
        sb.append("样本：").append(sampleName).append("（SGSR1 连续 ")
                .append(LONG_SECONDS).append(" 秒）\n");
        if (segs.isEmpty()) sb.append("⚠ 没有结果，见诊断\n");
        for (SgsrBenchmark.SegResult s : segs) sb.append(s).append('\n');
        // 段间判读：末段 P50 比首段高 0.35ms 以上才叫「降频」，低于它是噪声
        if (segs.size() >= 2 && segs.get(0).error == null
                && segs.get(segs.size() - 1).error == null) {
            float first = segs.get(0).p50Us / 1000f;
            float last = segs.get(segs.size() - 1).p50Us / 1000f;
            float d = last - first;
            sb.append("判读：末段 − 首段 = ").append(String.format("%+.2fms", d));
            if (d > 0.35f) sb.append(" → 疑似热降频（后段明显变慢）");
            else if (d < -0.35f) sb.append(" → 后段更快（频率爬升/预热）");
            else sb.append(" → 段间稳定（漂移在噪声内）");
            sb.append('\n');
        }
        sb.append("\n— 诊断 —\n").append(diagLog);
        longText.setText(sb.toString());
        btnLong.setEnabled(true);
        btnRun.setEnabled(true);
        btnLong.setText("⏱ 长跑 " + LONG_SECONDS + " 秒（稳定性 / 热降频，只跑 SGSR1）");
        btnExport.setEnabled(true);
        boolean ok = false;
        for (SgsrBenchmark.SegResult s : segs) if (s.error == null) ok = true;
        setStatus(ok ? "状态：长跑完成，见下方「③ 长跑」" : "状态：长跑没拿到数据 —— 见结果里的错误行");
    }

    /** 长跑看门狗：卡住也要收尾，不能让按钮一直灰着。 */
    private final Runnable longWatchdog = new Runnable() {
        @Override public void run() {
            if (!longRunning) return;
            Log.w(TAG, "long watchdog fired");
            diag("long watchdog fired");
            longRunning = false;
            btnLong.setEnabled(true);
            btnRun.setEnabled(true);
            btnLong.setText("⏱ 长跑 " + LONG_SECONDS + " 秒（稳定性 / 热降频，只跑 SGSR1）");
            longText.setText("⚠ 长跑超时：超过 " + (LONG_SECONDS + 45) + " 秒没有收尾。\n"
                    + "可能卡在 glFinish / shader 编译，请截图反馈。\n\n— 诊断 —\n" + diagLog);
            setStatus("状态：长跑超时 —— 见下方「③ 长跑」");
        }
    };

    private void runNpuProbe() {
        btnNpu.setEnabled(false);
        npuText.setText("探测中…（最多 20 秒）");
        new Thread(() -> {
            final String log = NpuProbe.probe(this).toString();
            ui.post(() -> {
                lastNpuLog = log;
                npuText.setText(log);
                btnNpu.setEnabled(true);
                btnExport.setEnabled(true);
            });
        }, "npu-probe").start();
    }

    /** 导出：先存 JSON，再存 A/B 对比拼图 PNG，都到系统「下载」（SAF）。 */
    private void exportAll() {
        pendingJson = buildResultJson();
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, "m1-benchmark-" + stamp + ".json");
        startActivityForResult(intent, REQ_EXPORT_JSON);
    }

    private String pendingJson;
    private Bitmap cachedSheet;
    private final String stamp = String.valueOf(System.currentTimeMillis());

    private String buildResultJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"app\": \"DualPane M1画质实验室\",\n");
        String ver;
        try {
            ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            ver = "unknown";
        }
        sb.append("  \"version\": \"").append(esc(ver)).append("\",\n");
        sb.append("  \"device\": \"").append(android.os.Build.MODEL).append(" / ").append(android.os.Build.VERSION.RELEASE).append("\",\n");
        sb.append("  \"soc\": \"").append(android.os.Build.HARDWARE).append("\",\n");
        sb.append("  \"sample\": \"").append(esc(currentSampleLabel())).append("\",\n");
        sb.append("  \"benchmarks\": [\n");
        for (int i = 0; i < lastResults.size(); i++) {
            SgsrBenchmark.Result r = lastResults.get(i);
            sb.append("    {\"backend\":\"").append(r.backend).append("\"");
            if (r.error != null) {
                sb.append(",\"error\":\"").append(esc(r.error)).append("\"}");
            } else {
                sb.append(String.format(",\"p50_ms\":%.4f,\"p95_ms\":%.4f,\"min_ms\":%.4f,\"max_ms\":%.4f,\"frames\":%d,\"out\":%dx%d}",
                        r.p50Us / 1000f, r.p95Us / 1000f, r.minUs / 1000f, r.maxUs / 1000f,
                        r.frames, r.outW, r.outH));
            }
            sb.append(i + 1 < lastResults.size() ? ",\n" : "\n");
        }
        sb.append("  ],\n");
        sb.append("  \"longrun\": {\n");
        sb.append("    \"backend\": \"SGSR1\", \"seconds\": ").append(LONG_SECONDS)
                .append(", \"segments\": ").append(LONG_SEGMENTS).append(",\n");
        sb.append("    \"result\": [\n");
        for (int i = 0; i < longSegs.size(); i++) {
            SgsrBenchmark.SegResult s = longSegs.get(i);
            sb.append("      {\"label\":\"").append(esc(s.label)).append("\"");
            if (s.error != null) {
                sb.append(",\"error\":\"").append(esc(s.error)).append("\"}");
            } else {
                sb.append(String.format(",\"p50_ms\":%.4f,\"p95_ms\":%.4f,\"max_ms\":%.4f,"
                                + "\"frames\":%d,\"over_16_7\":%d,\"over_33\":%d}",
                        s.p50Us / 1000f, s.p95Us / 1000f, s.maxUs / 1000f,
                        s.frames, s.over16, s.over33));
            }
            sb.append(i + 1 < longSegs.size() ? ",\n" : "\n");
        }
        sb.append("    ]\n  },\n");
        sb.append("  \"npu_probe\": \"").append(esc(lastNpuLog.isEmpty() ? "未探测" : lastNpuLog)).append("\"\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (req == REQ_PICK_IMAGE) {
            // 相册真帧：按最长边 ≤ SAMPLE_MAX_SIDE 收一遍再当样本，4x 之后才不会 OOM
            try {
                Bitmap bmp = decodeBounded(uri, SAMPLE_MAX_SIDE);
                if (bmp == null) {
                    Toast.makeText(this, "这张图读不出来，换一张试试", Toast.LENGTH_LONG).show();
                    return;
                }
                if (pickedBitmap != null && pickedBitmap != ndsFrame) pickedBitmap.recycle();
                pickedBitmap = bmp;
                pickedLabel = "相册图 " + bmp.getWidth() + "x" + bmp.getHeight();
                sampleIndex = 3;
                updateSampleButtons();
                loadSampleIntoRenderer();
                Toast.makeText(this, "已选：" + pickedLabel + "（4x 后 "
                        + (bmp.getWidth() * 4) + "x" + (bmp.getHeight() * 4) + "）",
                        Toast.LENGTH_LONG).show();
            } catch (Throwable t) {
                Log.e(TAG, "pick image failed", t);
                Toast.makeText(this, "选图失败：" + t, Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (req == REQ_EXPORT_JSON) {
            try (java.io.OutputStream os = getContentResolver().openOutputStream(uri)) {
                os.write(pendingJson.getBytes(StandardCharsets.UTF_8));
            } catch (Throwable t) {
                Toast.makeText(this, "JSON 导出失败：" + t, Toast.LENGTH_LONG).show();
                return;
            }
            // JSON 存好后，再让用户选位置存「证据图」（1:1 放大镜 + 整体缩略）
            cachedSheet = buildProofSheet();
            Bitmap sheet = cachedSheet;
            if (sheet != null) {
                Intent png = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                png.addCategory(Intent.CATEGORY_OPENABLE);
                png.setType("image/png");
                png.putExtra(Intent.EXTRA_TITLE, "m1-zoom-" + stamp + ".png");
                startActivityForResult(png, REQ_EXPORT_PNG);
            } else {
                Toast.makeText(this, "结果 JSON 已保存，请回传", Toast.LENGTH_LONG).show();
            }
        } else if (req == REQ_EXPORT_PNG) {
            try (java.io.OutputStream os = getContentResolver().openOutputStream(uri)) {
                Bitmap toSave = cachedSheet != null ? cachedSheet : buildProofSheet();
                if (toSave != null) toSave.compress(Bitmap.CompressFormat.PNG, 100, os);
                cachedSheet = null;
                Toast.makeText(this, "JSON + 1:1 对比图已保存，请回传", Toast.LENGTH_LONG).show();
            } catch (Throwable t) {
                Toast.makeText(this, "PNG 导出失败：" + t, Toast.LENGTH_LONG).show();
            }
        }
    }

    /**
     * 导出的唯一一张证据图：上半 = 1:1 放大镜（判伪影），下半 = 480 宽整体缩略（看观感）。
     * 只让用户选一次保存位置，少两次 SAF 弹窗。
     */
    private Bitmap buildProofSheet() {
        Bitmap zoom = buildZoomSheet();
        Bitmap montage = buildABSheet();
        if (zoom == null) return montage;
        if (montage == null) return zoom;
        int head = 26;
        int W = Math.max(zoom.getWidth(), montage.getWidth());
        int H = head + zoom.getHeight() + head + montage.getHeight() + 8;
        Bitmap sheet = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(sheet);
        c.drawColor(Color.rgb(16, 16, 20));
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.rgb(240, 210, 130));
        p.setTextSize(15);
        c.drawText("1:1 放大镜（原尺寸裁切，不缩放）", 6, 18, p);
        c.drawBitmap(zoom, (W - zoom.getWidth()) / 2f, head, null);
        int y2 = head + zoom.getHeight() + 4;
        p.setColor(Color.rgb(150, 195, 235));
        c.drawText("整体缩略 480 宽（只看构图/观感，判伪影用上半）", 6, y2 + 16, p);
        c.drawBitmap(montage, (W - montage.getWidth()) / 2f, y2 + head, null);
        return sheet;
    }

    /** 把各后端输出图纵向拼成一张对比大图，并标注后端名与 P50。 */
    private Bitmap buildABSheet() {
        List<Bitmap> imgs = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (SgsrBenchmark.Result r : lastResults) {
            if (r.preview == null) continue;
            imgs.add(r.preview);
            labels.add(r.backend + "  P50=" + String.format("%.3f", r.p50Us / 1000f) + "ms");
        }
        if (imgs.isEmpty()) return null;
        // 统一宽度 480
        int w = 480, labelH = 34;
        int totalH = 0;
        for (Bitmap b : imgs) totalH += labelH + b.getHeight() * w / b.getWidth();
        Bitmap sheet = Bitmap.createBitmap(w, totalH, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(sheet);
        c.drawColor(Color.rgb(20, 20, 24));
        android.graphics.Paint paint = new android.graphics.Paint();
        paint.setColor(Color.WHITE);
        paint.setTextSize(22);
        int y = 0;
        for (int i = 0; i < imgs.size(); i++) {
            c.drawText(labels.get(i), 8, y + 26, paint);
            y += labelH;
            Bitmap scaled = Bitmap.createScaledBitmap(imgs.get(i), w, imgs.get(i).getHeight() * w / imgs.get(i).getWidth(), true);
            c.drawBitmap(scaled, 0, y, null);
            y += scaled.getHeight();
            scaled.recycle();
        }
        return sheet;
    }

    @Override
    protected void onResume() {
        super.onResume();
        // GLSurfaceView 必须跟随 Activity 生命周期，否则 surface 重建后预览会一直黑
        if (glView != null) {
            glView.onResume();
            glView.requestRender();
        }
    }

    @Override
    protected void onPause() {
        if (glView != null) glView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(benchWatchdog);
        ui.removeCallbacks(longWatchdog);
        if (glView != null) glView.onPause();
        super.onDestroy();
    }

    /** GLSurfaceView renderer：只负责显示样本原图（预览）。基准改走离屏 EGL，见 runBench()。 */
    private final class LabRenderer implements GLSurfaceView.Renderer {

        private Bitmap preview;
        private int tex = -1, prog = -1, vao = -1, vbo = -1;

        void setPreview(Bitmap b) { this.preview = b; glView.requestRender(); }

        @Override public void onSurfaceCreated(GL10 gl, EGLConfig cfg) {
            GLES30.glClearColor(0, 0, 0, 1);
            int[] t = new int[1]; GLES30.glGenTextures(1, t, 0); tex = t[0];
            prog = buildPreviewProgram();
        }

        private int buildPreviewProgram() {
            // Bitmap 行序自上而下，GL 纹理 v=0 在底部：翻转 Y 才能正立显示。
            String vs = "#version 300 es\nlayout(location=0) in vec2 aPos;layout(location=0) out vec2 vUv;" +
                    "void main(){vUv=vec2(aPos.x*0.5+0.5, 0.5-aPos.y*0.5);gl_Position=vec4(aPos,0,1);}";
            String fs = "#version 300 es\nprecision mediump float;uniform sampler2D s;layout(location=0) in vec2 vUv;" +
                    "layout(location=0) out vec4 o;void main(){o=texture(s,vUv);}";
            int v = GLES30.glCreateShader(GLES30.GL_VERTEX_SHADER);
            GLES30.glShaderSource(v, vs); GLES30.glCompileShader(v);
            int f = GLES30.glCreateShader(GLES30.GL_FRAGMENT_SHADER);
            GLES30.glShaderSource(f, fs); GLES30.glCompileShader(f);
            int p = GLES30.glCreateProgram(); GLES30.glAttachShader(p, v); GLES30.glAttachShader(p, f);
            GLES30.glLinkProgram(p); GLES30.glDeleteShader(v); GLES30.glDeleteShader(f);
            return p;
        }

        @Override public void onSurfaceChanged(GL10 gl, int w, int h) { GLES30.glViewport(0, 0, w, h); }

        @Override public void onDrawFrame(GL10 gl) {
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
            if (preview == null) return;
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1);
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA,
                    preview.getWidth(), preview.getHeight(), 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE,
                    bmpBuf(preview));
            GLES30.glUseProgram(prog);
            int loc = GLES30.glGetUniformLocation(prog, "s");
            if (loc >= 0) GLES30.glUniform1i(loc, 0);
            if (vao < 0) {
                int[] va = new int[1]; GLES30.glGenVertexArrays(1, va, 0); vao = va[0];
                int[] vb = new int[1]; GLES30.glGenBuffers(1, vb, 0); vbo = vb[0];
                float[] quad = {-1,-1, 1,-1, -1,1, -1,1, 1,-1, 1,1};
                java.nio.FloatBuffer fb = java.nio.ByteBuffer.allocateDirect(quad.length*4)
                        .order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
                fb.put(quad).position(0);
                GLES30.glBindVertexArray(vao);
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo);
                GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.length*4, fb, GLES30.GL_STATIC_DRAW);
                GLES30.glEnableVertexAttribArray(0);
                GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0);
            }
            GLES30.glBindVertexArray(vao);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6);
        }

        private java.nio.ByteBuffer bmpBuf(Bitmap b) {
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocateDirect(b.getWidth()*b.getHeight()*4)
                    .order(java.nio.ByteOrder.nativeOrder());
            b.copyPixelsToBuffer(buf); buf.position(0); return buf;
        }
    }

    private String readAssetText(String name) throws Exception {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] b = new byte[4096]; int n;
            while ((n = in.read(b)) > 0) bos.write(b, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
