package io.dualpane.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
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
    private Button btnSample, btnRun, btnNpu, btnExport;
    private Button[] sampleBtns;

    private static final String[] SAMPLES = {"测试图 A：色条+网格", "测试图 B：文字+斜线"};
    // 保留字段仅为兼容历史 JSON；0.1.70 起页面不再加载游戏截图，避免误认为进了游戏。
    private static final String[] SAMPLE_ASSETS = {
            "srlab/sample_nds_top.png", "srlab/sample_nds_bottom.png"
    };
    private int sampleIndex = 0;

    private final List<SgsrBenchmark.Result> lastResults = new ArrayList<>();
    private String lastNpuLog = "";

    /** 跑分：预热/计时帧数。原来 30+200，帧数只影响统计稳定度，降到 20+120 让首轮结果快一倍。 */
    private static final int BENCH_WARMUP = 20;
    private static final int BENCH_FRAMES = 120;
    /** 看门狗：超过这个时间没拿到结果，就明确告诉用户超时，而不是一直「跑分中…」 */
    private static final long BENCH_TIMEOUT_MS = 90_000L;

    private static final String TAG = "DualPaneLab";

    /** 正在跑分的工作线程；非空且存活时忽略重复点击 */
    private Thread benchThread;
    /** 本次跑分是否已经出结论（用于看门狗判断） */
    private volatile boolean benchDone = true;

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
        abScroll.addView(abRow);
        panel.addView(abScroll);

        panel.addView(section("② LiteRT NPU 可达性探测（Play services / Hexagon）"));
        btnNpu = bigBtn("探测 NPU delegate 是否可达", v -> runNpuProbe());
        panel.addView(btnNpu);
        npuText = monoText("尚未探测。\n探测只读设备状态，不改任何设置。");
        panel.addView(npuText);

        panel.addView(section("③ 导出（回传给开发者）"));
        btnExport = bigBtn("导出结果 JSON + A/B 图片到「下载」", v -> exportAll());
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
        sampleIndex = idx;
        updateSampleButtons();
        loadSampleIntoRenderer();
        Toast.makeText(this, "已选：" + SAMPLES[idx], Toast.LENGTH_SHORT).show();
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
        renderer.setPreview(testPattern(sampleIndex));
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
            diag("click run, sample=" + SAMPLES[sampleIndex]);
            btnRun.setEnabled(false);
            btnExport.setEnabled(false);
            btnRun.setText("⏳ 跑分中…（预热 " + BENCH_WARMUP + " 帧 + 计时 " + BENCH_FRAMES + " 帧）");
            setStatus("状态：已开始，正在创建离屏 GL 上下文…");
            Toast.makeText(this, "开始跑分…", Toast.LENGTH_SHORT).show();
            resultText.setText("跑分中…\n① 正在创建离屏 GL 上下文（EGL14 / GLES3 / pbuffer）");
            ui.postDelayed(benchWatchdog, BENCH_TIMEOUT_MS);

            final Bitmap sample = testPattern(sampleIndex);
            final String sampleName = SAMPLES[sampleIndex];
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
            finishBench(new ArrayList<>(), SAMPLES[sampleIndex]);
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
        sb.append("  \"sample\": \"").append(SAMPLES[sampleIndex]).append("\",\n");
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
        if (req == REQ_EXPORT_JSON) {
            try (java.io.OutputStream os = getContentResolver().openOutputStream(uri)) {
                os.write(pendingJson.getBytes(StandardCharsets.UTF_8));
            } catch (Throwable t) {
                Toast.makeText(this, "JSON 导出失败：" + t, Toast.LENGTH_LONG).show();
                return;
            }
            // JSON 存好后，再让用户选位置存 A/B 对比拼图
            cachedSheet = buildABSheet();
            Bitmap sheet = cachedSheet;
            if (sheet != null) {
                Intent png = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                png.addCategory(Intent.CATEGORY_OPENABLE);
                png.setType("image/png");
                png.putExtra(Intent.EXTRA_TITLE, "m1-ab-" + stamp + ".png");
                startActivityForResult(png, REQ_EXPORT_PNG);
            } else {
                Toast.makeText(this, "结果 JSON 已保存，请回传", Toast.LENGTH_LONG).show();
            }
        } else if (req == REQ_EXPORT_PNG) {
            try (java.io.OutputStream os = getContentResolver().openOutputStream(uri)) {
                Bitmap toSave = cachedSheet != null ? cachedSheet : buildABSheet();
                if (toSave != null) toSave.compress(Bitmap.CompressFormat.PNG, 100, os);
                cachedSheet = null;
                Toast.makeText(this, "JSON + 对比图已保存到「下载」，请回传", Toast.LENGTH_LONG).show();
            } catch (Throwable t) {
                Toast.makeText(this, "PNG 导出失败：" + t, Toast.LENGTH_LONG).show();
            }
        }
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
