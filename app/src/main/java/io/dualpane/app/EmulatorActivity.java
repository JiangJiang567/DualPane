package io.dualpane.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 主机手机上的游戏画面：双屏 + 下屏触摸 + 叠在底部的软按键。
 *
 * 帧由 MjpegServer 的 emu-clock 线程统一推进（60Hz，与推流帧率解耦），
 * 本界面只做「取一份快照画出来」，不自己跑帧。
 *
 * 两块屏用自绘的 {@link ScreenView}：默认整数倍 + 最近邻，像素方方正正不发虚；
 * 顶栏「像素/铺满」可切成双线性铺满（想尽量占满屏幕时用）。
 */
public class EmulatorActivity extends Activity {

    private CoreSource core;
    private FrameLayout root;
    /** 屏幕层：两块屏的矩形由 {@link #layoutScreens()} 精确算出来，不再交给 LinearLayout 的权重 */
    private FrameLayout screenLayer;
    private ScreenView topView;
    private ScreenView bottomView;
    /** 0.1.72：唯一按键层，横屏槽位表；画面优先，半透明压在画面边缘 */
    private FrameLayout keyLayer;
    /** 【0.1.205】手柄模式档位：简易档只留十字 + A/B + Select/Start（FC/NES 默认） */
    private boolean padSimple;
    private final java.util.ArrayList<StickView> sticks = new java.util.ArrayList<>();
    private LayoutSpec layoutSpec;
    private int appliedLayoutMode = -1;
    /** 0.1.111-fix4：手柄模式——主机只当手柄，两块屏都投给副屏 */
    private boolean padOnly = false;
    private boolean lastMainBottom = false;
    private int lastClientCount = -1;
    private long lastGeomSig = -1L;
    /**
     * 【0.1.190】「布局:」诊断行的节流状态。
     * 这一行原来每次 layoutScreens() 都写；真机现场里同一句刷了 654 行、把 native-stage.txt
     * 尾部 128KB 整段占满，NDS 的帧/吞吐/看门狗行全被挤出可读窗口（FF3 那次现场就是这么丢的）。
     * 现在：几何一变立刻写；几何没变只累计，最多 5 秒落一行带「同上 ×N」的心跳。
     */
    private String lastLayoutNote;
    private int layoutNoteDup;
    private long layoutNoteMs;

    // ---- 0.1.62 调整：多级菜单 / 拖动摆放 / 按键编辑 ----
    /** 拖动摆放：-1 不拖，0 上屏，1 下屏 */
    private int dragSid = -1;
    private float dragLastX, dragLastY;
    private FrameLayout adjustPanel;
    private LinearLayout panelBody;
    private TextView panelTitle;
    /** 0 关闭 / 1 一级 / 2 屏参数 / 3 按键设置 */
    private int panelLevel;
    /** 【0.1.255】面板遥控：按住的手柄键，用来识别 Start+Select 组合开面板 */
    private final java.util.HashSet<Integer> heldKeys = new java.util.HashSet<>();
    private int panelSid = AdjustBus.TOP;
    /**
     * 按键布局层（0.1.101）：登记 / 拖动 / 旋转 / 应用偏移全部交给它。
     * 与内置小游戏共用同一实现、同一份 AdjustBus 数据，同名按键天然同步。
     */
    private KeyPadLayout keyPad;
    private boolean keyEdit;
    private String selKey;
    private DirLabels dirLabels;
    private long lastAdjustVer = -1L;
    /** 0.1.62：布局模式——专门的「摆位置」模式，长按后拖屏幕、拖按键 */
    private boolean layoutMode;
    private TextView layoutModeBtn;
    /** 长按后正在拖的那个按键（null = 没有在拖） */
    private View dragKey;
    private int layoutTick;
    /** 0.1.57 单视口自检行：源尺寸/显示尺寸/画布/旋转/镜像，由内核给，Java 不再自己算方向 */
    private String geomText = "";
    private TextView hint;
    private TextView modeBtn;
    /** 游戏里的布局切换按钮（横屏/竖屏/单上屏/单下屏） */
    private TextView layoutBtn;
    // ---- 0.1.84 单按钮收纳 ----
    /** 画面中间上部那颗半透明「⚙」：收起态 alpha 0.35，点一下展开设置清单 */
    private TextView quickBtn;
    /** 展开后的设置清单（像素缩放 / 布局 / 布局调整 / 布局模式 / 画幅 / 收起） */
    private LinearLayout quickPanel;
    /** ⚙ 面板的限高滚动壳：横屏下四组卡片超过屏幕高度，不能让下面的组被裁掉 */
    private android.widget.ScrollView quickPanelScroll;
    private boolean quickOpen;
    /** 清单里的「布局：xxx」行，展开时回填当前布局名 */
    private TextView quickLayoutRow;
    /** 当前分组容器：addQuickRow 把按钮挂到这里（0.1.119 分组卡片） */
    private LinearLayout quickCurrentGroup;
    private static final int Q_ACCENT = Color.parseColor("#F0B429");
    private static final int Q_TEXT = Color.parseColor("#E6EDF3");
    private static final int Q_MUTED = Color.parseColor("#8B949E");
    private static final int Q_BORDER = Color.parseColor("#30363D");
    private static final int Q_CARD = Color.parseColor("#F2161B22");
    /** 画幅开关：true = 把内核压成竖条的帧反向拉伸还原成 5:3（默认） */
    private boolean unsqueeze = true;
    private TextView aspectBtn;
    /** 当前按下的按键位掩码（NDS 与 3DS 的 0-11 位序一致） */
    private int keyMask = 0;

    /** 0.1.67：导出走 ACTION_CREATE_DOCUMENT（Android 11+ 的 Android/data 文件管理器进不去） */
    private static final int REQ_EXPORT_JSON = 2001;
    private String pendingExportText;
    private String pendingExportLabel;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean ticking = false;

    // 0.1.72：物理键盘/手柄映射 + 虚拟键自动隐藏
    private InputMapping inputMapping;
    /** auto=外部输入时隐藏，always=常显，hidden=常隐 */
    private String keysMode = "auto";
    private boolean externalInputActive = false;
    private final Runnable restoreKeys = () -> {
        externalInputActive = false;
        refreshKeyVisibility();
    };

    private static final int A = 1;
    private static final int B = 1 << 1;
    private static final int SELECT = 1 << 2;
    private static final int START = 1 << 3;
    private static final int RIGHT = 1 << 4;
    private static final int LEFT = 1 << 5;
    private static final int UP = 1 << 6;
    private static final int DOWN = 1 << 7;
    private static final int R = 1 << 8;
    private static final int L = 1 << 9;
    private static final int X = 1 << 10;
    private static final int Y = 1 << 11;
    /** 【0.1.307】PS1 多出来的两颗肩键：主机侧给 L2/R2，L3/R3（摇杆按下）只在副屏那套上给 */
    private static final int L2 = 1 << 12;
    private static final int R2 = 1 << 13;

    private String hintBase = "";
    private String baseHint = "";
    /** 0.1.72：画面优先，虚拟键半透明压在画面边缘（约 70% 不透明） */
    /** 0.1.101：颜色只在 KeyPadSkin 定义一次，摇杆等复用同一常量 */
    private static final String KEY_BG = KeyPadSkin.BG;
    private static final String KEY_BG_DOWN = KeyPadSkin.BG_DOWN;
    private String topSid = "nds.top";
    private String bottomSid = "nds.bottom";
    /** 0.1.138：单屏内核（NES）只画一块屏 */
    private boolean singleScreen;
    private int lastShown = -1;
    /** 0.1.96：内核致命错误提示只显示一次，别每帧刷 TextView。 */
    private boolean fatalShown;
    private boolean pixelPerfect = true;
    /** 0.1.131：整数倍缩放档。开着时按 floor(可用倍数) 画并居中，像素在屏幕上等大，不再有 4/5 像素交替的宽度差 */
    private boolean integerScale = false;
    /** 0.1.90 前端滤镜档位：0=关（原路径）1=保边 2=锐利(Catmull-Rom) 3=像素画 4=锐利+ */
    private int currentFilter = 0;
    /** 0.1.93 色彩档：0 关 / 1 标准 / 2 NDS LCD / 3 3DS 浓艳 */
    private int currentTint = 0;
    private TextView filterBtn;
    private TextView tintBtn;
    /** 【0.1.300】Q5 锐利强度（0~100）：Catmull-Rom 与纯双线性的混合比例，只在「锐利」档生效。
     *  100 = 纯三次核（老行为）；越低越软，用来给「太锐出白边」的 2D 游戏降火。 */
    private int sharpStrength = 100;
    private LinearLayout sharpRow;
    private TextView sharpLabel;
    private android.widget.SeekBar sharpSeek;
    /** 0.1.113：实时帧率角标（PerfProbe 快照，0.5s 刷新）；默认开，可在 ⚙ 面板里关 */
    private TextView fpsOverlay;
    private boolean fpsOverlayOn = true;
    /** 【0.1.174】触摸坐标显示（诊断用）：看触屏点不准到底是映射偏了还是游戏没响应 */
    private boolean touchHudOn = false;
    /** 【0.1.259】调试项开关：帧率角标 / 触摸坐标尺 / 内存修改 / 布局模式 这些只有调内核、
     *  量按键映射时才有用，默认不出现在 ⚙ 面板里。长按 ⚙ 2 秒切一次（玩家不会碰巧按到）。 */
    private boolean debugItems = false;
    private LinearLayout debugGroup;
    private final java.util.ArrayList<TextView> debugRows = new java.util.ArrayList<>();
    private TextView touchHud;
    /** 【0.1.176】⚙ 工具组里的开关按钮，点一次就能开/关坐标尺 */
    private TextView touchHudBtn;
    /** 上次写进角标的文字（相同就不 setText，省掉每帧的 UI 重排） */
    private String fpsTextLast = "";
    /** 0.1.114：加速倍率（1/2/3），按内核各存一份偏好 */
    private int turboSpeed = 1;
    /** 加速档落盘用的 key：0.1.317 起复古内核单列一份，免得和 NDS 互相覆盖 */
    private String turboKey = "turboNds";
    private TextView turboBtn;
    /** 【0.1.215】开加速那一刻的常驻内存基线（MB）；-1 表示当前没开加速 */
    private long turboRssBase = -1;
    /** 0.1.144+lib26：3DS 画质按钮（自动降档时要改按钮文字） */
    private TextView qualityBtn;
    /** 0.1.144+lib26：画质守卫状态（连续超标次数 / 上次检查时间 / 是否已经提示过最低档） */
    private long autoQCheckAt;
    private int autoQHits;
    private boolean autoQFloorNoted;
    /** 【0.1.265】NDS 自动档探针：计时起点 / 上次采样 / 是否已判定（只测一次） */
    private long ndsProbeStart;
    private long ndsProbeSampleAt;
    private boolean ndsProbeDone;
    /** 【0.1.266】探针判「2x 撑不住」时问用户要不要切 1x 的对话框（只弹一次） */
    private android.app.AlertDialog ndsTierDlg;
    /** 顶部提示条的临时文案（自动降档等），到点自动回到常规「帧 N」 */
    private String notice;
    private long noticeUntil;
    /** 【0.1.191】冷编译说明条：全黑时告诉用户「正在准备画面」，不是卡死 */
    private TextView compileNotice;
    /** 上一次「帧号真的变了」的时刻；帧不涨才是卡住的判据（画面静止但内核在跑不算） */
    private long lastFrameAdvanceMs;
    /** 本轮「帧停止推进」的起点，归零表示已经恢复 */
    private long stallSince;
    /** 编译状态轮询计数（每 8 个 tick 查一次内核，约 130ms） */
    private int compilePollTick;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!ticking) return;
            CoreSource c = core;
            if (c != null && c.isReady()) {
                fatalShown = false;
                int f = c.frameIndex();
                // 只在真有新帧时换图：内核原地改同一张 Bitmap，硬件加速 Canvas 按
                // generationId 缓存纹理，直接复用会永远停在第一帧（真机全黑）。
                if (f != lastShown) {
                    lastShown = f;
                    lastFrameAdvanceMs = SystemClock.uptimeMillis();
                    // 0.1.91：走「活图」，不再每帧新建 Bitmap（NDS 196KB/屏、3DS 最高 3.5MB/屏，
                    // 60fps 双屏的分配量足以把 GC 抖动带进帧时间）。拿不到 genId 通知时自动退回拷贝。
                    Bitmap t = c.snapshotLive(topSid);
                    if (t != null) topView.setBitmap(t);
                    Bitmap b = c.snapshotLive(bottomSid);
                    if (b != null) bottomView.setBitmap(b);
                    // 出帧后画幅可能变（换 ROM / 宽屏游戏 / 内核改旋转）：变了就重排一次
                    if (geomSignature() != lastGeomSig) {
                        maybeReseedOnAspect();
                        layoutScreens();
                    }
                }
                if (f >= 0) {
                    // 几何自检每秒刷一次（字符串拼接不必每帧做）
                    if (f % 60 == 0 || geomText.isEmpty()) {
                        String g = Emulator3DS.geometry();
                        if (!g.isEmpty()) geomText = g;
                        // 0.1.98：探针报告带上当前档位，方便 adb 抓日志时知道是哪一档的数据
                        PerfProbe.setTag(perfTag());
                    }
                    // 【0.1.257】底部状态行默认不出：出帧计数 + 内核名 + 布局名对玩游戏没用，
                    // NDS/3DS 都常驻一行小字，既压画面又干扰看字。只在临时提示（自动降档、
                    // 加速自动关等）出现时露一下，提示过点自动收回去。
                    if (notice != null && SystemClock.uptimeMillis() < noticeUntil) {
                        if (hint.getVisibility() != View.VISIBLE) hint.setVisibility(View.VISIBLE);
                        hint.setText(notice);
                    } else if (hint.getVisibility() == View.VISIBLE) {
                        hint.setVisibility(View.GONE);
                        notice = null;
                    }
                    // 0.1.113：角标每 15 帧（约 0.25s）探一次，内部还有 0.5s 节流，
                    // 文字只在数值真的变了才 setText，避免 60fps 下白刷 UI。
                    if (f % 15 == 0) updateFpsOverlay();
                    // 【0.1.191】冷编译 / 疑似卡死两态提示（内部约 130ms 一次）
                    if ((++compilePollTick % 8) == 0) updateCompileNotice();
                    // 0.1.144+lib26：掉帧守卫（内部 1 秒一次，几乎不占时间）
                    autoQualityGuard();
                    // 【0.1.265】NDS 自动档探针（只在本机第一次跑 NDS 时有一次）
                    ndsAutoProbe();
                }
            } else if (c instanceof Emulator3DS && !fatalShown) {
                // 0.1.96：内核异常后已停帧，给个明确提示，别让用户以为画面只是卡了。
                String err = ((Emulator3DS) c).fatalError();
                if (err != null && !err.isEmpty()) {
                    fatalShown = true;
                    String first = err.split("\n", 2)[0];
                    hint.setVisibility(View.VISIBLE);
                    hint.setText("内核已停止：" + (first.length() > 100 ? first.substring(0, 100) : first));
                }
            }
            // 调整状态被别人改过（副屏网页 /api/adjust）：立刻跟着重排，做到实时同步
            if (AdjustBus.version() != lastAdjustVer) {
                lastAdjustVer = AdjustBus.version();
                layoutScreens();
                applyKeyOverrides();
            }
            // 副屏连上/断开后就地切布局（每秒查一次，不每帧都算）
            if ((++layoutTick % 60) == 0) applyLayout(false);
            ui.postDelayed(this, 16);
        }
    };

    /**
     * 【0.1.191】冷编译 / 疑似卡死两态提示。
     *
     * 判据刻意不是「画面黑」——两种情况都黑，但性质完全相反：
     *   帧号还在涨          → 正常（游戏静止画面但内核在跑，不打扰）
     *   帧停了≥1s 且内核在编 → 首次启动在编着色器，告诉用户「已处理 N 个 / 已等待 X 秒」
     *   帧停了≥90s 且没在编 → 这才是真卡住（马里奥那种 guest 死锁就是这一类）
     * 「在编」来自内核的 g_compile_active，只有程序真的卡在 Create()/Link() 时才为真。
     */
    private void updateCompileNotice() {
        long now = SystemClock.uptimeMillis();
        long idle = now - lastFrameAdvanceMs;
        if (idle < 900) {
            stallSince = 0;
            if (compileNotice.getVisibility() != View.GONE) {
                compileNotice.setVisibility(View.GONE);
            }
            return;
        }
        if (stallSince == 0) stallSince = now - idle;
        if (!(core instanceof Emulator3DS)) {
            if (compileNotice.getVisibility() != View.GONE) {
                compileNotice.setVisibility(View.GONE);
            }
            return;
        }
        long[] st = Emulator3DS.compileState();
        boolean compiling = st != null && st[0] == 1;
        long total = st != null ? st[2] : 0;
        long waited = now - stallSince;
        if (compiling) {
            if (waited < 1000) return;   // 刚黑一下，不值得弹字
            showCompileNotice("首次启动正在准备画面（编译图形程序）\n已处理 " + total
                    + " 个 · 已等待 " + (waited / 1000) + " 秒\n只需一次，之后启动会快很多，请勿退出");
        } else if (waited >= 90000) {
            showCompileNotice("已 " + (waited / 1000)
                    + " 秒没有画面更新\n可能已停止响应：退回库页后可导出日志反馈");
        } else if (compileNotice.getVisibility() != View.GONE) {
            compileNotice.setVisibility(View.GONE);
        }
    }

    private void showCompileNotice(String text) {
        if (!text.contentEquals(compileNotice.getText())) {
            compileNotice.setText(text);
        }
        if (compileNotice.getVisibility() != View.VISIBLE) {
            compileNotice.setVisibility(View.VISIBLE);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        core = EmulatorCoreHolder.core();
        // 0.1.115：每次进入模拟器都视为一次新载入，上一轮的冻结地址已经失效，
        // 两边都要清（内核侧每帧还在按旧地址回写，不清会改到别的数据上）。
        MemTools.clearFrozen();
        MemTools.sync(core);
        AdjustBus.load(this);
        keyPad = new KeyPadLayout(this, this::toast);
        // 【0.1.205】档位按内核记：FC/NES 默认简易，NDS/3DS 默认标准
        padSimple = PadPreset.get(this, padSysKey()) == PadPreset.SIMPLE;
        inputMapping = InputMapping.load(this);
        keysMode = getSharedPreferences("dp_pref", MODE_PRIVATE)
                .getString("keysMode", "auto");
        // 0.1.114：加速倍率按内核各记一份（NDS 满速跑 3x 没压力，3DS 2x 更合适）
        // 【0.1.215】3DS 上限压到 2x：真机实测 3x 会让倍速掉到 0.31（比原速还慢三倍）
        // 【0.1.317】复古内核（GBA/MD/SFC/PS1/FC）共用一份 "turboRetro"，不占 NDS 的口味
        turboKey = core instanceof Emulator3DS ? "turbo3ds"
                : RetroTools.platOf(core) != null ? "turboRetro" : "turboNds";
        turboSpeed = Math.max(1, Math.min(core instanceof Emulator3DS ? 2 : 3,
                getSharedPreferences("dp_pref", MODE_PRIVATE).getInt(turboKey, 1)));
        applyTurbo();

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // 【0.1.61】屏幕层自己算矩形：竖屏贴顶、横屏/单屏等比最大化居中。
        // 交给 LinearLayout 的 weight 分不出「短边吃满、长边按比例」，也没法让两屏贴顶
        // 而把剩下的空间整块留给按键。
        screenLayer = new FrameLayout(this);
        root.addView(screenLayer, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        topView = new ScreenView(this);
        bottomView = new ScreenView(this);
        // 首帧位图还没到时也要按内核的真实画幅摆框：3DS 上 5:3 / 下 4:3，DS 双屏 4:3
        boolean is3ds = core instanceof Emulator3DS;
        topView.setDefaultAspect(is3ds ? 400f / 240f : 256f / 192f);
        bottomView.setDefaultAspect(is3ds ? 320f / 240f : 256f / 192f);
        screenLayer.addView(topView, new FrameLayout.LayoutParams(0, 0));
        screenLayer.addView(bottomView, new FrameLayout.LayoutParams(0, 0));
        attachTouch(topView, AdjustBus.TOP);
        attachTouch(bottomView, AdjustBus.BOTTOM);

        // 0.1.113：实时帧率角标（游戏内 ⚙ → 显示 → 帧率角标 可开可关）。
        // 【0.1.258】曾默认隐藏；【0.1.262】按用户要求恢复默认显示——1.0 前的兼容性/
        // 掉帧排查阶段，手里得随时有 fps、内核耗时、回拷耗时这三个数。
        // pref 换新键 fpsOverlay3（默认 true），老键 fpsOverlay2 作废，升级后直接可见。
        // 角标位置见 positionFpsOverlay：所有可见屏并集矩形的右上角内侧。
        fpsOverlayOn = getSharedPreferences("dp_pref", MODE_PRIVATE)
                .getBoolean("fpsOverlay3", true);
        fpsOverlay = new TextView(this);
        fpsOverlay.setTextSize(10f);
        fpsOverlay.setTextColor(0xFFCFE8D8);
        fpsOverlay.setPadding(dp(6), dp(2), dp(6), dp(2));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setCornerRadius(dp(6));
        badgeBg.setColor(0x99000000);
        fpsOverlay.setBackground(badgeBg);
        fpsOverlay.setVisibility(View.GONE);
        screenLayer.addView(fpsOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        // 0.1.72：一套按键层 + 横屏槽位表，不再有两套 layer / -90° 整簇旋转。
        keyLayer = buildLandscapeKeys();
        root.addView(keyLayer, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 尺寸一变就重排（横竖切换、系统栏收起都走这里）
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> layoutScreens());

        // 【0.1.191】冷编译说明条。3DS 首次启动要同步编上百个 GL 程序，屏幕会全黑十几秒、
        // 一点提示都没有 —— 用户会当成故障直接关掉。判据不是「黑」，而是内核侧
        // 「此刻确实卡在 Create()/Link()」（g_compile_active）；马里奥那种 guest 死锁
        // 也是全黑，但那时一个程序都不编，走的是另一句话。
        compileNotice = new TextView(this);
        compileNotice.setTextSize(13f);
        compileNotice.setTextColor(0xFFEFF6F0);
        compileNotice.setGravity(Gravity.CENTER);
        compileNotice.setBackgroundColor(0xCC20262B);
        compileNotice.setPadding(dp(14), dp(10), dp(14), dp(10));
        compileNotice.setVisibility(View.GONE);
        FrameLayout.LayoutParams cnLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        cnLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        cnLp.topMargin = dp(72);
        root.addView(compileNotice, cnLp);
        lastFrameAdvanceMs = SystemClock.uptimeMillis();

        // 0.1.62：方向标记层（只在按键编辑时出现，给十字/摇杆标 上/下/左/右）
        dirLabels = new DirLabels(this);
        root.addView(dirLabels, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        dirLabels.setVisibility(View.GONE);
        buildDirLabels();
        applyKeyOverrides();

        // 0.1.62：调整面板（三级），默认隐藏
        adjustPanel = buildAdjustPanel();
        root.addView(adjustPanel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        adjustPanel.setVisibility(View.GONE);

        // 缩放方式：铺满（双线性）/ 像素精确（最近邻铺满）/ 整数倍（最近邻 + 等像素）
        SharedPreferences pref = getSharedPreferences("dp_pref", MODE_PRIVATE);
        // 【0.1.232】单屏复古（FC/GBA/SFC）单独一套画质键：默认「整数倍 + 等像素」，
        // 不改 NDS/3DS 的既有偏好（那两块屏放大倍数不是整数，整数倍反而缩幅）。
        boolean retro = "retro".equals(lookTag());
        if (retro) {
            pixelPerfect = pref.getBoolean("pixelPerfect_retro", true);
            integerScale = pref.getBoolean("integerScale_retro", true);
        } else {
            pixelPerfect = pref.getBoolean("pixelPerfect", true);
            integerScale = pref.getBoolean("integerScale", false);
        }
        topView.setPixelPerfect(pixelPerfect);
        bottomView.setPixelPerfect(pixelPerfect);
        topView.setIntegerScale(integerScale);
        bottomView.setIntegerScale(integerScale);

        // 0.1.90：前端滤镜。NDS 默认「保边」（256×192 放大 3.9 倍，纯双线性整片糊、
        // 纯最近邻像素宽窄不匀）；3DS 默认「锐利」（Catmull-Rom，800→1080 收边）。
        //
        // 0.1.131 曾把 NDS 默认改成「关」，理由是「保边」混合区间太宽（0.10~0.38），
        // 低对比度区域全走双线性、整片发虚 —— 但那一版之后 shader 阈值已收到
        // smoothstep(0.04, 0.15)（见 AGSL_EDGE），"区间太宽"的前提不成立了；
        // 默认留在「关」的结果是 3.9 倍纯双线性，用户观感就是"画质比之前差"。
        // 0.1.142：默认回到「保边」，并把 0.1.131 那次强制清成 OFF 的老 prefs 一次性拉回来。
        // 0.1.250：NDS 默认从「保边」改成「像素画」。
        // 实测（BKIJ 片头，同为 2400×1080 合成）：
        //   「保边」内核 p50 25.1ms / 17.6fps，DPPERF 还会飙到 68~120ms；
        //   「像素画」内核 p50 15.5ms、p95 23.7ms、fps 58.8。
        // 原因是「保边」每帧在全显示分辨率上跑 8 次邻域采样（AGSL RuntimeShader），
        // 和 melonDS GL 抢同一块 GPU，形成互相等待；「像素画」是 Scale2x 单 pass，采样少一半以上。
        // 只在没手动改过滤镜的 ROM 上生效：显式点过「滤镜」的 ROM 存的还是自己的档。
        // 【0.1.300】锐利强度：老用户没有这个键，默认 100 = 纯 Catmull-Rom（与升级前一致）
        sharpStrength = Math.max(0, Math.min(100, pref.getInt("sharpStrength", 100)));
        currentFilter = pref.getInt("filter" + lookTag(),
                is3ds ? ScreenView.FILTER_FSR1 : ScreenView.FILTER_PIXEL);
        // 【0.1.301】3DS 默认滤镜从「锐利」升到「锐利+」。凭据：关掉 MSAA 后马力欧 1-1
        //   锐利(0% 强度) 内核 10.0~11.8ms / 锐利+ 13.0~14.5ms，两者都是 fps=60.0；
        //   动森标题 锐利+ 也是 60.0~60.1fps、内核 9.0~10.8ms。也就是这 3ms 在预算内，
        //   换来的是 400×240 放大 5.7 倍后的边缘重建，属白送的清晰度。
        // 迁移只做一次，且只动「还是旧默认值（锐利）」的人：手动选过「关」的不碰。
        if (is3ds && "".equals(lookTag()) && !pref.getBoolean("filter3dsV301", false)) {
            android.content.SharedPreferences.Editor ed = pref.edit();
            if (pref.getInt("filter3ds", ScreenView.FILTER_SHARP) == ScreenView.FILTER_SHARP) {
                ed.putInt("filter3ds", ScreenView.FILTER_FSR1);
                currentFilter = ScreenView.FILTER_FSR1;
            }
            ed.putBoolean("filter3dsV301", true);
            ed.apply();
        }
        if (!is3ds && !retro) {
            android.content.SharedPreferences.Editor ed = pref.edit();
            boolean dirty = false;
            if (!pref.getBoolean("filterV131", false)) {
                // 从没跑过 0.1.131 的迁移（老版本升上来的）：键补上即可，值走上面的新默认
                ed.putBoolean("filterV131", true);
                dirty = true;
            }
            if (!pref.getBoolean("filterV142", false)) {
                // 跑过 0.1.131 的用户，值多半被强制写成了 OFF：拉回「保边」一次。
                // 之后用户自己再切「关」就不会被动第二次（键已置位）。
                if (pref.getInt("filternds", ScreenView.FILTER_OFF) == ScreenView.FILTER_OFF) {
                    ed.putInt("filternds", ScreenView.FILTER_EDGE);
                    currentFilter = ScreenView.FILTER_EDGE;
                }
                ed.putBoolean("filterV142", true);
                dirty = true;
            }
            if (dirty) ed.apply();
        }
        currentFilter = normalize(currentFilter, filterCycle(is3ds, expGsr()));
        topView.setFilterMode(currentFilter);
        bottomView.setFilterMode(currentFilter);

        // 0.1.93：色彩档按内核各记一份；【0.1.232】单屏复古默认「NDS LCD 淡色」（原机屏偏淡，最像掌机）
        currentTint = normalize(pref.getInt("tint" + lookTag(), retro ? ScreenView.TINT_LCD : 0),
                tintCycle(is3ds));
        topView.setTintMode(currentTint);
        bottomView.setTintMode(currentTint);

        modeBtn = new TextView(this);
        modeBtn.setTextColor(Color.parseColor("#CCFFFFFF"));
        modeBtn.setTextSize(11f);
        modeBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
        GradientDrawable modeBg = new GradientDrawable();
        modeBg.setCornerRadius(dp(10));
        modeBg.setColor(Color.parseColor("#FF171C22"));
        modeBg.setStroke(dp(1), Color.parseColor("#FF3A4A56"));
        modeBtn.setBackground(modeBg);
        setQuickText(modeBtn, "◫", "缩放", scaleLabel());
        modeBtn.setOnClickListener(v -> {
            // 三档循环：铺满（双线性）→ 像素精确（最近邻）→ 整数倍（最近邻 + 等像素）
            if (!pixelPerfect) {
                pixelPerfect = true;
                integerScale = false;
            } else if (!integerScale) {
                integerScale = true;
            } else {
                pixelPerfect = false;
                integerScale = false;
            }
            applyScaleMode();
            pref.edit().putBoolean("pixelPerfect" + scaleSuffix(), pixelPerfect)
                    .putBoolean("integerScale" + scaleSuffix(), integerScale).apply();
        });
        FrameLayout.LayoutParams modeLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        modeLp.gravity = Gravity.START | Gravity.TOP;
        modeLp.setMargins(dp(48), dp(8), 0, 0);
        // 0.1.84：三颗常驻按钮收进「⚙」面板，不再直接压在画面上

        // 布局调整（0.1.62）：点开三级面板 —— 布局 → 选屏 → 长宽/方向/镜像 + 拖动摆放
        layoutBtn = new TextView(this);
        layoutBtn.setTextColor(Color.parseColor("#CCFFFFFF"));
        layoutBtn.setTextSize(11f);
        layoutBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
        GradientDrawable layoutBg = new GradientDrawable();
        layoutBg.setCornerRadius(dp(10));
        layoutBg.setColor(Color.parseColor("#FF171C22"));
        layoutBg.setStroke(dp(1), Color.parseColor("#FF3A4A56"));
        layoutBtn.setBackground(layoutBg);
        layoutBtn.setText("布局调整");
        layoutBtn.setOnClickListener(v -> showPanel(1));

        // 布局模式（0.1.62）：专门摆位置的开关。开着时长按屏幕/按键即可拖动。
        layoutModeBtn = new TextView(this);
        layoutModeBtn.setTextColor(Color.parseColor("#CCFFFFFF"));
        layoutModeBtn.setTextSize(11f);
        layoutModeBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
        GradientDrawable lmBg = new GradientDrawable();
        lmBg.setCornerRadius(dp(10));
        lmBg.setColor(Color.parseColor("#FF171C22"));
        lmBg.setStroke(dp(1), Color.parseColor("#FF3A4A56"));
        layoutModeBtn.setBackground(lmBg);
        layoutModeBtn.setText("布局模式");
        layoutModeBtn.setOnClickListener(v -> toggleLayoutMode());
        FrameLayout.LayoutParams lmLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lmLp.gravity = Gravity.START | Gravity.TOP;
        lmLp.setMargins(dp(48), dp(64), 0, 0);
        FrameLayout.LayoutParams layoutLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        layoutLp.gravity = Gravity.START | Gravity.TOP;
        layoutLp.setMargins(dp(48), dp(36), 0, 0);

        // 0.1.84：一颗半透明的「⚙」按钮放在画面中间上部，点开才是那三颗 + 布局/画幅开关。
        // 收起态刻意压到 alpha 0.35：看得见、但不挡画面，也不跟摇杆/十字抢位置。
        buildQuickMenu();

        // 关闭按钮
        TextView close = new TextView(this);
        close.setText(" ✕ ");
        close.setTextColor(Color.parseColor("#CCFFFFFF"));
        close.setTextSize(18f);
        // 【0.1.153】✕ = 关闭游戏本体，不再只是「收起画面」：
        // 交给 MainActivity 走「自动存档 → 彻底中断内核 → 回主页」，
        // 存不上会在那边弹确认框（确定放弃 / 取消回到游戏）。
        close.setOnClickListener(v -> requestCloseGame());
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        closeLp.gravity = Gravity.END | Gravity.TOP;
        closeLp.setMargins(0, dp(4), dp(4), 0);
        root.addView(close, closeLp);

        hint = new TextView(this);
        hint.setTextColor(Color.parseColor("#99FFFFFF"));
        hint.setTextSize(10f);
        hint.setShadowLayer(3f, 0, 2, Color.BLACK);
        hint.setVisibility(View.GONE);   // 【0.1.257】默认不出，只在临时提示时露一下
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        hintLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        hintLp.setMargins(0, 0, 0, dp(4));
        root.addView(hint, hintLp);

        setContentView(root);
        // 0.1.63：整棵视图树不裁剪（按键能被拖到任何位置而不消失），
        // 并把按键层浮到最顶层；方向标记、调整面板、自检行依次再压上去。
        noClip(root);
        keyLayer.bringToFront();
        dirLabels.bringToFront();
        // 0.1.84：设置清单 → ⚙ → 三级面板 → 提示行，层级从上到下就是你看到的顺序
        if (quickPanel != null) quickPanel.bringToFront();
        if (quickBtn != null) quickBtn.bringToFront();
        adjustPanel.bringToFront();
        hint.bringToFront();
        layoutSpec = LayoutSpec.load(this);
        applyLayout(true);

        CoreSource c = core;
        if (c != null && c.isReady()) {
            topSid = c.sids()[0];
            bottomSid = c.touchSid();
            // 0.1.138：NES 这类单屏内核只占一块屏，下屏直接收起，别留一块黑
            // 0.1.230：GBA / GB / GBC / SFC 同样走 libretro 单屏
            singleScreen = c instanceof NesCore || c instanceof GbaCore || c instanceof SnesCore;
            if (singleScreen) {
                topView.setDefaultAspect(c instanceof GbaCore ? 240f / 160f
                        : (c instanceof SnesCore ? 256f / 224f : 256f / 240f));
            }
            Bitmap t = c.snapshotLive(topSid);
            Bitmap b = c.snapshotLive(bottomSid);
            if (t != null) topView.setBitmap(t);
            if (b != null) bottomView.setBitmap(b);
            hintBase = c instanceof Emulator3DS
                    ? "Azhar · 下屏可触摸"
                    : (singleScreen ? "FCEUmm · 单屏 · 双打支持 P1/P2"
                    : "melonDS · 下屏可触摸 · 存档自动回写");
        } else {
            hintBase = "没有运行中的内核，回上一页载入 ROM";
        }
        baseHint = hintBase;
        if (appliedLayoutMode >= 0) {
            hintBase = baseHint + " · 布局:" + LayoutSpec.modeName(appliedLayoutMode);
        }
        hint.setText(hintBase);
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    // ---- 按键层：0.1.72 起只有一套横屏槽位表 ----

    /**
     * 横屏握持按键槽位（画面优先，按键半透明压在画面边缘）：
     * 左拇指区 = 十字键 + CirclePad，右拇指区 = ABXY 菱形（A 在右），
     * L/R 在左上/右上，Start/Select 在下方居中。全部正立，baseRot=0。
     */
    /**
     * 0.1.84：按键改成「左右两列竖排」，不再各自钉在四角。
     *
     * 之前摇杆 topMargin=-84dp 直接顶到左上角、正好压住三颗布局按钮，切屏键躺在十字键上，
     * Select/Start 又跟画面底边和自检行叠在一起（截图里全是被挡住的）。
     * 现在一列只管一侧，列内自上而下排，彼此不可能重叠：
     *   左列：[L 切屏] → 摇杆 → 十字；
     *   右列：R → Select/Start → ABXY。
     * 两列都贴边，中间整块留给画面。
     */
    private FrameLayout buildLandscapeKeys() {
        FrameLayout layer = new FrameLayout(this);
        boolean simple = padSimple;
        // 【0.1.307】PS1：多一层肩键 + 左摇杆（DualShock）。单屏机种，纵向上有富余
        boolean isPs1 = core instanceof Ps1Core;

        LinearLayout leftCol = new LinearLayout(this);
        leftCol.setOrientation(LinearLayout.VERTICAL);
        leftCol.setGravity(Gravity.CENTER_HORIZONTAL);
        // 0.1.85：L 与「切屏」并排放在最上面一行，切屏在 L 右边。
        // 原来切屏竖排在列里，夹在摇杆和十字中间、正好压在十字/摇杆边缘上。
        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        // 【0.1.205】简易档不放 L：FC 没有这颗键，留着只占地方
        if (!simple) {
            headRow.addView(reg("LP", makeKey("L", L, 40, 38, true), 0f),
                    colLp(dp(40), dp(38)));
            if (isPs1) {
                // PS1 的 L2：赛车刹车、格斗重拳都靠它，缺了等于少半个手柄
                LinearLayout.LayoutParams l2Lp = new LinearLayout.LayoutParams(dp(40), dp(38));
                l2Lp.leftMargin = dp(6);
                headRow.addView(reg("L2P", makeKey("L2", L2, 40, 38, true), 0f), l2Lp);
            }
        }
        // 掌机模式：切换上/下屏（两档都留，这是主机侧唯一的切屏入口）
        // 【1.0.1 复核】这里原来是裸 android.widget.Button：白灰底、系统默认圆角、10sp，
        // 整列按键里只有它是浅色的方块，像贴上去的一块异物，和深蓝灰胶囊的其余键完全两套。
        // 改用 KeyPadSkin 同一份皮肤（圆角 24dp 在 54×38 上就是胶囊），并补上按下变色的反馈。
        TextView swap = KeyPadSkin.make(this, "切屏", 54, 38, true);
        swap.setOnTouchListener((v, ev) -> {
            if (layoutMode) {
                Object tag0 = v.getTag();
                if (tag0 instanceof String) return touchKeyInLayoutMode(v, (String) tag0, ev);
                return true;
            }
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    KeyPadSkin.press((TextView) v, true);
                    break;
                case MotionEvent.ACTION_CANCEL:
                    KeyPadSkin.press((TextView) v, false);
                    break;
                case MotionEvent.ACTION_UP:
                    KeyPadSkin.press((TextView) v, false);
                    togglePocketScreen();
                    break;
            }
            return true;
        });
        LinearLayout.LayoutParams swapLp = new LinearLayout.LayoutParams(dp(54), dp(38));
        swapLp.leftMargin = dp(simple ? 0 : 8);
        headRow.addView(reg("swapP", swap, 0f), swapLp);
        leftCol.addView(headRow, colLp(0, dp(38)));
        // 【0.1.307】PS1 也有左摇杆：Ape Escape 这类只认 DualShock 的游戏，没有杆根本走不动
        if ((core instanceof Emulator3DS || isPs1) && !simple) {
            StickView s = new StickView(this);
            sticks.add(s);
            reg("stickP", s, 0f);
            leftCol.addView(s, colLp(dp(92), dp(92)));
        }
        int cell = simple ? 44 : 42;
        String dpre = simple ? "mp" : "dpadP";
        leftCol.addView(reg(dpre, dpad(cell, dpre), 0f), colLp(0, dp(KeyPadSkin.gridDp(cell))));
        FrameLayout.LayoutParams leftLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        leftLp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        leftLp.setMargins(dp(8), 0, 0, 0);
        layer.addView(leftCol, leftLp);

        LinearLayout rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);
        rightCol.setGravity(Gravity.CENTER_HORIZONTAL);
        if (simple) {
            // 【0.1.205】简易档右列：B 左 / A 右（FC 习惯），68dp 方键；下面 Select | Start
            LinearLayout ab = row();
            ab.setGravity(Gravity.CENTER);
            ab.addView(reg("mp.b", makeKey("B", B, 62, 62, true), 0f), pairLp(62, 62));
            LinearLayout.LayoutParams aLp = pairLp(62, 62);
            aLp.leftMargin = dp(14);
            ab.addView(reg("mp.a", makeKey("A", A, 62, 62, true), 0f), aLp);
            rightCol.addView(ab, colLp(0, dp(62)));

            LinearLayout sysS = row();
            sysS.setGravity(Gravity.CENTER);
            sysS.addView(reg("mp.select", makeKey("Select", SELECT, 56, 46, true), 0f),
                    pairLp(56, 46));
            LinearLayout.LayoutParams stLp = pairLp(56, 46);
            stLp.leftMargin = dp(KeyPadSkin.PAIR_GAP_DP);
            sysS.addView(reg("mp.start", makeKey("Start", START, 56, 46, true), 0f), stLp);
            rightCol.addView(sysS, colLp(0, dp(46)));
        } else {
            if (isPs1) {
                // R2 单独一行压在 R 上面：右列已有 R / Select+Start / ABXY，横着塞会挤掉 ABXY
                rightCol.addView(reg("R2P", makeKey("R2", R2, 40, 38, true), 0f),
                        colLp(dp(40), dp(38)));
            }
            rightCol.addView(reg("RP", makeKey("R", R, 40, 38, true), 0f), colLp(dp(40), dp(38)));
            LinearLayout sys = new LinearLayout(this);
            sys.setOrientation(LinearLayout.HORIZONTAL);
            sys.setGravity(Gravity.CENTER);
            sys.addView(reg("selectP", makeKey("Select", SELECT, 46, 40, true), 0f), pairLp(46, 40));
            LinearLayout.LayoutParams startLp = pairLp(46, 40);
            startLp.leftMargin = dp(KeyPadSkin.PAIR_GAP_DP);
            sys.addView(reg("startP", makeKey("Start", START, 46, 40, true), 0f), startLp);
            // 行高写死：WRAP_CONTENT 会被算成一行文字高，下面的 ABXY 整体上浮压住它
            rightCol.addView(sys, colLp(0, dp(40)));
            rightCol.addView(reg("abxyP", abxy(42, "abxyP"), 0f),
                    colLp(0, dp(KeyPadSkin.gridDp(42))));
        }
        FrameLayout.LayoutParams rightLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rightLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        rightLp.setMargins(0, 0, dp(8), 0);
        layer.addView(rightCol, rightLp);

        noClip(layer);
        return layer;
    }

    /** 列内一行：宽高给 0 表示「按内容」，否则固定尺寸，行间留 ROW_GAP_DP */
    private LinearLayout.LayoutParams colLp(int w, int h) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                w <= 0 ? ViewGroup.LayoutParams.WRAP_CONTENT : w,
                h <= 0 ? ViewGroup.LayoutParams.WRAP_CONTENT : h);
        lp.topMargin = dp(KeyPadSkin.ROW_GAP_DP);
        return lp;
    }

    /** 并排的一对键（Select | Start）：尺寸必须固定，间距由调用方加在第二个键上 */
    private LinearLayout.LayoutParams pairLp() {
        return pairLp(34, 30);
    }

    /** 【0.1.205】两档按钮尺寸不同，不能再写死 34×30 */
    private LinearLayout.LayoutParams pairLp(int w, int h) {
        return new LinearLayout.LayoutParams(dp(w), dp(h));
    }


    /** 掌机模式：切换显示上屏 / 下屏，并持久化（载入后继承） */
    private void togglePocketScreen() {
        if (layoutSpec == null) return;
        DisplayProfile p = layoutSpec.profile();
        int mode = appliedLayoutMode < 0 ? DisplayProfile.MODE_A : appliedLayoutMode;
        String what;
        // 【0.1.134+lib6】「切屏」原来只改 pocketTop，而 layoutScreens 只在掌机模式读它 ——
        // 双屏/单屏布局下点了等于没点（用户反馈「按钮无反应」）。现在按当前布局给一个
        // 一定看得见的效果，并 toast 说明切到了哪。
        if (mode == DisplayProfile.MODE_POCKET) {
            p.pocketTop = !p.pocketTop;
            what = p.pocketTop ? "掌机：看上屏" : "掌机：看下屏";
        } else if (mode == LayoutSpec.MODE_C_TOP) {
            layoutSpec.mode = LayoutSpec.MODE_C_BOTTOM;
            what = "单屏：切到看下屏";
        } else if (mode == LayoutSpec.MODE_C_BOTTOM) {
            layoutSpec.mode = LayoutSpec.MODE_C_TOP;
            what = "单屏：切到看上屏";
        } else if (mode == DisplayProfile.MODE_B) {
            p.mainBottom = !p.mainBottom;
            layoutSpec.mainBottom = p.mainBottom;
            what = p.mainBottom ? "一大一小：主画面切到下屏" : "一大一小：主画面切到上屏";
        } else {
            // 并排双屏：两块都看得见，切屏没意义 —— 落到「只看上屏」，再点一下就是看下屏
            layoutSpec.mode = LayoutSpec.MODE_C_TOP;
            what = "双屏：切到只看上屏";
        }
        layoutSpec.save(this);
        applyLayout(true);
        toast(what);
    }

    /** 登记一个可编辑的按键单元：名字、视图、基础旋转（0.1.72 起全部正立，baseRot=0） */
    private View reg(String name, View v, float baseRot) {
        return keyPad.reg(name, v, baseRot);
    }

    /** 按键左转 90°：Android 的 rotation 正数是顺时针，所以 -90 才是左转（逆时针） */
    private View left(View v) {
        v.setRotation(-90f);
        return v;
    }

    /**
     * 关掉整棵子树的裁剪（0.1.63 修的 bug）。
     * 原来按键被 setTranslationX/Y 挪出所在 LinearLayout/GridLayout 的边界后，
     * 会被父容器 clipChildren 裁掉 —— 表现就是「拖到某个位置按钮不见了」。
     */
    private void noClip(View v) {
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            g.setClipChildren(false);
            g.setClipToPadding(false);
            for (int i = 0; i < g.getChildCount(); i++) noClip(g.getChildAt(i));
        }
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    // ---- 屏幕摆放（0.1.63：上游 CustomLayout 模型） ----

    /** 逻辑画布 → 视口的换算（拖动屏幕时要把像素位移折回逻辑像素） */
    private float logicSx = 1f, logicSy = 1f, logicOx = 0f, logicOy = 0f;

    /** 上次 seedLayout 用的画幅与结果矩形，用于判断画幅变化与是否被手动改过 */
    private float seededArT = -1f, seededArB = -1f;
    private final int[][] seedRect = new int[2][4];

    /**
     * 摆放只做三件事：
     *  1) 取逻辑画布（upright 时宽高互换）；
     *  2) 把画布按 aspect_ratio 换算到视口（Default 等比吃满 / Stretch 双轴吃满 / 其余按指定画幅）；
     *  3) 每屏的 x/y/w/h 直接乘换算系数落成像素矩形。
     *
     * 宽高比问题在这里被彻底消掉：矩形宽高比就是屏上看到的宽高比，不再由「谁铺满谁」决定。
     */
    private void layoutScreens() {
        if (root == null || topView == null || bottomView == null) return;
        int W = root.getWidth();
        int H = root.getHeight();
        if (W <= 0 || H <= 0) return;
        int mode = appliedLayoutMode < 0 ? DisplayProfile.MODE_A : appliedLayoutMode;

        boolean pocket = mode == DisplayProfile.MODE_POCKET;
        boolean pocketTop = layoutSpec != null && layoutSpec.profile().pocketTop;
        boolean showTop = pocket ? pocketTop : (mode != LayoutSpec.MODE_BOTTOM_ONLY);
        boolean showBottom = pocket ? !pocketTop : (mode != LayoutSpec.MODE_TOP_ONLY);
        if (singleScreen) { showTop = true; showBottom = false; }
        if (padOnly) { showTop = false; showBottom = false; }
        topView.setVisibility(showTop ? View.VISIBLE : View.INVISIBLE);
        bottomView.setVisibility(showBottom ? View.VISIBLE : View.INVISIBLE);

        topView.setManual(AdjustBus.rot[AdjustBus.TOP], AdjustBus.flip[AdjustBus.TOP],
                AdjustBus.flipV[AdjustBus.TOP]);
        bottomView.setManual(AdjustBus.rot[AdjustBus.BOTTOM], AdjustBus.flip[AdjustBus.BOTTOM],
                AdjustBus.flipV[AdjustBus.BOTTOM]);

        float cw = AdjustBus.upright ? AdjustBus.LOGIC_H : AdjustBus.LOGIC_W;
        float ch = AdjustBus.upright ? AdjustBus.LOGIC_W : AdjustBus.LOGIC_H;

        float sx, sy;
        int as = AdjustBus.aspect;
        if (as == 5) {
            // Stretch：宽高各自吃满（想强行填满就用它，画面会拉伸，用户自己决定）
            sx = W / cw;
            sy = H / ch;
        } else {
            float tw = W, th = H;
            if (as > 0) {
                float ar = aspectValue(as);
                if (W / (float) H > ar) {
                    th = H;
                    tw = H * ar;
                } else {
                    tw = W;
                    th = W / ar;
                }
            }
            float s = Math.min(tw / cw, th / ch);
            sx = s;
            sy = s;
        }
        logicSx = sx;
        logicSy = sy;
        logicOx = (W - cw * sx) / 2f;
        // 0.1.71：横屏原生参考系，所有模式画布居中；不再有「竖屏贴顶」这条遗留规则。
        logicOy = (H - ch * sy) / 2f;

        for (int sid = 0; sid < 2; sid++) {
            if (sid == AdjustBus.TOP && !showTop) continue;
            if (sid == AdjustBus.BOTTOM && !showBottom) continue;
            float lx = AdjustBus.rx[sid], ly = AdjustBus.ry[sid];
            float lw = AdjustBus.rw[sid], lh = AdjustBus.rh[sid];
            if (AdjustBus.upright) {
                float nx = AdjustBus.LOGIC_H - (ly + lh);
                float ny = lx;
                float nw = lh, nh = lw;
                lx = nx;
                ly = ny;
                lw = nw;
                lh = nh;
            }
            ScreenView v = sid == AdjustBus.TOP ? topView : bottomView;
            setRect(v, Math.round(logicOx + lx * sx), Math.round(logicOy + ly * sy),
                    Math.max(1, Math.round(lw * sx)), Math.max(1, Math.round(lh * sy)));
        }
        if (singleScreen) {
            // 单屏内核（NES）：整块画布都给上屏，ScreenView 内部按 256:240 等比居中
            setRect(topView, Math.round(logicOx), Math.round(logicOy),
                    Math.max(1, Math.round(cw * sx)), Math.max(1, Math.round(ch * sy)));
        }
        lastGeomSig = geomSignature();
        positionQuickMenu();
        positionFpsOverlay();

        // 【0.1.187 诊断】每次重排落一行「框 + 位图」的自检：
        // 框(高)两屏差>2px ⇒ 矩形被单独改过（拖过 / 副屏网页调过）；
        // 框相等、但画面一上一下 ⇒ 黑边焊在帧里，跟布局无关（查渲染那条线）。
        try {
            Bitmap bt = topView.bitmap();
            Bitmap bb = bottomView.bitmap();
            int[] px0 = new int[]{Math.round(logicOx + AdjustBus.rx[0] * sx),
                    Math.round(logicOy + AdjustBus.ry[0] * sy),
                    Math.round(AdjustBus.rw[0] * sx), Math.round(AdjustBus.rh[0] * sy)};
            int[] px1 = new int[]{Math.round(logicOx + AdjustBus.rx[1] * sx),
                    Math.round(logicOy + AdjustBus.ry[1] * sy),
                    Math.round(AdjustBus.rw[1] * sx), Math.round(AdjustBus.rh[1] * sy)};
            String note = "布局: 模式=" + DisplayProfile.name(mode)
                    + " 视口=" + W + "x" + H
                    + " 缩放‰=" + (int) (sx * 1000f)
                    + " 上逻辑=" + AdjustBus.rx[0] + "," + AdjustBus.ry[0] + ","
                    + AdjustBus.rw[0] + "," + AdjustBus.rh[0]
                    + " 上像素=" + px0[0] + "," + px0[1] + "," + px0[2] + "," + px0[3]
                    + " 上位图=" + (bt == null ? "-" : bt.getWidth() + "x" + bt.getHeight())
                    + " | 下逻辑=" + AdjustBus.rx[1] + "," + AdjustBus.ry[1] + ","
                    + AdjustBus.rw[1] + "," + AdjustBus.rh[1]
                    + " 下像素=" + px1[0] + "," + px1[1] + "," + px1[2] + "," + px1[3]
                    + " 下位图=" + (bb == null ? "-" : bb.getWidth() + "x" + bb.getHeight());
            // 【0.1.190】节流：几何没变就不逐次写（原来一次重排一行，5 分钟就能把尾部窗口占满）
            // 【0.1.275】几何没变就完全不写：0.1.190 的「每 5 秒补一条 同上 ×N」已撤。
            // 那条心跳只为确认「还在重排」，但一局下来能把尾部窗口刷成几十条同样的行，
            // 真正要看的发布现场（GL 就绪 / 冻结 / 掉帧）反而被挤掉。
            if (!note.equals(lastLayoutNote)) {
                lastLayoutNote = note;
                layoutNoteDup = 0;
                EmulatorCore.stageNote(note);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 帧率角标位置。【0.1.258】固定成「画面区域右上角内侧」，不再按布局挑黑边/挑右下角。
     *
     * 之前 A 双屏并排（上屏左、下屏右）时，角标按上屏那一列居中，看着在左半边；切到
     * C 单下屏又跑到右边，同一块屏上来回换位。现在统一取所有可见屏的并集矩形，
     * 贴它的右上角 6dp 内缩 —— 无论上屏、下屏、并排还是掌机，相对位置都一样。
     */
    private void positionFpsOverlay() {
        if (fpsOverlay == null || topView == null || screenLayer == null) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) fpsOverlay.getLayoutParams();
        fpsOverlay.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        int bw = Math.max(fpsOverlay.getMeasuredWidth(), dp(60));
        int bh = Math.max(fpsOverlay.getMeasuredHeight(), dp(16));
        int left;
        int top;
        int x1 = Integer.MAX_VALUE, y1 = Integer.MAX_VALUE, x2 = -1, y2 = -1;
        for (View v : new View[]{topView, bottomView}) {
            if (v == null || v.getVisibility() != View.VISIBLE || v.getWidth() <= 0) continue;
            x1 = Math.min(x1, v.getLeft());
            y1 = Math.min(y1, v.getTop());
            x2 = Math.max(x2, v.getLeft() + v.getWidth());
            y2 = Math.max(y2, v.getTop() + v.getHeight());
        }
        if (x2 > x1 && y2 > y1) {
            left = Math.max(0, x2 - bw - dp(6));
            top = Math.max(0, y1 + dp(6));
        } else {
            left = dp(8);
            top = dp(8);
        }
        if (lp.leftMargin == left && lp.topMargin == top) return;
        lp.leftMargin = left;
        lp.topMargin = top;
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        fpsOverlay.setLayoutParams(lp);
    }

    /**
     * 0.1.114：把当前加速倍率下发给内核。
     * 内核不支持（老 so / 未来的 MiniGame）时 setSpeed 是空实现，不用特判。
     */
    private void applyTurbo() {
        if (core != null) {
            core.setSpeed(turboSpeed);
        }
        // 【0.1.215】开加速时记一个内存基线：3DS 加速会把帧缓冲/纹理堆上去，
        // 真机上 6 秒涨了 1.2GB（478→1684MB），随后就是越跑越卡。
        turboRssBase = turboSpeed > 1 ? rssMbNow() : -1;
        if (turboBtn != null) {
            setQuickText(turboBtn, "»", "加速", turboSpeed <= 1 ? "关" : turboSpeed + "x");
        }
    }

    /** 【0.1.215】进程常驻内存（MB）：读 /proc/self/statm 第 2 列（常驻页数）。读不到返回 -1 */
    private long rssMbNow() {
        try (java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.FileReader("/proc/self/statm"))) {
            String line = br.readLine();
            if (line == null) return -1;
            String[] f = line.trim().split("\\s+");
            if (f.length < 2) return -1;
            return Long.parseLong(f[1]) * 4096L / (1024L * 1024L);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 刷新角标文字与可见性（开关关掉、或还没采到样本时直接隐藏） */
    private void updateFpsOverlay() {
        if (fpsOverlay == null) return;
        if (!fpsOverlayOn) {
            if (fpsOverlay.getVisibility() != View.GONE) fpsOverlay.setVisibility(View.GONE);
            return;
        }
        PerfProbe.refreshSnapshot();
        String t = PerfProbe.overlayText();
        if (t.isEmpty()) return;
        if (!t.contentEquals(fpsTextLast)) {
            fpsTextLast = t;
            fpsOverlay.setText(t);
            // 文字变宽/变窄要重摆，否则贴着右下角会飘出去
            positionFpsOverlay();
        }
        if (fpsOverlay.getVisibility() != View.VISIBLE) fpsOverlay.setVisibility(View.VISIBLE);
    }

    /**
     * 0.1.144+lib26：掉帧自动降内部分辨率（只对 3DS 生效）。
     *
     * 起因是一份真机崩溃包：画面投到车机 + 后台连拍照片后，手机进热降频，
     * 内核单帧从 26ms 涨到 160ms，而内部分辨率还停在 x3，越卡越救不回来。
     *
     * 规则：连续 3 次采样（约 3 秒）都「内核 &gt; 32ms 且不到 45fps」就降一档，
     * 降完清空样本重新测；降到 1x 就收手，只提示一次「再慢就是降频，歇会儿」。
     * 用户自己点「画质」按钮会重置技术指标，不会跟手动选择打架。
     */
    private void autoQualityGuard() {
        if (!(core instanceof Emulator3DS)) return;
        long now = SystemClock.uptimeMillis();
        if (now - autoQCheckAt < 1000) return;
        autoQCheckAt = now;
        PerfProbe.refreshSnapshot();
        long coreUs = PerfProbe.coreP50Us();
        long fps10 = PerfProbe.fps10();
        if (coreUs <= 0 || fps10 <= 0) return;

        // 【0.1.147】音频拉伸滞回：<57.5fps 开，>59.3fps 关。
        // 降画质和防咔咔是两件事：画质已经 1x、内核也不再超时，但帧率仍差一两点时，
        // 3DS 的 DSP 每秒产出的样本就比实时少 —— 不拉伸就是持续「咔咔」。
        // 【0.1.224】人工档（/api/settings 的 as=）优先：自动滞回整段让路，
        // 连后面的自动降档也一起停——诊断期间不许它自己动画质，A/B 才干净。POST as=-1 恢复。
        if (Emulator3DS.stretchMode() >= 0) return;
        boolean wantStretch = fps10 < 575;
        if (Emulator3DS.audioStretch() != wantStretch) {
            if (wantStretch || fps10 > 593) {
                Emulator3DS.setAudioStretch(wantStretch);
                try {
                    CrashLog.note("audio-stretch", new RuntimeException(
                            "音频拉伸 → " + (wantStretch ? "开" : "关")
                                    + "（fps " + (fps10 / 10.0) + "）" + Thermo.summary()));
                } catch (Throwable ignored) {
                }
            }
        }
        // 【0.1.215】加速自检：3DS 的加速是「一次 tick 连推多帧、只回读最后一张」，
        // 每帧的 GPU 服务与纹理开销不会因为合并而消失。真机实测（0.1.213，本机-only、
        // 不连副屏）：开加速前 60 帧稳、RSS 478MB；开加速 6 秒后 RSS 涨到 1684MB、
        // 帧率塌到 37、倍速 0.31 —— 比原速还慢三倍，之后就是「越玩越卡」。
        // 所以这里兜一道：加速期间内存比开加速那一刻涨过 600MB，就自动退回原速。
        if (turboSpeed > 1) {
            long rss = rssMbNow();
            if (rss > 0 && turboRssBase > 0 && rss - turboRssBase > 600) {
                int prev = turboSpeed;
                turboSpeed = 1;
                getSharedPreferences("dp_pref", MODE_PRIVATE).edit().putInt("turbo3ds", 1).apply();
                applyTurbo();
                showNotice("加速已自动关闭：内存涨了 " + (rss - turboRssBase) + "MB（"
                        + turboRssBase + "→" + rss + "），这台机器上加速跑不动");
                try {
                    CrashLog.note("turbo-guard", new RuntimeException("加速自退 " + prev + "x → 1x  RSS "
                            + turboRssBase + "→" + rss + "MB " + Thermo.summary()));
                } catch (Throwable ignored) {
                }
            }
        }
        boolean slow = coreUs > 32_000L && fps10 < 450;
        if (!slow) {
            autoQHits = 0;
            return;
        }
        if (++autoQHits < 3) return;
        autoQHits = 0;
        int q = Emulator3DS.quality();
        if (q <= 1) {
            if (!autoQFloorNoted) {
                autoQFloorNoted = true;
                showNotice("已是最低画质 1x，仍然慢就是手机在降频（发热/省电），凉一会儿再玩");
            }
            return;
        }
        int nq = q - 1;
        Emulator3DS.setQuality(nq);   // 内部会立刻下发内核，纹理缓存自己重建
        getSharedPreferences("dp_pref", MODE_PRIVATE).edit().putInt("q3ds", nq).apply();
        PerfProbe.reset();
        if (qualityBtn != null) setQuickText(qualityBtn, "▣", "画质", nq + "x");
        showNotice("持续掉帧（内核 " + (coreUs / 1000) + "ms · " + (fps10 / 10.0)
                + "fps），内部分辨率已自动降到 " + nq + "x");
        try {
            CrashLog.note("auto-quality", new RuntimeException("画质 " + q + "x → " + nq
                    + "x（内核 " + (coreUs / 1000) + "ms, fps " + (fps10 / 10.0) + "）"
                    + Thermo.summary()));
        } catch (Throwable ignored) {
        }
    }

    /**
     * 【0.1.265】NDS 自动档探针：这台机器到底该用 GL 2x 还是软 1x。
     *
     * 依据（0.1.264 真机判别实验）：GL 1x 内核 12~13ms / 60fps / 回拷 0.2ms，和软渲染 1x 打平；
     * GL 2x 内核 22~29ms / 33~47fps —— 多出的 9~16ms 全在「4 倍像素的填充与合成」上，
     * 异步回拷最多省 1ms，救不回来。所以能不能 2x 只看这台机的 GPU 填充率。
     *
     * 做法：本机第一次跑 NDS 时用 GL 2x 起跑，跳过着色器编译（攒够 3.5 秒样本）后判两次：
     *   内核 p50 &gt; 14ms 或 fps &lt; 56  → 弹一次「NDS 渲染建议」让用户选（0.1.266 改）；
     *   5 秒时仍合格                    → 记「本机可 2x」，以后都直接 2x，不再测。
     * 渲染器在 loadRom 里建好就换不了，所以降级必须重载（走「重载 ROM」同一条链路）。
     *
     * 【0.1.266】为什么不再静默降级：判错一次就把这台设备永久记成「只能软 1x」，
     * 用户没有现场否决的机会，只能长按设置项清缓存自救。而探针只看首局头几秒，
     * 首局正逢 CG 解码/首次载图时本来就更慢，误判概率不为零；更常见的是「我就是
     * 想要 2x 的清晰度、接受 40fps」这种偏好，机器不该替人做。所以：判不合格 →
     * 报两个具体数字 → 用户点「切到 1x」（重载一次）或「保持 2x」（锁画质优先、不再问）。
     */
    private void ndsAutoProbe() {
        CoreSource c = core;
        if (c == null || !(c instanceof EmulatorCore) || c instanceof Emulator3DS) return;
        if (ndsProbeDone) return;
        if (!NdsAutoTier.armed(this)) return;
        // 【0.1.266】只有「自动档 + 真在跑 GL」时探测才有意义。少了这两条守卫，
        // 用户从中途切档再回来时残留的 armed 会让探针在软 1x 上测一次，
        // 而软 1x 永远 60fps → 把设备误记成「能 2x」，下次自动档又掉回 38fps。
        if (NdsAutoTier.mode(this) != NdsAutoTier.MODE_AUTO) return;
        if (EmulatorCore.isNdsSoft()) return;
        long now = SystemClock.uptimeMillis();
        if (ndsProbeStart == 0) {
            // 起点按「第一帧真的出来」算，别把内核初始化/着色器编译算进采样
            ndsProbeStart = now;
            ndsProbeSampleAt = now;
            PerfProbe.reset();
            return;
        }
        long el = now - ndsProbeStart;
        if (el < 3500) return;
        if (now - ndsProbeSampleAt < 1000) return;
        ndsProbeSampleAt = now;
        PerfProbe.refreshSnapshot();
        long coreUs = PerfProbe.coreP50Us();
        long fps10 = PerfProbe.fps10();
        if (coreUs <= 0 || fps10 <= 0) return;      // 还没攒够样本，下秒再看
        boolean tooSlow = coreUs > NdsAutoTier.PROBE_CORE_LIMIT_US
                || fps10 < NdsAutoTier.PROBE_FPS_LIMIT_10;
        if (tooSlow) {
            ndsProbeDone = true;
            NdsAutoTier.setArmed(this, false);
            String why = "内核 " + (coreUs / 1000) + "ms · " + (fps10 / 10.0) + "fps";
            try {
                CrashLog.note("nds-auto", new RuntimeException(
                        "本机 2x 撑不住（" + why + "），交给用户选" + Thermo.summary()));
            } catch (Throwable ignored) {
            }
            // 【0.1.266】这里必须回到 UI 线程再弹框：本方法由 tick 驱动
            final long fpsArg = fps10;
            final long coreArg = coreUs;
            ui.post(() -> showNdsTierAsk(fpsArg, coreArg));
            return;
        }
        if (el >= 5000) {
            ndsProbeDone = true;
            NdsAutoTier.setTier(this, NdsAutoTier.TIER_GL2X);
            NdsAutoTier.setArmed(this, false);
            showNotice("本机 NDS 2x 稳 " + (fps10 / 10.0) + "fps（内核 " + (coreUs / 1000)
                    + "ms），以后都用 2x");
        }
    }

    /**
     * 【0.1.266】探针判「这台机 2x 撑不住」后，把选择权交给用户。
     *
     * 为什么要问这一次：判错就把设备永久记成 1x，用户没有现场否决的机会，
     * 只能长按设置项清缓存自救；而首局正逢 CG 解码/首次载图时本来就慢，
     * 误判概率不为零。更常见的是「我就要 2x 的清晰度、接受 40fps」这种偏好，
     * 机器不该替人做——两个明确落点，一次点击的成本换一个不会记错的档位。
     *
     * 只在首局弹一次：
     *   切到 1x  → 写 tier=2（以后都软 1x）+ 静默重载一次生效；
     *   保持 2x  → 模式锁「画质优先」（= 不再探测、不再问），不重载、不掉帧。
     */
    private void showNdsTierAsk(long fps10, long coreUs) {
        if (isFinishing() || isDestroyed()) return;
        if (ndsTierDlg != null && ndsTierDlg.isShowing()) return;
        final String fps = String.format(java.util.Locale.US, "%.1f", fps10 / 10.0);
        final String coreMs = String.valueOf(coreUs / 1000);
        final String msg = "这台机跑 GL 2x 只有 " + fps + " fps（内核 " + coreMs
                + " ms），切成软渲染 1x 能回到 60 fps。\n\n"
                + "2D 文字和贴图不会更清楚也不会更糊（它们本来就按 1x 画），"
                + "只有 3D 的边缘会软一点。\n\n"
                + "随时可以在 设置 → 视频 →「NDS 渲染」改回来，长按那里可以重新测一遍。";
        ndsTierDlg = new android.app.AlertDialog.Builder(this)
                .setTitle("NDS 渲染建议")
                .setMessage(msg)
                .setCancelable(false)
                .setPositiveButton("切到 1x（推荐）", (d, w) -> {
                    NdsAutoTier.setTier(this, NdsAutoTier.TIER_SOFT1X);
                    try {
                        CrashLog.note("nds-auto", new RuntimeException(
                                "用户选择：切软 1x（2x 实测 " + fps + "fps / 内核 " + coreMs + "ms）"));
                    } catch (Throwable ignored) {
                    }
                    showNotice("已切软渲染 1x，马上自动重载（几秒黑屏，直接接上次进度）");
                    ui.postDelayed(this::reloadAfterAutoTier, 1500);
                })
                .setNegativeButton("保持 2x", (d, w) -> {
                    // 「我就要清晰」是明确偏好：模式锁到画质优先，等于记档不再探测
                    NdsAutoTier.setMode(this, NdsAutoTier.MODE_QUALITY);
                    // 画质优先按 dp_pref 里的倍率载入，这里按此刻实际生效的倍率写一遍，
                    // 免得下次载入从别的档位起（用户看到的和下次拿到的必须一致）
                    int q = EmulatorCore.quality();
                    getSharedPreferences("dp_pref", MODE_PRIVATE).edit().putInt("qnds", q).apply();
                    try {
                        CrashLog.note("nds-auto", new RuntimeException(
                                "用户选择：保持 GL " + q + "x（实测 " + fps + "fps / 内核 "
                                        + coreMs + "ms），模式→画质优先"));
                    } catch (Throwable ignored) {
                    }
                    showNotice("已保持 GL " + q + "x：模式锁「画质优先」，"
                            + "设置 → 视频 →「NDS 渲染」可改回自动");
                })
                .show();
    }

    /** 自动档判定「这台机吃不住 2x」后重载一次，让软渲染真正生效（同「重载 ROM」链路） */
    private void reloadAfterAutoTier() {
        if (isFinishing() || isDestroyed()) return;
        Intent i = new Intent(this, MainActivity.class);
        i.putExtra("dp_reload_rom", true);
        // 【0.1.265】自动重载不许再弹「继续游戏」：用户正在玩，替他把上次进度接上。
        // 这是个纯机器动作，让人再点一次按钮就是打扰（也容易误点「从新游戏开始」丢进度）。
        i.putExtra("dp_auto_continue", true);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
        finish();
    }

    /** 临时提示条：8 秒后自动收起（底部状态行平时不显示） */
    private void showNotice(String text) {
        notice = text;
        noticeUntil = SystemClock.uptimeMillis() + 8000;
        if (hint != null) {
            hint.setText(text);
            hint.setVisibility(View.VISIBLE);
        }
    }

    private static float aspectValue(int a) {
        switch (a) {
            case 1: return 16f / 9f;
            case 2: return 4f / 3f;
            case 3: return 21f / 9f;
            case 4: return 16f / 10f;
            default: return 0f;
        }
    }

    /**
     * 0.1.71：按 DisplayProfile 给初始矩形。几何只在这里算一次，调到 AdjustBus 里
     * 供手动微调；布局永远不写旋转，内容朝向只走 per-ROM 档。
     */
    private void seedLayout(int mode) {
        boolean is3ds = core instanceof Emulator3DS;
        // 位图未就绪时也按内核类型给正确画幅，避免上屏被按 4:3 摆框后拉变形
        float arT = is3ds ? 400f / 240f : 256f / 192f;
        float arB = is3ds ? 320f / 240f : 256f / 192f;
        if (topView != null && topView.bitmap() != null) arT = topView.displayAspect();
        if (bottomView != null && bottomView.bitmap() != null) arB = bottomView.displayAspect();
        if (arT <= 0.01f) arT = 400f / 240f;
        if (arB <= 0.01f) arB = 320f / 240f;
        seededArT = arT;
        seededArB = arB;
        int cw = AdjustBus.LOGIC_W;
        int ch = AdjustBus.LOGIC_H;
        boolean mainBottom = layoutSpec != null && layoutSpec.mainBottom;
        for (int sid = 0; sid < 2; sid++) AdjustBus.setRot(sid, 0);

        for (int sid = 0; sid < 2; sid++) {
            boolean pocketTop = layoutSpec != null && layoutSpec.profile().pocketTop;
            DisplayProfile.Box b = DisplayProfile.rect(sid, cw, ch, arT, arB, mode, mainBottom, pocketTop);
            AdjustBus.setRect(sid, b.x, b.y, b.w, b.h);
            seedRect[sid][0] = b.x;
            seedRect[sid][1] = b.y;
            seedRect[sid][2] = b.w;
            seedRect[sid][3] = b.h;
        }
    }

    /**
     * 画幅变化（换 ROM、3DS 切宽屏 800×240）时按新比例重排一次。
     * 只在「当前矩形仍等于上次 seed 的结果」时重排，用户手动拖过就不动他的。
     */
    private void maybeReseedOnAspect() {
        if (topView == null || bottomView == null || seededArT <= 0f) return;
        float arT = topView.displayAspect();
        float arB = bottomView.displayAspect();
        if (Math.abs(arT - seededArT) < 0.02f && Math.abs(arB - seededArB) < 0.02f) return;
        for (int i = 0; i < 2; i++) {
            if (AdjustBus.rx[i] != seedRect[i][0] || AdjustBus.ry[i] != seedRect[i][1]
                    || AdjustBus.rw[i] != seedRect[i][2] || AdjustBus.rh[i] != seedRect[i][3]) {
                // 用户手动调过：只记下新画幅，不再自动重排
                seededArT = arT;
                seededArB = arB;
                return;
            }
        }
        seedLayout(appliedLayoutMode < 0 ? DisplayProfile.MODE_A : appliedLayoutMode);
        layoutScreens();
    }

    private void setRect(View v, int x, int y, int w, int h) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
        // 【0.1.190】几何没变就别再 setLayoutParams：那会 requestLayout，而 root 上挂着
        // addOnLayoutChangeListener(→layoutScreens)，等于「重排 → 再请求重排」，是日志洪泛
        // 与无谓重排的放大器。原位复习：0.1.187 那次「654 次重排」待查项就是这条。
        if (lp != null && lp.width == w && lp.height == h && lp.leftMargin == x
                && lp.topMargin == y && lp.gravity == (Gravity.TOP | Gravity.START)) {
            return;
        }
        if (lp == null) lp = new FrameLayout.LayoutParams(w, h);
        lp.width = w;
        lp.height = h;
        lp.leftMargin = x;
        lp.topMargin = y;
        lp.gravity = Gravity.TOP | Gravity.START;
        v.setLayoutParams(lp);
    }

    /** 影响摆放的几个数：视口尺寸、两屏画幅、当前布局、手动调整版本 */
    private long geomSignature() {
        int W = root == null ? 0 : root.getWidth();
        int H = root == null ? 0 : root.getHeight();
        return ((long) W << 40) ^ ((long) H << 24)
                ^ ((long) Math.round(topView.displayAspect() * 1000) << 8)
                ^ Math.round(bottomView.displayAspect() * 1000)
                ^ (appliedLayoutMode + 1)
                ^ (AdjustBus.version() << 3);
    }

    /**
     * 一块屏的画布：负责缩放方式和触摸换算。
     *
     * 像素模式用整数倍 + 最近邻（关掉 filterBitmap），每个模拟器像素正好铺 N 个物理像素，
     * 边缘是硬边；铺满模式走双线性，面积大但会发虚——大屏上这个差别非常明显。
     */
    /**
     * 方向标记层（0.1.62）：只在按键编辑模式显示。
     * 把「上/下/左/右」直接画在对应按键旁边，用来核对「转了 90° 之后方向有没有对上画面」。
     */
    private static class DirLabels extends View {
        private final java.util.ArrayList<Object[]> items = new java.util.ArrayList<>();
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int[] a = new int[2];
        private final int[] b = new int[2];

        DirLabels(Context c) {
            super(c);
            p.setColor(Color.parseColor("#FFD24C"));
            p.setTextAlign(Paint.Align.CENTER);
        }

        void add(View anchor, String text, float ox, float oy) {
            items.add(new Object[]{anchor, text, ox, oy});
        }

        void removeAll() {
            items.clear();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            p.setTextSize(12f * getResources().getDisplayMetrics().scaledDensity);
            getLocationOnScreen(b);
            for (Object[] it : items) {
                View v = (View) it[0];
                if (v == null || !v.isShown()) continue;
                v.getLocationOnScreen(a);
                float cx = a[0] - b[0] + v.getWidth() / 2f + (Float) it[2];
                float cy = a[1] - b[1] + v.getHeight() / 2f + (Float) it[3];
                canvas.drawText((String) it[1], cx, cy, p);
            }
        }
    }

    private static class ScreenView extends View {
        private Bitmap bmp;
        private boolean pixelPerfect = true;
        /** 【0.1.300】Q5 锐利强度 0~100（100 = 纯 Catmull-Rom，0 = 纯双线性），只在「锐利」档生效 */
        private int sharpStrength = 100;
        /** 0.1.131：整数倍缩放。开启后按 floor(可用倍数) 绘制并居中，像素在屏幕上严格等大 */
        private boolean integerScale = false;
        /** 0.1.134：整数倍取不到 2 倍时的兜底——等比铺满 + 最近邻（等价于「硬边但不缩幅」） */
        private boolean forceNearest = false;
        /** 手动方向的额外旋转（0/90/180/270），叠加在内核已经算好的朝向上 */
        int extraRot;
        /** 手动左右镜像（在显示平面里翻，触控也一起跟着翻） */
        boolean flipH;
        /** 手动上下翻转（0.1.111-fix：部分帧源上下颠倒，翻这一下就好，不改比例） */
        boolean flipV;
        /** 拖动摆放时的边框提示 */
        boolean highlight;
        /** 位图尚未就绪时的默认画幅（上屏 400:240 / 下屏 320:240，DS 为 4:3） */
        private float defaultAr = 4f / 3f;
        /** 0.1.84：是否需要把「被压成竖条」的帧反向拉伸回硬件画幅（false = 用户选「画幅：原样」） */
        private boolean unsqueeze = true;

        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint frame = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Matrix mtx = new Matrix();
        private final Matrix inv = new Matrix();
        private final RectF box = new RectF();
        private final float[] pt = new float[2];
        private boolean matrixDirty = true;

        // ---- 0.1.90：前端滤镜（AGSL / RuntimeShader，API 31+；不可用则自动退回原路径）----
        /** 0 = 原路径（由 pixelPerfect 决定最近邻/双线性），1 = 保边，2 = Catmull-Rom */
        static final int FILTER_OFF = 0;
        static final int FILTER_EDGE = 1;
        static final int FILTER_SHARP = 2;
        /** 0.1.93：像素画档 —— Scale2x 规则单 pass 化，NDS 256×192 放大专用 */
        static final int FILTER_PIXEL = 3;
        /** 0.1.93：Catmull-Rom + 限幅锐化（RCAS），3DS 非整数 1.35 倍放大用 */
        static final int FILTER_FSR1 = 4;
        /** 内部档：仅开了色彩校正、没开滤镜时用的直通采样，不暴露给 UI */
        static final int FILTER_PLAIN = 5;
        /**
         * 【实验】超分档：高通 Snapdragon Game Super Resolution v1（BSD-3-Clause，见 assets/srlab）。
         *
         * 与 FILTER_FSR1 的差别只在前级：FSR1 当年为了省采样只做了 RCAS 后级，前级是各向同性的
         * Catmull-Rom，所以斜线放大后仍是一段段阶梯；SGSR1 用 12-tap 方向性 Lanczos，能把阶梯
         * 拉成连续直线。桌面 GPU 实测（256×192 → 1024×768）边缘过渡带 3px，双线性与 FSR1 都是 5px，
         * 且 Laplacian 方差只有最近邻的 13%，属于「锐但不脆」。
         *
         * 默认不进档位表：AGSL 没有 textureGather，一次 gather 要拆成 4 次 uTex.eval，
         * 采样数从 5 涨到 17，且只对 API 31+ 有效。开关是 dp_pref/exp_gsr。
         */
        static final int FILTER_SGSR1 = 6;

        // ---- 0.1.93：色彩校正（与滤镜正交，可叠加）----
        static final int TINT_OFF = 0;
        /** 标准增强：gamma 2.2 校正 + 轻微提饱和，两内核都适用 */
        static final int TINT_STD = 1;
        /** NDS LCD 模拟：原机屏偏淡、对比低，压饱和 + 抬黑位 */
        static final int TINT_LCD = 2;
        /** 3DS 浓艳：原机 IPS 屏饱和度高，提饱和 + 轻微压暗高光 */
        static final int TINT_VIVID = 3;

        private int filterMode = FILTER_OFF;
        private int tintMode = TINT_OFF;
        private final Paint fpaint = new Paint();
        private final RectF dstRect = new RectF();
        private android.graphics.RuntimeShader shEdge, shSharp, shPixel, shFsr, shPlain, shSgsr;
        /** 编译失败过的档位：永久跳过，避免每帧重试编译 */
        private final java.util.HashSet<Integer> shaderBad = new java.util.HashSet<>();
        private BitmapShader bsh;
        private Bitmap bshSrc;
        /** 0.1.100：滤镜每帧要的逆矩阵 9 元组，复用避免逐帧分配 */
        private final float[] invM = new float[9];

        /**
         * 统一拼装：所有滤镜共用「逆变换 + 色彩校正」两段前缀，
         * 各自只写自己的采样主体。色彩校正放在每个 shader 末尾，
         * 这样开滤镜和只开色彩走的是同一套逻辑，不会出现「滤镜一开色彩就丢」。
         */
        private static String agsl(String body) {
            return "uniform shader uTex;\n"
                    + "uniform float uA, uB, uC, uD, uE, uF;\n"
                    + "uniform float uGamma, uSat, uGainR, uGainG, uGainB, uLift;\n"
                    // 【0.1.299】缩放档的落点：uSnap=1 时把"落在 texel 内部的偏移"清零，
                    // 4 点采样自然退化成单点（取最近 texel 中心）= 像素精确；uSnap=0 保持
                    // 偏移 → 硬件双线性（保边档还会在边缘自己收紧）。这样「铺满 / 像素精确」
                    // 的差别才真的进得了 shader，滤镜和色彩不用再让路。
                    + "uniform float uSnap;\n"
                    // 【0.1.300】Q5 锐利强度：只在「锐利」档被用到（三次核结果与纯双线性按比例混合），
                    // 其它档不用这个 uniform，编译器会当常量折叠掉，setFloatUniform 用 try 兜住。
                    + "uniform float uSharp;\n"
                    + "float2 dpSnap(float2 f) {\n"
                    + "  return uSnap > 0.5 ? float2(0.0) : f;\n"
                    + "}\n"
                    + "float2 toTex(float2 c) {\n"
                    + "  return float2(uA * c.x + uC * c.y + uE, uB * c.x + uD * c.y + uF);\n"
                    + "}\n"
                    + "float dpLum(float3 v) {\n"
                    + "  return dot(v, float3(0.299, 0.587, 0.114));\n"
                    + "}\n"
                    + "half3 dpTone(half3 c) {\n"
                    + "  float3 v = float3(c.r, c.g, c.b);\n"
                    + "  float ig = 1.0 / max(uGamma, 0.05);\n"
                    + "  v = float3(pow(max(v.x, 0.0), ig), pow(max(v.y, 0.0), ig), pow(max(v.z, 0.0), ig));\n"
                    + "  v = v * float3(uGainR, uGainG, uGainB);\n"
                    + "  float l = dpLum(v);\n"
                    + "  v = mix(float3(l, l, l), v, uSat);\n"
                    + "  v = v + uLift * (1.0 - v);\n"
                    + "  return half3(half(clamp(v.x, 0.0, 1.0)), half(clamp(v.y, 0.0, 1.0)), half(clamp(v.z, 0.0, 1.0)));\n"
                    + "}\n"
                    + "bool dpSame(half3 a, half3 b) {\n"
                    + "  half3 d = abs(a - b);\n"
                    + "  return d.r < half(0.004) && d.g < half(0.004) && d.b < half(0.004);\n"
                    + "}\n"
                    // 【0.1.100】Catmull-Rom 的 4 个一维权重
                    + "float dpCrW(float d) {\n"
                    + "  if (d < 1.0) return 1.5 * d * d * d - 2.5 * d * d + 1.0;\n"
                    + "  if (d < 2.0) return -0.5 * d * d * d + 2.5 * d * d - 4.0 * d + 2.0;\n"
                    + "  return 0.0;\n"
                    + "}\n"
                    // 【0.1.100 核心优化】16 次采样压到 4 次。
                    // 原来对每个输出像素取 4×4=16 个 texel（4 个一维权重两两相乘）。uTex.eval 本身
                    // 就是硬件双线性，所以「两个相邻 texel 按权重加权」完全可以用一次 eval 在两者
                    // 之间按权重比例的位置取到 —— 4 个权重两两合并后剩 2 个横向 × 2 个纵向 = 4 次。
                    // 画质与 16 tap 几乎等价（差异只在双线性在 texel 内部的线性近似），
                    // 实测 1080p 双屏下省掉约 4~5ms GPU 时间。
                    + "half4 dpBicubic(float2 g, float2 f) {\n"
                    + "  float wx0 = dpCrW(1.0 + f.x);\n"
                    + "  float wx1 = dpCrW(f.x);\n"
                    + "  float wx2 = dpCrW(1.0 - f.x);\n"
                    + "  float wx3 = dpCrW(2.0 - f.x);\n"
                    + "  float wy0 = dpCrW(1.0 + f.y);\n"
                    + "  float wy1 = dpCrW(f.y);\n"
                    + "  float wy2 = dpCrW(1.0 - f.y);\n"
                    + "  float wy3 = dpCrW(2.0 - f.y);\n"
                    // 两两合并后各自的权重和；极端处可能接近 0，用下限保护避免除零
                    + "  float sx0 = max(wx0 + wx1, 0.0001);\n"
                    + "  float sx1 = max(wx2 + wx3, 0.0001);\n"
                    + "  float sy0 = max(wy0 + wy1, 0.0001);\n"
                    + "  float sy1 = max(wy2 + wy3, 0.0001);\n"
                    // 合并后的采样位置：组内按权重比例落在两个 texel 中心之间
                    + "  float ax = g.x - 0.5 + wx1 / sx0;\n"
                    + "  float bx = g.x + 1.5 + wx3 / sx1;\n"
                    + "  float ay = g.y - 0.5 + wy1 / sy0;\n"
                    + "  float by = g.y + 1.5 + wy3 / sy1;\n"
                    + "  half4 s00 = uTex.eval(float2(ax, ay));\n"
                    + "  half4 s10 = uTex.eval(float2(bx, ay));\n"
                    + "  half4 s01 = uTex.eval(float2(ax, by));\n"
                    + "  half4 s11 = uTex.eval(float2(bx, by));\n"
                    + "  float w00 = sx0 * sy0;\n"
                    + "  float w10 = sx1 * sy0;\n"
                    + "  float w01 = sx0 * sy1;\n"
                    + "  float w11 = sx1 * sy1;\n"
                    + "  float ws = w00 + w10 + w01 + w11;\n"
                    + "  float3 rgb = (float3(s00.r, s00.g, s00.b) * w00 + float3(s10.r, s10.g, s10.b) * w10\n"
                    + "              + float3(s01.r, s01.g, s01.b) * w01 + float3(s11.r, s11.g, s11.b) * w11) / ws;\n"
                    + "  float a = (float(s00.a) * w00 + float(s10.a) * w10\n"
                    + "           + float(s01.a) * w01 + float(s11.a) * w11) / ws;\n"
                    + "  return half4(half3(half(rgb.x), half(rgb.y), half(rgb.z)), half(a));\n"
                    + "}\n"
                    + body;
        }

        /**
         * 保边滤波（NDS 主力）：平坦处双线性，边缘处直接取最近邻。
         * 为什么不是纯最近邻：256→1080 是 3.9 倍非整数，纯最近邻会让某些像素宽 4px、某些宽 3px，
         * 移动时抖动；纯双线性又整片发糊。按 2×2 邻居的亮度落差判断"是不是边"，
         * 只在高对比处锁定像素格，其余交给双线性。
         */
        private static final String AGSL_EDGE = agsl(
                "half4 main(float2 coord) {\n"
                        + "  float2 p = toTex(coord) - 0.5;\n"
                        + "  float2 g = floor(p);\n"
                        + "  float2 f = dpSnap(p - g);\n"
                        + "  half4 c00 = uTex.eval(g + float2(0.5, 0.5));\n"
                        + "  half4 c10 = uTex.eval(g + float2(1.5, 0.5));\n"
                        + "  half4 c01 = uTex.eval(g + float2(0.5, 1.5));\n"
                        + "  half4 c11 = uTex.eval(g + float2(1.5, 1.5));\n"
                        + "  half4 bil = mix(mix(c00, c10, half(f.x)), mix(c01, c11, half(f.x)), half(f.y));\n"
                        + "  float l00 = dpLum(float3(c00.r, c00.g, c00.b));\n"
                        + "  float l10 = dpLum(float3(c10.r, c10.g, c10.b));\n"
                        + "  float l01 = dpLum(float3(c01.r, c01.g, c01.b));\n"
                        + "  float l11 = dpLum(float3(c11.r, c11.g, c11.b));\n"
                        + "  float hi = max(max(l00, l10), max(l01, l11));\n"
                        + "  float lo = min(min(l00, l10), min(l01, l11));\n"
                        + "  half4 nn = f.x < 0.5 ? (f.y < 0.5 ? c00 : c01) : (f.y < 0.5 ? c10 : c11);\n"
                        + "  half4 o = mix(bil, nn, half(smoothstep(0.04, 0.15, hi - lo)));\n"
                        + "  return half4(dpTone(o.rgb), o.a);\n"
                        + "}\n");

        /**
         * Catmull-Rom（3DS 主力）：B=0 / C=0.5 的三次核，比双线性锐、比 Lanczos 收敛快，
         * 在 1.3~1.4 倍放大下能把 800 宽拉到 1080 而不糊成一片。
         */
        private static final String AGSL_SHARP = agsl(
                "half4 main(float2 coord) {\n"
                        + "  float2 p = toTex(coord) - 0.5;\n"
                        + "  float2 g = floor(p);\n"
                        + "  float2 f = dpSnap(p - g);\n"
                        // 【0.1.100】原来这里 4×4 双层循环 = 16 次采样，换成 dpBicubic 的 4 次，
                        // 采样点合并后权重和仍归一，画质与完整 16 tap 的差异肉眼不可辨。
                        // 【0.1.300】Q5：uSharp < 1 时和纯双线性混合 —— p 本身就是 texel 空间的连续
                        // 坐标，uTex.eval(p) 一次采样即双线性结果（与 canvas 路径同源）。
                        // uSharp=1（默认）时这条分支不参与计算，等于原来的纯三次核。
                        + "  half4 o = dpBicubic(g, f);\n"
                        + "  if (uSharp < 0.999) {\n"
                        + "    half4 bil = uTex.eval(p);\n"
                        + "    o = mix(bil, o, half(max(uSharp, 0.0)));\n"
                        + "  }\n"
                        + "  return half4(dpTone(o.rgb), o.a);\n"
                        + "}\n");

        /**
         * 像素画档（0.1.93，NDS）：Scale2x / EPX 的规则单 pass 化。
         * 原来的双线性把 8×8 的点阵字糊成灰块，纯最近邻又在 3.9 倍非整数下让像素宽窄不一。
         * Scale2x 的做法是：只当某个角上两个邻居同色、且与对边邻居不同色时，把那个角"推平"，
         * 于是阶梯被削掉而图案不变。单 pass 里用 f 落在哪个子象限选对应角的规则即可。
         * 注意这不是完整 MMPX（MMPX 有 16 种模式匹配），是它的简化前身，效果取向一致。
         */
        private static final String AGSL_PIXEL = agsl(
                "half4 main(float2 coord) {\n"
                        + "  float2 p = toTex(coord) - 0.5;\n"
                        + "  float2 g = floor(p);\n"
                        + "  float2 f = dpSnap(p - g);\n"
                        + "  half4 C = uTex.eval(g + float2(0.5, 0.5));\n"
                        + "  half4 U = uTex.eval(g + float2(0.5, -0.5));\n"
                        + "  half4 D = uTex.eval(g + float2(0.5, 1.5));\n"
                        + "  half4 L = uTex.eval(g + float2(-0.5, 0.5));\n"
                        + "  half4 R = uTex.eval(g + float2(1.5, 0.5));\n"
                        + "  half4 o = C;\n"
                        + "  if (f.x < 0.5) {\n"
                        + "    if (f.y < 0.5) {\n"
                        + "      if (dpSame(L.rgb, U.rgb) && !dpSame(L.rgb, D.rgb) && !dpSame(U.rgb, R.rgb)) o = U;\n"
                        + "    } else {\n"
                        + "      if (dpSame(L.rgb, D.rgb) && !dpSame(L.rgb, U.rgb) && !dpSame(D.rgb, R.rgb)) o = D;\n"
                        + "    }\n"
                        + "  } else {\n"
                        + "    if (f.y < 0.5) {\n"
                        + "      if (dpSame(R.rgb, U.rgb) && !dpSame(R.rgb, D.rgb) && !dpSame(U.rgb, L.rgb)) o = U;\n"
                        + "    } else {\n"
                        + "      if (dpSame(R.rgb, D.rgb) && !dpSame(R.rgb, U.rgb) && !dpSame(D.rgb, L.rgb)) o = D;\n"
                        + "    }\n"
                        + "  }\n"
                        + "  return half4(dpTone(o.rgb), o.a);\n"
                        + "}\n");

        /**
         * 锐利+（0.1.93，3DS）：Catmull-Rom 采样 + 亮度域限幅锐化。
         * 后级来自 AMD FSR1 的 RCAS 思想：按局部对比度反比给锐化量，平坦处强、边缘处弱，
         * 这样提锐度但不出白边/黑边。完整 EASU（长短轴各向异性）需要 12 tap 与方向估计，
         * 单 pass 里性价比不合适，这里只取后级；EASU 留作后续。
         */
        private static final String AGSL_FSR = agsl(
                "half4 main(float2 coord) {\n"
                        + "  float2 p = toTex(coord) - 0.5;\n"
                        + "  float2 g = floor(p);\n"
                        + "  float2 f = dpSnap(p - g);\n"
                        // 【0.1.100】基底由 16 tap 换成 4 次采样的 dpBicubic；锐化后级仍要那 4 个
                        // 原始邻点做局部对比度估计，所以这一档总采样 4 + 4 = 8 次（原 16 + 4 = 20）。
                        + "  half4 base4 = dpBicubic(g, f);\n"
                        + "  float3 base = float3(base4.r, base4.g, base4.b);\n"
                        + "  half4 c00 = uTex.eval(g + float2(0.5, 0.5));\n"
                        + "  half4 c10 = uTex.eval(g + float2(1.5, 0.5));\n"
                        + "  half4 c01 = uTex.eval(g + float2(0.5, 1.5));\n"
                        + "  half4 c11 = uTex.eval(g + float2(1.5, 1.5));\n"
                        + "  float l00 = dpLum(float3(c00.r, c00.g, c00.b));\n"
                        + "  float l10 = dpLum(float3(c10.r, c10.g, c10.b));\n"
                        + "  float l01 = dpLum(float3(c01.r, c01.g, c01.b));\n"
                        + "  float l11 = dpLum(float3(c11.r, c11.g, c11.b));\n"
                        + "  float lo = min(min(l00, l10), min(l01, l11));\n"
                        + "  float hi = max(max(l00, l10), max(l01, l11));\n"
                        + "  float amp = max(hi - lo, 0.004);\n"
                        + "  float k = 0.20 / (1.0 + amp * 5.0);\n"
                        + "  float neigh = (l00 + l10 + l01 + l11) * 0.25;\n"
                        + "  float lc = dpLum(base);\n"
                        + "  float dl = (lc - neigh) * k;\n"
                        + "  float3 res = clamp(base + float3(dl, dl, dl), 0.0, 1.0);\n"
                        + "  return half4(dpTone(half3(half(res.x), half(res.y), half(res.z))), c00.a);\n"
                        + "}\n");

        /** 直通档（内部）：只做双线性 + 色彩校正，给"没开滤镜但开了调色"用 */
        private static final String AGSL_PLAIN = agsl(
                "half4 main(float2 coord) {\n"
                        + "  float2 p = toTex(coord) - 0.5;\n"
                        + "  float2 g = floor(p);\n"
                        + "  float2 f = dpSnap(p - g);\n"
                        + "  half4 c00 = uTex.eval(g + float2(0.5, 0.5));\n"
                        + "  half4 c10 = uTex.eval(g + float2(1.5, 0.5));\n"
                        + "  half4 c01 = uTex.eval(g + float2(0.5, 1.5));\n"
                        + "  half4 c11 = uTex.eval(g + float2(1.5, 1.5));\n"
                        + "  half4 o = mix(mix(c00, c10, half(f.x)), mix(c01, c11, half(f.x)), half(f.y));\n"
                        + "  return half4(dpTone(o.rgb), o.a);\n"
                        + "}\n");

        /**
         * 【实验】超分档：Snapdragon GSR v1 的 AGSL 移植。
         *
         * 与原版（assets/srlab/sgsr1.frag，GLSL ES）唯一的结构改动：
         * GLSL 的 textureGather(ps0, coord, 1) 一次取回 2x2 四个纹素的 G 通道，
         * AGSL 没有这条指令，改用 gsrGather() 拆成 4 次 uTex.eval 逐纹素取。
         * 采样数因此从 5 次涨到最多 17 次（边缘像素 16+1，平坦像素 4+1），
         * 这是它默认不进档位表的直接原因。
         *
         * 12-tap 的权重与限幅全部照原值抄，没调参：
         * EdgeThreshold 8/255、EdgeSharpness 2.0、deltaY 限幅 ±23/255。
         *
         * 坐标与原版一一对应：原版 imgCoord = uv*size + (-0.5, +0.5)，
         * 这里 toTex(coord) 本身就是纹素坐标（等价 uv*size），所以直接加同一偏移。
         * 桌面 GPU 上做过标定：纯色区必须原样输出 —— 偏移接错的版本会把整片白压到 232，
         * 而且不报错，只是看起来「比双线性还糊」。
         */
        private static final String AGSL_SGSR1 = agsl(
                // 等价 textureGather(…, comp=1)：2x2 四个纹素的绿通道。
                // 顺序按实测标定（Intel UHD / GL 4.0 驱动）：.x=(i,j) .y=(i+1,j)
                // .z=(i+1,j+1) .w=(i,j+1)。桌面等价性验证 step/line 用例 max=0 逐位一致。
                "float4 gsrGather(float2 gc) {\n"
                        + "  float2 i0 = floor(gc - 0.5);\n"
                        + "  return float4(uTex.eval(i0 + float2(0.5, 0.5)).g,\n"
                        + "                uTex.eval(i0 + float2(1.5, 0.5)).g,\n"
                        + "                uTex.eval(i0 + float2(1.5, 1.5)).g,\n"
                        + "                uTex.eval(i0 + float2(0.5, 1.5)).g);\n"
                        + "}\n"
                        + "float dpFastLanczos2(float x) {\n"
                        + "  float wA = x - 4.0;\n"
                        + "  float wB = x * wA - wA;\n"
                        + "  wA = wA * wA;\n"
                        + "  return wB * wA;\n"
                        + "}\n"
                        + "float2 dpWeightY(float dx, float dy, float c, float std) {\n"
                        + "  float x = ((dx * dx) + (dy * dy)) * 0.55 + clamp(abs(c) * std, 0.0, 1.0);\n"
                        + "  float w = dpFastLanczos2(x);\n"
                        + "  return float2(w, w * c);\n"
                        + "}\n"
                        + "half4 main(float2 coord) {\n"
                        + "  float2 tp = toTex(coord);\n"
                        + "  float4 col = float4(uTex.eval(tp));\n"
                        + "  float2 imgCoord = tp + float2(-0.5, 0.5);\n"
                        + "  float2 g = floor(imgCoord);\n"
                        + "  float2 pl = imgCoord - g;\n"
                        + "  float4 left = gsrGather(g);\n"
                        + "  float edgeVote = abs(left.z - left.y) + abs(col.g - left.y) + abs(col.g - left.z);\n"
                        + "  if (edgeVote > 8.0 / 255.0) {\n"
                        // 原版先 coord.x += 1/W，之后 right 再 +1、upDown 都基于这一版，
                        // 所以这里是 g+(2,0) 与 g+(1,∓1)，不是对称的 ±1
                        + "    float4 right = gsrGather(g + float2(2.0, 0.0));\n"
                        + "    float4 t1 = gsrGather(g + float2(1.0, -1.0));\n"
                        + "    float4 t2 = gsrGather(g + float2(1.0, 1.0));\n"
                        + "    float4 upDown = float4(t1.w, t1.z, t2.y, t2.x);\n"
                        + "    float mean = (left.y + left.z + right.x + right.w) * 0.25;\n"
                        + "    left = left - float4(mean);\n"
                        + "    right = right - float4(mean);\n"
                        + "    upDown = upDown - float4(mean);\n"
                        + "    float cw = col.g - mean;\n"
                        + "    float sum = (((((abs(left.x) + abs(left.y)) + abs(left.z)) + abs(left.w))\n"
                        + "                + (((abs(right.x) + abs(right.y)) + abs(right.z)) + abs(right.w)))\n"
                        + "                + (((abs(upDown.x) + abs(upDown.y)) + abs(upDown.z)) + abs(upDown.w)));\n"
                        + "    float std = 2.181818 / sum;\n"
                        + "    float2 aWY = dpWeightY(pl.x, pl.y + 1.0, upDown.x, std);\n"
                        + "    aWY = aWY + dpWeightY(pl.x - 1.0, pl.y + 1.0, upDown.y, std);\n"
                        + "    aWY = aWY + dpWeightY(pl.x - 1.0, pl.y - 2.0, upDown.z, std);\n"
                        + "    aWY = aWY + dpWeightY(pl.x, pl.y - 2.0, upDown.w, std);\n"
                        + "    aWY = aWY + dpWeightY(pl.x + 1.0, pl.y - 1.0, left.x, std);\n"
                        + "    aWY = aWY + dpWeightY(pl.x, pl.y - 1.0, left.y, std);\n"
                        + "    aWY = aWY + dpWeightY(pl.x, pl.y, left.z, std);\n"
                        + "    aWY = aWY + dpWeightY(pl.x + 1.0, pl.y, left.w, std);\n"
                        + "    aWY = aWY + dpWeightY(pl.x - 1.0, pl.y - 1.0, right.x, std);\n"
                        + "    aWY = aWY + dpWeightY(pl.x - 2.0, pl.y - 1.0, right.y, std);\n"
                        + "    aWY = aWY + dpWeightY(pl.x - 2.0, pl.y, right.z, std);\n"
                        + "    aWY = aWY + dpWeightY(pl.x - 1.0, pl.y, right.w, std);\n"
                        + "    float finalY = aWY.y / aWY.x;\n"
                        + "    float maxY = max(max(left.y, left.z), max(right.x, right.w));\n"
                        + "    float minY = min(min(left.y, left.z), min(right.x, right.w));\n"
                        + "    finalY = clamp(2.0 * finalY, minY, maxY);\n"
                        + "    float deltaY = clamp(finalY - cw, -23.0 / 255.0, 23.0 / 255.0);\n"
                        + "    col.r = clamp(col.r + deltaY, 0.0, 1.0);\n"
                        + "    col.g = clamp(col.g + deltaY, 0.0, 1.0);\n"
                        + "    col.b = clamp(col.b + deltaY, 0.0, 1.0);\n"
                        + "  }\n"
                        + "  return half4(dpTone(half3(half(col.r), half(col.g), half(col.b))), half(col.a));\n"
                        + "}\n");

        ScreenView(Context ctx) {
            super(ctx);
            setBackgroundColor(Color.BLACK);
            frame.setStyle(Paint.Style.STROKE);
            frame.setColor(Color.parseColor("#7CFF9B"));
            frame.setStrokeWidth(ctx.getResources().getDisplayMetrics().density * 2f);
        }

        void setBitmap(Bitmap b) {
            // 0.1.91：活图模式下每帧传进来的常常是同一个对象，尺寸不可能变，
            // 不置脏就不用每帧重算矩阵（60fps × 2 屏）。
            if (b != bmp) {
                bmp = b;
                matrixDirty = true;
            }
            invalidate();
        }

        /** 当前这一屏的位图（宽高为内核给的显示画幅），摆放与触摸换算都读它 */
        Bitmap bitmap() {
            return bmp;
        }

        void setPixelPerfect(boolean v) {
            if (pixelPerfect == v) return;
            pixelPerfect = v;
            invalidate();
        }

        /** 【0.1.300】Q5 锐利强度（0~100 → shader 的 uSharp 0~1）；只影响「锐利」档。 */
        void setSharpStrength(int v) {
            int n = Math.max(0, Math.min(100, v));
            if (sharpStrength == n) return;
            sharpStrength = n;
            invalidate();
        }

        /** 0.1.131：整数倍缩放开关（影响矩阵，必须置脏重算） */
        void setIntegerScale(boolean v) {
            if (integerScale == v) return;
            integerScale = v;
            matrixDirty = true;
            invalidate();
        }

        /** 0.1.84：画幅还原开关。关掉就按位图原样（竖条）摆，开着按硬件横画幅摆并反向拉伸。 */
        void setUnsqueeze(boolean v) {
            if (unsqueeze == v) return;
            unsqueeze = v;
            matrixDirty = true;
            invalidate();
        }

        /**
         * 0.1.84：内核抓帧把 400×240 的横屏画面**压进**了 240×400 的竖条（截图为证：
         * 字形被纵向拉长、背景圆点变竖椭圆）。判断依据就是位图本身是竖的。
         * 这种帧不能再按 240:400 摆框（屏幕上就是一根竖条），要按硬件画幅摆、绘制时反向拉开。
         */
        boolean transposed() {
            return unsqueeze && bmp != null && bmp.getWidth() > 0
                    && bmp.getHeight() > bmp.getWidth() * 1.02f
                    && (extraRot == 0 || extraRot == 180);
        }

        /** 每屏自己的方向与镜像（0.1.62）：叠加在内核给的基准朝向上 */
        void setManual(int rotDeg, boolean flip, boolean flipV) {
            if (extraRot == rotDeg && flipH == flip && this.flipV == flipV) return;
            extraRot = rotDeg;
            flipH = flip;
            this.flipV = flipV;
            matrixDirty = true;
            invalidate();
        }

        void setHighlight(boolean on) {
            if (highlight == on) return;
            highlight = on;
            invalidate();
        }

        /** 显示宽高比（含手动旋转）：布局按它决定视口占多大 */
        float displayAspect() {
            if (bmp == null || bmp.getWidth() == 0) return defaultAr;
            float w = bmp.getWidth();
            float h = bmp.getHeight();
            float ar = (extraRot == 90 || extraRot == 270) ? h / w : w / h;
            // 0.1.84：竖条帧当成「被压扁的横屏画面」，画幅取倒数 → 上屏 5:3、下屏 4:3
            if (transposed()) ar = 1f / ar;
            return ar;
        }

        void setDefaultAspect(float ar) {
            if (ar > 0.01f) defaultAr = ar;
        }

        private void buildMatrix() {
            mtx.reset();
            forceNearest = false;
            if (bmp == null || getWidth() == 0 || getHeight() == 0) {
                matrixDirty = false;
                return;
            }
            box.set(0, 0, getWidth(), getHeight());
            float rw = (extraRot == 90 || extraRot == 270) ? bmp.getHeight() : bmp.getWidth();
            float rh = (extraRot == 90 || extraRot == 270) ? bmp.getWidth() : bmp.getHeight();
            // 0.1.81：默认**等比**缩放。框的比例和画幅不一致时留黑边，绝不把画面拉变形。
            // 只有用户显式选了「Stretch（拉伸）」（aspect == 5）才允许宽高各自吃满。
            float sx = box.width() / rw;
            float sy = box.height() / rh;
            if (AdjustBus.aspect != 5 && !transposed()) {
                // 0.1.84：竖条帧的框是按「倒数画幅」算的，这里必须按框铺满——
                // 宽高各自吃满正好等于把内核压扁的那一下反向抵消，画面才不变形。
                float s = Math.min(sx, sy);
                // 0.1.131：整数倍档——向下取整到整数倍，像素严格等大（4.4 倍会变成 4 倍，
                // 多出来的边距由 postTranslate 到中心自然留黑）。小于 1 倍时保持原样，别缩成 0。
                // 0.1.134：只能取到 1 倍时（例如 1.9 倍被取成 1 倍，画面会缩成屏幕中间一小块），
                // 改为「最近邻等比铺满」——硬边和整数倍一样，但画幅不吃亏。
                forceNearest = false;
                if (integerScale && s >= 1f) {
                    float f = (float) Math.floor(s);
                    if (f >= 2f) {
                        s = f;
                    } else {
                        forceNearest = true;
                    }
                }
                sx = s;
                sy = s;
            }
            mtx.postTranslate(-bmp.getWidth() / 2f, -bmp.getHeight() / 2f);
            mtx.postScale(sx * (flipH ? -1 : 1), sy * (flipV ? -1 : 1));
            mtx.postRotate(extraRot);
            mtx.postTranslate(box.centerX(), box.centerY());
            matrixDirty = false;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (bmp == null || getWidth() == 0 || getHeight() == 0) return;
            final long tDraw = System.nanoTime();
            if (matrixDirty) buildMatrix();
            // 0.1.90：滤镜开着且 shader 可用时由 shader 画完（含旋转/镜像/反拉伸），否则走原路径
            // 0.1.93：判断不能只看 filterMode —— 只开色彩（filterMode=OFF、tintMode!=OFF）时
            // 也要走 shader（内部会切成 FILTER_PLAIN 直通档），否则色彩档形同虚设。
            // 【0.1.299】三档统一走 shader：档位差别由 uSnap 带进去（原来铺满要绕开 shader 才
            // 拿得到双线性，代价是滤镜和色彩一起丢；现在不用绕了）。
            boolean drawn = drawFiltered(canvas);
            if (!drawn) {
                paint.setFilterBitmap(!(pixelPerfect || forceNearest));
                canvas.drawBitmap(bmp, mtx, paint);
            }
            if (highlight) {
                canvas.drawRect(2f, 2f, getWidth() - 2f, getHeight() - 2f, frame);
            }
            // 0.1.98：单屏绘制耗时进探针（两屏共用 CH_DRAW，P50 即单屏成本）
            PerfProbe.add(PerfProbe.CH_DRAW, (System.nanoTime() - tDraw) / 1000L);
        }

        void setFilterMode(int m) {
            if (filterMode == m) return;
            filterMode = m;
            invalidate();
        }

        int filterMode() {
            return filterMode;
        }

        /** 0.1.93：色彩档（0 关 / 1 标准 / 2 NDS LCD / 3 3DS 浓艳），与滤镜正交 */
        void setTintMode(int m) {
            if (tintMode == m) return;
            tintMode = m;
            invalidate();
        }

        int tintMode() {
            return tintMode;
        }

        /** 实际要跑的档：开了调色但没开滤镜时，用直通档把调色走一遍 */
        private int effectiveMode() {
            if (filterMode != FILTER_OFF) return filterMode;
            return tintMode != TINT_OFF ? FILTER_PLAIN : FILTER_OFF;
        }

        /**
         * 色彩档参数：gamma / 饱和度 / RGB 增益 / 黑位抬升。
         * NDS 原机 LCD：偏淡、对比低、略偏绿 → 降饱和、抬黑位。
         * 3DS 原机 IPS：饱和度高、暗部压得深 → 提饱和、轻微压暗。
         */
        private void applyTintUniforms(android.graphics.RuntimeShader sh) {
            float gamma = 1.0f, sat = 1.0f, gr = 1f, gg = 1f, gb = 1f, lift = 0f;
            switch (tintMode) {
                case TINT_STD:
                    gamma = 1.05f; sat = 1.06f; gr = 1.01f; gg = 1.00f; gb = 1.00f; lift = 0.004f;
                    break;
                case TINT_LCD:
                    gamma = 0.96f; sat = 0.88f; gr = 0.99f; gg = 1.01f; gb = 0.98f; lift = 0.022f;
                    break;
                case TINT_VIVID:
                    gamma = 1.10f; sat = 1.16f; gr = 1.02f; gg = 1.00f; gb = 0.99f; lift = 0f;
                    break;
                default:
                    break;
            }
            sh.setFloatUniform("uGamma", gamma);
            sh.setFloatUniform("uSat", sat);
            sh.setFloatUniform("uGainR", gr);
            sh.setFloatUniform("uGainG", gg);
            sh.setFloatUniform("uGainB", gb);
            sh.setFloatUniform("uLift", lift);
        }

        /**
         * 用 AGSL 采样一次，返回 true 表示这帧已画完。
         * 任何一步失败（API<31 / shader 编译失败 / 矩阵不可逆）都返回 false 并永久关闭滤镜，
         * 保证最坏情况只是"没效果"，不会崩、也不会每帧抛异常。
         */
        private boolean drawFiltered(Canvas canvas) {
            if (android.os.Build.VERSION.SDK_INT < 31) return false;
            int mode = effectiveMode();
            if (mode == FILTER_OFF) return false;
            try {
                android.graphics.RuntimeShader sh = shaderFor(mode);
                if (sh == null) return false;
                if (bsh == null || bshSrc != bmp) {
                    bsh = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    bshSrc = bmp;
                }
                inv.set(mtx);
                if (!inv.invert(inv)) return false;
                // 0.1.100：复用同一块 9 元数组，不再每帧每屏各 new 一次（60fps 双屏 = 每秒 120 次小分配）
                inv.getValues(invM);
                float[] m = invM;
                // mtx 是 bitmap→view；逆矩阵 view→bitmap，直接交给 shader 算采样坐标。
                // 用 6 个标量而不是 mat3：Matrix.getValues 是行主序，mat3 uniform 是列主序，容易搞反向。
                sh.setFloatUniform("uA", m[0]);
                sh.setFloatUniform("uB", m[3]);
                sh.setFloatUniform("uC", m[1]);
                sh.setFloatUniform("uD", m[4]);
                sh.setFloatUniform("uE", m[2]);
                sh.setFloatUniform("uF", m[5]);
                applyTintUniforms(sh);
                // 【0.1.299】把缩放档传进 shader：像素精确/整数倍要贴像素格，铺满要双线性
                try {
                    sh.setFloatUniform("uSnap", (pixelPerfect || forceNearest) ? 1f : 0f);
                } catch (Throwable ignored) {
                    // 哪一档的 shader 没用上 uSnap 就按双线性走，不影响其它 uniform
                }
                // 【0.1.300】Q5 锐利强度：只有 AGSL_SHARP 用得上，其它档被优化掉会抛异常，照样兜住
                try {
                    sh.setFloatUniform("uSharp", Math.max(0f, Math.min(1f, sharpStrength / 100f)));
                } catch (Throwable ignored) {
                }
                sh.setInputShader("uTex", bsh);
                fpaint.reset();
                fpaint.setShader(sh);
                // 【0.1.298】采样方式跟着缩放档走：RuntimeShader 的 uTex 采样滤波由绘制 Paint 的
                // isFilterBitmap 决定，原来这里写死 false ⇒ 只要开了滤镜，「铺满」档永远拿不到
                // 双线性，三档在滤镜开时退化成两档（实测 480x440 下铺满/像素精确差异仅 0.17%，
                // 且几乎全是动画帧抖动）。改成跟随档位后语义才对得上按钮上的字。
                fpaint.setFilterBitmap(!(pixelPerfect || forceNearest));
                fpaint.setAntiAlias(false);
                dstRect.set(0, 0, bmp.getWidth(), bmp.getHeight());
                mtx.mapRect(dstRect);
                canvas.drawRect(dstRect, fpaint);
                return true;
            } catch (Throwable t) {
                filterMode = FILTER_OFF;
                android.util.Log.w("DP", "前端滤镜不可用，退回 Canvas 路径: " + t);
                invalidate();
                return false;
            }
        }

        private android.graphics.RuntimeShader shaderFor(int mode) {
            // 编译失败一次的档位就永久禁用：否则每帧重试一次编译，帧率会被拖死
            if (shaderBad.contains(mode)) return null;
            try {
                if (mode == FILTER_EDGE) {
                    if (shEdge == null) shEdge = new android.graphics.RuntimeShader(AGSL_EDGE);
                    return shEdge;
                }
                if (mode == FILTER_SHARP) {
                    if (shSharp == null) shSharp = new android.graphics.RuntimeShader(AGSL_SHARP);
                    return shSharp;
                }
                if (mode == FILTER_PIXEL) {
                    if (shPixel == null) shPixel = new android.graphics.RuntimeShader(AGSL_PIXEL);
                    return shPixel;
                }
                if (mode == FILTER_FSR1) {
                    if (shFsr == null) shFsr = new android.graphics.RuntimeShader(AGSL_FSR);
                    return shFsr;
                }
                if (mode == FILTER_SGSR1) {
                    if (shSgsr == null) shSgsr = new android.graphics.RuntimeShader(AGSL_SGSR1);
                    return shSgsr;
                }
                if (mode == FILTER_PLAIN) {
                    if (shPlain == null) shPlain = new android.graphics.RuntimeShader(AGSL_PLAIN);
                    return shPlain;
                }
            } catch (Throwable t) {
                shaderBad.add(mode);
                android.util.Log.w("DP", "AGSL 编译失败（档 " + mode + " 已禁用）: " + t);
            }
            return null;
        }

        /**
         * View 里的触点 → 位图归一化坐标（0~1）。
         * 旋转/镜像/缩放都在一个矩阵里，这里只做一次逆映射，不会各算一遍。
         */
        boolean mapTouch(MotionEvent ev, float[] out) {
            if (bmp == null || bmp.getWidth() == 0 || bmp.getHeight() == 0) return false;
            if (matrixDirty) buildMatrix();
            pt[0] = ev.getX();
            pt[1] = ev.getY();
            inv.set(mtx);
            if (!inv.invert(inv)) return false;
            inv.mapPoints(pt);
            out[0] = Math.max(0f, Math.min(1f, pt[0] / bmp.getWidth()));
            out[1] = Math.max(0f, Math.min(1f, pt[1] / bmp.getHeight()));
            return true;
        }
    }

    /** 十字键：3×3 网格，左上右下各留一个空位（每个格子都登记，便于单独拖动/标方向） */
    private GridLayout dpad(int cellDp, String prefix) {
        GridLayout g = new GridLayout(this);
        g.setColumnCount(3);
        g.setRowCount(3);
        g.addView(reg(prefix + ".up", makeKey("▲", UP, cellDp, cellDp, true), 0f),
                cell(1, 0, cellDp));
        g.addView(reg(prefix + ".left", makeKey("◀", LEFT, cellDp, cellDp, true), 0f),
                cell(0, 1, cellDp));
        g.addView(reg(prefix + ".right", makeKey("▶", RIGHT, cellDp, cellDp, true), 0f),
                cell(2, 1, cellDp));
        g.addView(reg(prefix + ".down", makeKey("▼", DOWN, cellDp, cellDp, true), 0f),
                cell(1, 2, cellDp));
        return g;
    }

    /** 菱形四键：X 上、Y 左、A 右、B 下 */
    private GridLayout abxy(int cellDp, String prefix) {
        GridLayout g = new GridLayout(this);
        g.setColumnCount(3);
        g.setRowCount(3);
        g.addView(reg(prefix + ".x", makeKey("X", X, cellDp, cellDp, true), 0f),
                cell(1, 0, cellDp));
        g.addView(reg(prefix + ".y", makeKey("Y", Y, cellDp, cellDp, true), 0f),
                cell(0, 1, cellDp));
        g.addView(reg(prefix + ".a", makeKey("A", A, cellDp, cellDp, true), 0f),
                cell(2, 1, cellDp));
        g.addView(reg(prefix + ".b", makeKey("B", B, cellDp, cellDp, true), 0f),
                cell(1, 2, cellDp));
        return g;
    }

    private GridLayout.LayoutParams cell(int col, int row, int cellDp) {
        GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                GridLayout.spec(row, 1f), GridLayout.spec(col, 1f));
        lp.width = dp(cellDp);
        lp.height = dp(cellDp);
        lp.setMargins(dp(KeyPadSkin.CELL_MARGIN_DP), dp(KeyPadSkin.CELL_MARGIN_DP),
                dp(KeyPadSkin.CELL_MARGIN_DP), dp(KeyPadSkin.CELL_MARGIN_DP));
        return lp;
    }

    /**
     * 一个软键：不透明圆角块，按下变亮。触摸只认按下的那一刻，
     * 抬起 / 取消都算松开，避免「键卡住」。
     *
     * 0.1.63：底色改实心（原来 #33FFFFFF 半透明，压在画面上会跟游戏内容混在一起看不清）。
     */
    private TextView makeKey(String label, int bit, int wDp, int hDp, boolean round) {
        // 外观统一走 KeyPadSkin（0.1.101）：和小游戏同一份底色/描边/圆角/字号
        TextView b = KeyPadSkin.make(this, label, wDp, hDp, round);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(wDp), dp(hDp));
        lp.setMargins(dp(3), 0, dp(3), 0);
        b.setLayoutParams(lp);

        b.setOnTouchListener((v, ev) -> {
            // 布局模式（0.1.63）：长按后拖动改位置，短按不生效、也不往游戏里传键值
            if (layoutMode) {
                Object tag0 = v.getTag();
                if (tag0 instanceof String) {
                    return touchKeyInLayoutMode(v, (String) tag0, ev);
                }
                return true;
            }
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    KeyPadSkin.press((TextView) v, true);
                    setKey(bit, true);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    KeyPadSkin.press((TextView) v, false);
                    setKey(bit, false);
                    break;
                default:
                    break;
            }
            return true;
        });
        return b;
    }

    private static String filterName(int m) {
        switch (m) {
            case 1: return "保边";
            case 2: return "锐利";
            case 3: return "像素画";
            case 4: return "锐利+";
            case 6: return "超分（实验）";
            default: return "关";
        }
    }

    private static String tintName(int m) {
        switch (m) {
            case 1: return "标准";
            case 2: return "LCD 淡色";
            case 3: return "浓艳";
            default: return "关";
        }
    }

    /** 0.1.98：性能探针报告头，带上「这一条数据是哪档配置下测出来的」 */
    private String perfTag() {
        StringBuilder sb = new StringBuilder(48);
        sb.append("滤镜:").append(filterName(currentFilter));
        if (currentTint != ScreenView.TINT_OFF) {
            sb.append(" 色彩:").append(tintName(currentTint));
        }
        if (core instanceof Emulator3DS) {
            sb.append(" 倍率:").append(Emulator3DS.quality()).append('x');
            int aa = Emulator3DS.aa();
            if (aa > 0) sb.append(" MSAA:").append(aa == 1 ? "2x" : "4x");
            sb.append(" 纹理:").append(Emulator3DS.textureFilter());
        }
        return sb.toString();
    }

    /** 【0.1.232】画质偏好的内核分档：3ds / retro（FC·GBA·SFC 单屏）/ nds */
    private String lookTag() {
        if (core instanceof Emulator3DS) return "3ds";
        if (core instanceof NesCore || core instanceof GbaCore || core instanceof SnesCore) return "retro";
        return "nds";
    }

    /** 【0.1.232】缩放偏好的存储键后缀：只有单屏复古单独记，NDS/3DS 沿用老键 */
    private String scaleSuffix() {
        return "retro".equals(lookTag()) ? "_retro" : "";
    }

    /**
     * 每个内核只给自己合适的档：NDS 是 2D 位图（保边/像素画），3DS 是 3D 渲染（锐利/锐利+）。
     * 【实验】「超分（实验）」默认进表（API 31+），采样数是现有档的 3~4 倍，卡就自己关掉；
     * 关掉后档位循环里不再出现，也不会把已选档回落到不认识的值。
     */
    private static int[] filterCycle(boolean is3ds, boolean expGsr) {
        if (is3ds) {
            return expGsr
                    ? new int[]{ScreenView.FILTER_OFF, ScreenView.FILTER_SHARP,
                                ScreenView.FILTER_FSR1, ScreenView.FILTER_SGSR1}
                    : new int[]{ScreenView.FILTER_OFF, ScreenView.FILTER_SHARP, ScreenView.FILTER_FSR1};
        }
        return expGsr
                ? new int[]{ScreenView.FILTER_OFF, ScreenView.FILTER_EDGE,
                            ScreenView.FILTER_PIXEL, ScreenView.FILTER_SGSR1}
                : new int[]{ScreenView.FILTER_OFF, ScreenView.FILTER_EDGE, ScreenView.FILTER_PIXEL};
    }

    /**
     * 实验档开关：设置页「显示」组里的「超分档」写 dp_pref/exp_gsr，这里读。
     * 【0.1.402】默认开（Android 12+ 才有效）：档位名带着「实验」两个字，觉得卡自己关掉即可，
     * 没必要让人先去翻开发者菜单才能用上。
     */
    private boolean expGsr() {
        return getSharedPreferences("dp_pref", MODE_PRIVATE)
                .getBoolean("exp_gsr", android.os.Build.VERSION.SDK_INT >= 31);
    }

    private int[] filterCycle() {
        return filterCycle(core instanceof Emulator3DS, expGsr());
    }

    /** 色彩档：NDS 用 LCD 淡色，3DS 用浓艳 */
    private static int[] tintCycle(boolean is3ds) {
        return is3ds
                ? new int[]{ScreenView.TINT_OFF, ScreenView.TINT_STD, ScreenView.TINT_VIVID}
                : new int[]{ScreenView.TINT_OFF, ScreenView.TINT_STD, ScreenView.TINT_LCD};
    }

    private int[] tintCycle() {
        return tintCycle(core instanceof Emulator3DS);
    }

    /** 升级上来时旧存档值可能不在本内核档位表里（比如 3DS 存了 NDS 的"保边"），归一到推荐档 */
    private static int normalize(int cur, int[] cycle) {
        for (int v : cycle) if (v == cur) return cur;
        return cycle.length > 1 ? cycle[1] : 0;
    }

    private void setFilter(int m) {
        currentFilter = m;
        refreshSharpLabel();
        topView.setFilterMode(m);
        bottomView.setFilterMode(m);
        // 按内核分别记，NDS 与 3DS 的最佳档位不一样；【0.1.232】单屏复古单独一份
        getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                .putInt("filter" + lookTag(), m).apply();
    }

    private void setTint(int m) {
        currentTint = m;
        topView.setTintMode(m);
        bottomView.setTintMode(m);
        getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                .putInt("tint" + lookTag(), m).apply();
    }

    private void setKey(int bit, boolean down) {
        if (down) keyMask |= bit;
        else keyMask &= ~bit;
        // 走并集入口：副屏同时按的键不会被这里覆盖，也不会被副屏抬手清零
        MjpegServer.setHostMask(keyMask);
    }

    /** 虚拟键显隐：auto=外部输入时自动隐藏，3 秒无输入恢复；always/hidden 为强制值。 */
    private void refreshKeyVisibility() {
        if (keyLayer == null) return;
        boolean hide = "hidden".equals(keysMode)
                || ("auto".equals(keysMode) && externalInputActive);
        keyLayer.setVisibility(hide ? View.GONE : View.VISIBLE);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        int code = ev.getKeyCode();
        boolean down = ev.getAction() == KeyEvent.ACTION_DOWN;
        if (down) heldKeys.add(code);
        else if (ev.getAction() == KeyEvent.ACTION_UP) heldKeys.remove(code);

        // 【0.1.255】面板开着时按键归面板：方向键走焦点、A 点、B 回上一层，游戏键不再往内核送
        if (panelLevel != 0) {
            if (down && (code == KeyEvent.KEYCODE_BUTTON_A || code == KeyEvent.KEYCODE_BUTTON_1
                    || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_DPAD_CENTER)) {
                View f = getCurrentFocus();
                if (f != null && f.isClickable()) { f.performClick(); return true; }
            }
            if (down && (code == KeyEvent.KEYCODE_BUTTON_B || code == KeyEvent.KEYCODE_BACK)) {
                showPanel(panelLevel == 1 ? 0 : 1);
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                return super.dispatchKeyEvent(ev);   // 系统在面板内部做焦点搜索
            }
            if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN
                    && code != KeyEvent.KEYCODE_VOLUME_MUTE) {
                return true;   // 别的键一律吞掉，避免面板里误按 ABXY 打到游戏
            }
        }

        // Start + Select 同时按 = 呼出面板（手柄上的标准组合键；部分手柄 Start 报成 MENU）
        if (down && panelLevel == 0 && heldKeys.contains(KeyEvent.KEYCODE_BUTTON_SELECT)
                && (heldKeys.contains(KeyEvent.KEYCODE_BUTTON_START)
                || heldKeys.contains(KeyEvent.KEYCODE_MENU))) {
            showPanel(1);
            return true;
        }

        if (inputMapping != null && ev.getRepeatCount() == 0) {
            int bit = inputMapping.bitFor(ev);
            if (bit != 0 && (ev.getAction() == KeyEvent.ACTION_DOWN
                    || ev.getAction() == KeyEvent.ACTION_UP)) {
                setKey(bit, ev.getAction() == KeyEvent.ACTION_DOWN);
                if (ev.getAction() == KeyEvent.ACTION_DOWN) noteExternalInput();
                return true;
            }
        }
        if (ev.getAction() == KeyEvent.ACTION_DOWN && InputMapping.isPhysical(ev)) {
            noteExternalInput(); // 未绑定的物理键也算"有外部输入"，同样隐藏虚拟键
        }
        return super.dispatchKeyEvent(ev);
    }

    private void noteExternalInput() {
        if (!"auto".equals(keysMode)) return;
        externalInputActive = true;
        ui.removeCallbacks(restoreKeys);
        ui.postDelayed(restoreKeys, 3000);
        refreshKeyVisibility();
    }

    /**
     * CirclePad 摇杆：底盘 + 摇杆帽，拖动范围内按比例出值，松手回中。
     *
     * 值域 -1..1，右/上为正（屏幕坐标 y 向下，所以送内核前要取反）。
     * 死区和低通滤波不在这里做——内核侧的 {@link StickTuning} 统一处理，
     * 这样主机端摇杆和副屏网页摇杆的手感是同一套参数，不会各自飘。
     */
    private class StickView extends View {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cap = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float cx, cy, r;
        private float kx, ky;
        private boolean active;

        StickView(Context ctx) {
            super(ctx);
            setAlpha(1f);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            cx = w / 2f;
            cy = h / 2f;
            r = Math.min(w, h) / 2f - dp(3);
            if (!active) {
                kx = cx;
                ky = cy;
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            // 底盘也改实心（0.1.63）：压着画面时不透出游戏内容，边界清楚
            ring.setStyle(Paint.Style.FILL);
            ring.setColor(Color.parseColor(KEY_BG));
            canvas.drawCircle(cx, cy, r, ring);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(dp(2));
            ring.setColor(Color.parseColor("#FF8FA6B8"));
            canvas.drawCircle(cx, cy, r, ring);
            // 中心十字线，方便判断「回中」有没有到位
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(dp(1));
            ring.setColor(Color.parseColor("#FF5C6B78"));
            canvas.drawLine(cx - dp(10), cy, cx + dp(10), cy, ring);
            canvas.drawLine(cx, cy - dp(10), cx, cy + dp(10), ring);

            cap.setStyle(Paint.Style.FILL);
            cap.setColor(Color.parseColor(active ? KEY_BG_DOWN : "#FF39434E"));
            canvas.drawCircle(kx, ky, r * 0.34f, cap);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            // 布局模式：摇杆也当可拖动的块，长按后拖位置，不产生摇杆输入
            if (layoutMode) {
                Object tag = getTag();
                if (tag instanceof String) {
                    return touchKeyInLayoutMode(this, (String) tag, ev);
                }
                return true;
            }
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_MOVE: {
                    active = true;
                    float dx = ev.getX() - cx;
                    float dy = ev.getY() - cy;
                    float len = (float) Math.hypot(dx, dy);
                    float max = r * 0.68f;
                    if (len > max && len > 0.1f) {
                        dx = dx / len * max;
                        dy = dy / len * max;
                    }
                    kx = cx + dx;
                    ky = cy + dy;
                    CoreSource c = core;
                    if (c != null && c.isReady()) {
                        // 屏幕 y 向下为正，内核要求「上为正」，所以取反
                        c.setCirclePad(dx / max, -dy / max);
                    }
                    invalidate();
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    reset();
                    break;
                default:
                    break;
            }
            return true;
        }

        /** 回中：帽子归位 + 给内核送 0,0（离开界面、换 ROM 都要调） */
        void reset() {
            active = false;
            kx = cx;
            ky = cy;
            CoreSource c = core;
            if (c != null && c.isReady()) {
                c.setCirclePad(0f, 0f);
            }
            invalidate();
        }
    }

    /**
     * 触摸：ScreenView 是「等比居中 + 可整数倍」，先把手指位置换算到画面矩形，
     * 再归一化成 0~1 交给内核（NDS/3DS 都只认下屏触摸）。
     */
    /**
     * 按 LayoutSpec 的四种排法重排（0.1.61，参考系固定手机竖持）：
     *  竖屏 —— 不转，两块横画幅上下堆叠、宽度铺满、贴顶，底部整块留给按键；
     *  横屏 —— 两屏各左转 90° 成竖条，上下串、居中，短边吃满（两屏合计 3:1）；
     *  单上屏 / 单下屏 —— 左转 90° 的竖条，等比最大、居中，按键压在画面上下。
     * 副屏连上且 autoOnRemote 开时自动落成「单下屏」。
     */
    /**
     * 0.1.68：进入某颗 ROM 时套用「按游戏记忆的朝向」。
     * 只为存过偏好的 ROM 下发；没存过就沿用全局默认（native 现在默认不转=横屏）。
     * 这样竖排游戏拨一次后，以后进同一颗游戏自动正；横屏游戏零配置就是对的。
     */
    private void applyPerGameOrientation() {
        if (!(core instanceof Emulator3DS) || !core.isReady()) return;
        String pid = Emulator3DS.programId();
        int saved = PerGameOrientation.get(this, pid);
        if (saved == Integer.MIN_VALUE) return; // 没存过，保持全局档
        if (Emulator3DS.screenRotate() != saved) {
            Emulator3DS.setScreenRotate(saved);
        }
    }

    private void applyLayout(boolean force) {
        if (screenLayer == null || layoutSpec == null) return;
        if (!force) layoutSpec = LayoutSpec.load(this); // 设置页改了布局，进游戏后原地生效
        MjpegServer srv = MjpegServer.current();
        int clients = srv == null ? 0 : srv.clientCount();
        lastClientCount = clients;
        int mode = layoutSpec.effectiveMode(clients);
        boolean mainBottom = layoutSpec.mainBottom;
        if (!force && mode == appliedLayoutMode && mainBottom == lastMainBottom) return;
        appliedLayoutMode = mode;
        lastMainBottom = mainBottom;

        // 0.1.71：几何按 DisplayProfile 重算；布局不再触发任何旋转。
        seedLayout(mode);
        Emulator3DS.setLayoutLandscape(false);
        // 内容朝向只认 per-ROM 档，这里只把它同步进 DisplayProfile 供导出/自检读取。
        DisplayProfile profile = layoutSpec.profile();
        if (core instanceof Emulator3DS && PerGameOrientation.has(this, Emulator3DS.programId())) {
            profile.rotation = PerGameOrientation.get(this, Emulator3DS.programId());
        } else {
            profile.rotation = 0;
        }
        applyPerGameOrientation();
        AdjustBus.mode = mode;

        // 外部输入刚按下时整层隐藏；无外部输入时恢复。
        refreshKeyVisibility();

        layoutScreens();
        applyKeyOverrides();

        if (!baseHint.isEmpty() && hint != null) {
            String side = mode == DisplayProfile.MODE_B
                    ? (mainBottom ? "（下大上小）" : "（上大下小）") : "";
            hintBase = baseHint + " · " + DisplayProfile.name(mode) + side;
            hint.setText(hintBase);
        }
        updateLayoutBtnText();
    }

    /** 游戏画面里的切换入口：A → B → C 单上 → C 单下 → A；布局不触发旋转 */
    private void cycleLayout() {
        if (layoutSpec == null) return;
        int next = LayoutSpec.modeNext(layoutSpec.mode);
        // 自动切「单上屏」时手动点按钮，先把自动切关掉，否则永远停在自动档
        if (layoutSpec.autoOnRemote && MjpegServer.current() != null
                && MjpegServer.current().clientCount() > 0) {
            layoutSpec.autoOnRemote = false;
        }
        layoutSpec.mode = next;
        layoutSpec.save(this);
        applyLayout(true);
    }

    private void updateLayoutBtnText() {
        if (layoutBtn == null) return;
        layoutBtn.setText("布局调整");
    }

    // ================= 0.1.84 单按钮收纳 =================

    /**
     * 原本「像素缩放 / 布局调整 / 布局模式」三颗按钮常驻左上角，正好压在摇杆上。
     * 现在收成画面中间上部一颗半透明「⚙」：收起态不挡视野、不跟任何按键抢位置，
     * 点一下才展开清单，再点「收起」或按钮本身收回去。
     */
    private void buildQuickMenu() {
        SharedPreferences pref = getSharedPreferences("dp_pref", MODE_PRIVATE);
        unsqueeze = pref.getBoolean("unsqueeze", true);
        debugItems = pref.getBoolean("debugItems", false);
        debugRows.clear();
        debugGroup = null;

        quickBtn = new TextView(this);
        quickBtn.setText("⚙");
        quickBtn.setTextSize(15f);
        quickBtn.setTextColor(Color.parseColor("#EEFFFFFF"));
        quickBtn.setGravity(Gravity.CENTER);
        GradientDrawable gearBg = new GradientDrawable();
        gearBg.setShape(GradientDrawable.OVAL);
        gearBg.setColor(Color.parseColor("#40101318"));
        gearBg.setStroke(dp(1), Color.parseColor("#55FFFFFF"));
        quickBtn.setBackground(gearBg);
        quickBtn.setAlpha(0.35f);
        quickBtn.setOnClickListener(v -> toggleQuickMenu());
        // 【0.1.259】长按 ⚙ 2 秒 = 显示/隐藏调试项（普通玩家不会触发，我们现场排查用）
        quickBtn.setOnLongClickListener(v -> {
            debugItems = !debugItems;
            getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                    .putBoolean("debugItems", debugItems).apply();
            applyDebugRows();
            if (panelLevel != 0) showPanel(panelLevel);
            toast(debugItems ? "调试项已显示（再长按齿轮隐藏）" : "调试项已隐藏");
            return true;
        });
        FrameLayout.LayoutParams gearLp = new FrameLayout.LayoutParams(dp(36), dp(36));
        gearLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        gearLp.topMargin = dp(6);
        root.addView(quickBtn, gearLp);

        quickPanel = new LinearLayout(this);
        quickPanel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable panelBg = new GradientDrawable();
        panelBg.setCornerRadius(dp(12));
        panelBg.setColor(Color.parseColor("#F40E1116"));
        panelBg.setStroke(dp(1), Q_BORDER);
        quickPanel.setBackground(panelBg);
        // 底部留一大截余量：横屏面板本来就不高，最后一个「收起」贴着边缘时
        // 很容易被底部的系统手势区/面板圆角切掉一截。留 32dp 后能滑出安全距离。
        quickPanel.setPadding(dp(8), dp(8), dp(8), dp(32));
        quickPanel.setOnClickListener(v -> { /* 吞掉，点在清单上不关闭 */ });

        // ---- 显示 ----
        quickGroup("显示");
        setQuickText(modeBtn, "◫", "缩放", scaleLabel());
        addQuickRow(modeBtn);

        // 0.1.90：前端滤镜（每屏最后一次采样的算法）
        filterBtn = quickItem("◈", "滤镜", filterName(currentFilter));
        filterBtn.setOnClickListener(v -> {
            int[] cyc = filterCycle();
            int next = cyc[0];
            for (int i = 0; i < cyc.length; i++) {
                if (cyc[i] == currentFilter) {
                    next = cyc[(i + 1) % cyc.length];
                    break;
                }
            }
            setFilter(next);
            setQuickText(filterBtn, "◈", "滤镜", filterName(next));
        });
        addQuickRow(filterBtn);

        // 【0.1.300】Q5 锐利强度滑条：只在「锐利」档露出来（其它档没有可调的东西）。
        // 拖动中只改内存值、松手才落盘，避免一路拖一路写 SharedPreferences。
        sharpRow = new LinearLayout(this);
        sharpRow.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable sBg = new GradientDrawable();
        sBg.setCornerRadius(dp(8));
        sBg.setColor(Q_CARD);
        sBg.setStroke(dp(1), Q_BORDER);
        sharpRow.setBackground(sBg);
        sharpRow.setPadding(dp(10), dp(6), dp(10), dp(2));
        sharpLabel = new TextView(this);
        sharpLabel.setTextSize(12f);
        sharpLabel.setTextColor(Q_TEXT);
        sharpRow.addView(sharpLabel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        sharpSeek = new android.widget.SeekBar(this);
        sharpSeek.setMax(100);
        sharpSeek.setProgress(sharpStrength);
        sharpSeek.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar sb, int val, boolean fromUser) {
                sharpStrength = val;
                refreshSharpLabel();
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar sb) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar sb) {
                getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                        .putInt("sharpStrength", sharpStrength).apply();
                toast("锐利强度 " + sharpStrength + "%");
            }
        });
        sharpRow.addView(sharpSeek, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        addQuickSlider(sharpRow);
        refreshSharpLabel();

        // 0.1.93：色彩档（NDS 淡色 / 3DS 浓艳），与滤镜正交，可以叠着开
        tintBtn = quickItem("◐", "色彩", tintName(currentTint));
        tintBtn.setOnClickListener(v -> {
            int[] cyc = tintCycle();
            int next = cyc[0];
            for (int i = 0; i < cyc.length; i++) {
                if (cyc[i] == currentTint) {
                    next = cyc[(i + 1) % cyc.length];
                    break;
                }
            }
            setTint(next);
            setQuickText(tintBtn, "◐", "色彩", tintName(next));
        });
        addQuickRow(tintBtn);

        // 0.1.134：3DS 内部渲染倍率也放进游戏内面板（主页「视频」分组里那个藏得太深）
        if (core instanceof Emulator3DS) {
            qualityBtn = quickItem("▣", "画质", Emulator3DS.quality() + "x");
            qualityBtn.setOnClickListener(v -> {
                int q = Emulator3DS.quality();
                q = q >= 2 ? 1 : q + 1;
                Emulator3DS.setQuality(q);
                getSharedPreferences("dp_pref", MODE_PRIVATE).edit().putInt("q3ds", q).apply();
                setQuickText(qualityBtn, "▣", "画质", q + "x");
                // 0.1.144+lib26：倍率已支持热切换，不用再重启游戏
                toast("画质 " + q + "x（立即生效）");
                autoQHits = 0;
                autoQFloorNoted = false;
            });
            addQuickRow(qualityBtn);

            // 【0.1.237】渲染后端开关原本放在这里（◈ 渲染 GL/Vulkan）。
            // 【0.1.239】撤掉了：换库必须重启 App，放在游戏内面板会让人以为能热切。
            // 现在入口只在「设置 → 视频 → 渲染后端」（切换后 App 自动重启）。
        }

        // 0.1.113：实时帧率角标开关（【0.1.259】调试项，默认不出清单）
        TextView fpsBtn = quickItem("◷", "帧率角标", fpsOverlayOn ? "显示" : "关闭");
        fpsBtn.setOnClickListener(v -> {
            fpsOverlayOn = !fpsOverlayOn;
            getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                    .putBoolean("fpsOverlay3", fpsOverlayOn).apply();
            setQuickText(fpsBtn, "◷", "帧率角标", fpsOverlayOn ? "显示" : "关闭");
            fpsTextLast = "";
            updateFpsOverlay();
        });
        dbgAdd(fpsBtn);

        // ---- 性能 ----
        // 0.1.111-fix5：当前 so 是回退版，没有加速/金手指/内存/存档符号。
        // 用 toolsSupported() 探测一次，缺符号就把这些入口收起来，避免点了才崩。
        boolean tools = core != null && core.toolsSupported();
        if (tools) {
        quickGroup("速度");
        // 0.1.114：加速档（关 → 2x → 3x → 关）。跳剧情用，不改画质设置。
        turboBtn = quickItem("»", "加速", turboSpeed <= 1 ? "关" : turboSpeed + "x");
        turboBtn.setOnClickListener(v -> {
            // 【0.1.215】3DS 只给到 2x：3DS 的加速是「一次 tick 连推多帧」，
        // 每帧的 GPU 服务开销不会因为合并而消失，3x 在真机上反而慢 3 倍
            int cap = (core instanceof Emulator3DS) ? 2 : 3;
            turboSpeed = turboSpeed >= cap ? 1 : turboSpeed + 1;
            getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                    .putInt(turboKey, turboSpeed)
                    .apply();
            applyTurbo();
        });
        addQuickRow(turboBtn);
        }

        // 重启游戏：NDS 有些游戏（FF3）载入后停在开机画面等按键，重开一次是最省事的兜底；
        // 改过画质/滤镜/内核选项后也需要重载才生效，走这里比退回主页点「重载 ROM」快。
        // 【1.0.1】从「工具」挪进「速度」：它本质是重走一遍载入，跟加速同类，不是工具面板。
        TextView restartBtn = quickItem("↻", "重启游戏", "重新载入 ROM");
        restartBtn.setOnClickListener(v -> restartGame());
        addQuickRow(restartBtn);

        // ---- 工具 ----
        quickGroup("工具");

        // 【0.1.176】触摸坐标尺提到 ⚙ 第一层。上一版放在「布局调整 → 屏幕与按键」里，
        // 等于藏起来了：没人会想到诊断工具在布局页。放到「工具」组，一次点开。
        touchHudBtn = quickItem("✛", "触摸坐标", touchHudOn ? "开" : "关");
        touchHudBtn.setOnClickListener(v -> setTouchHud(!touchHudOn));
        dbgAdd(touchHudBtn);

        if (tools) {
        // 0.1.114：工具三件套（金手指 / 内存 / 即时存档）。都开在对话框里，不占画面。
        TextView cheatBtn = quickItem("✧", "金手指", "");
        cheatBtn.setOnClickListener(v -> {
            toggleQuickMenu();
            ToolPanels.showCheats(this, core);
        });
        addQuickRow(cheatBtn);

        TextView memBtn = quickItem("▦", "内存修改", "");
        memBtn.setOnClickListener(v -> {
            toggleQuickMenu();
            ToolPanels.showMemory(this, core);
        });
        // 0.1.317：原先走 dbgAdd（开发者菜单后才出），等于用户永远找不到。
        // 工具三件套要么都露、要么都藏，统一改成常显。
        addQuickRow(memBtn);

        TextView stateBtn = quickItem("▣", "即时存档", "");
        stateBtn.setOnClickListener(v -> {
            toggleQuickMenu();
            ToolPanels.showStates(this, core);
        });
        addQuickRow(stateBtn);
        }
        // ---- 布局 ----
        quickGroup("布局");
        TextView layoutNext = quickItem("▤", "布局", DisplayProfile.name(
                layoutSpec == null ? DisplayProfile.MODE_POCKET : layoutSpec.mode));
        layoutNext.setOnClickListener(v -> {
            cycleLayout();
            setQuickText(layoutNext, "▤", "布局", DisplayProfile.name(
                    layoutSpec == null ? DisplayProfile.MODE_POCKET : layoutSpec.mode));
        });
        quickLayoutRow = layoutNext;
        addQuickRow(layoutNext);
        setQuickText(layoutBtn, "⊞", "布局调整", "");
        addQuickRow(layoutBtn);
        setQuickText(layoutModeBtn, "✥", "布局模式", "");
        dbgAdd(layoutModeBtn);
        aspectBtn = quickItem("⤢", "画幅", unsqueeze ? "还原 5:3" : "原样");
        aspectBtn.setOnClickListener(v -> {
            unsqueeze = !unsqueeze;
            getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                    .putBoolean("unsqueeze", unsqueeze).apply();
            topView.setUnsqueeze(unsqueeze);
            bottomView.setUnsqueeze(unsqueeze);
            setQuickText(aspectBtn, "⤢", "画幅", unsqueeze ? "还原 5:3" : "原样");
            // 画幅一变就要重排：旧矩形是按另一种画幅算的
            seedLayout(appliedLayoutMode < 0 ? DisplayProfile.MODE_POCKET : appliedLayoutMode);
            layoutScreens();
        });
        addQuickRow(aspectBtn);

        // 【0.1.276】一键归位也放第一层：布局这一组的三颗（布局 / 布局调整 / 画幅）都在眼前，
        // 拖歪了不必再翻进「布局调整 → 屏幕与按键」，点这颗就回出厂默认（带确认框）。
        TextView resetLayoutBtn = quickItem("↺", "恢复初始布局", "按键 + 上下屏回默认");
        resetLayoutBtn.setOnClickListener(v -> confirmResetLayout(0));
        addQuickRow(resetLayoutBtn);

        // 【0.1.259】调试项单独成组，平时整组隐藏（长按 ⚙ 才露出来）
        if (!debugRows.isEmpty()) {
            debugGroup = quickGroup("调试");
            for (TextView v : debugRows) addQuickRow(v);
            applyDebugRows();
        }

        TextView collapse = quickItem("×", "收起", "");
        collapse.setOnClickListener(v -> toggleQuickMenu());
        addQuickRow(collapse);

        // 四组卡片总高超过横屏可见区域，套一个限高 ScrollView，别让「工具/布局」被裁掉。
        quickPanelScroll = new android.widget.ScrollView(this);
        quickPanelScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        // 面板自身有圆角，滚动时内容不要被裁在圆角里；底部余量靠 quickPanel 的 padding 撑开。
        quickPanelScroll.setClipToPadding(false);
        quickPanelScroll.setPadding(0, 0, 0, 0);
        quickPanelScroll.addView(quickPanel, new android.widget.ScrollView.LayoutParams(
                android.widget.ScrollView.LayoutParams.WRAP_CONTENT,
                android.widget.ScrollView.LayoutParams.WRAP_CONTENT));
        // 高度用「顶边到根底部减安全距离」自适应，不用固定值：
        // 面板的顶边由 positionQuickMenu() 按画面顶部动态给（竖屏/双屏不一样），
        // 固定高度在 1080p 横屏上会算出比屏幕还高，于是最后一项「收起」永远滑不出来。
        // MATCH_PARENT + top/bottomMargin 让 FrameLayout 自己扣掉边距，高度永远落在屏内。
        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.MATCH_PARENT);
        panelLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        panelLp.topMargin = dp(46);
        panelLp.bottomMargin = dp(20);
        root.addView(quickPanelScroll, panelLp);
        quickPanelScroll.setVisibility(View.GONE);

        topView.setUnsqueeze(unsqueeze);
        bottomView.setUnsqueeze(unsqueeze);
    }

    /** 调试项先收进列表，等「布局」组铺完再统一挂到「调试」组 */
    private void dbgAdd(TextView v) {
        if (v != null) debugRows.add(v);
    }

    /** 调试组整组显隐（长按 ⚙ 切换后立即生效，不用重开 App） */
    private void applyDebugRows() {
        if (debugGroup != null) {
            debugGroup.setVisibility(debugItems ? View.VISIBLE : View.GONE);
        }
    }

    /** 清单里一行：统一宽度，避免每行长短不一把面板撑成锯齿 */
    /** 新建一个分组：组标题用强调色，下面的按钮挂进这个容器 */
    private LinearLayout quickGroup(String title) {
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Q_ACCENT);
        t.setTextSize(11f);
        t.setPadding(dp(4), dp(8), dp(4), dp(2));
        group.addView(t);
        quickPanel.addView(group, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        quickCurrentGroup = group;
        return group;
    }

    /** 带图标与当前值的按钮：第一行「图标 + 名称」，第二行是状态值 */
    private TextView quickItem(String glyph, String label, String value) {
        TextView v = new TextView(this);
        v.setOnClickListener(null);
        setQuickText(v, glyph, label, value);
        return v;
    }

    /** 统一刷新按钮文字（状态变化时只改这一处，图标和两行样式不丢） */
    private void setQuickText(TextView v, String glyph, String label, String value) {
        if (v == null) return;
        String first = glyph + "   " + label;
        boolean hasValue = value != null && !value.isEmpty();
        String text = hasValue ? first + "\n" + value : first;
        android.text.SpannableString s = new android.text.SpannableString(text);
        int flags = android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE;
        s.setSpan(new android.text.style.AbsoluteSizeSpan(13, true), 0, first.length(), flags);
        s.setSpan(new android.text.style.ForegroundColorSpan(Q_ACCENT), 0, glyph.length(), flags);
        s.setSpan(new android.text.style.ForegroundColorSpan(Q_TEXT),
                glyph.length(), first.length(), flags);
        if (hasValue) {
            s.setSpan(new android.text.style.AbsoluteSizeSpan(10, true),
                    first.length() + 1, text.length(), flags);
            s.setSpan(new android.text.style.ForegroundColorSpan(Q_MUTED),
                    first.length() + 1, text.length(), flags);
        }
        v.setText(s);
    }

    /** 清单里一行：统一宽度和卡片样式，避免长短不一撑成锯齿 */
    /** 【0.1.300】往当前分组里塞一条非 TextView 的整行控件（SeekBar 用），宽度与普通行同为 160dp */
    private void addQuickSlider(android.view.View v) {
        if (v == null || quickCurrentGroup == null) return;
        if (v.getParent() != null) ((android.view.ViewGroup) v.getParent()).removeView(v);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(160),
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(3);
        quickCurrentGroup.addView(v, lp);
    }

    /** 【0.1.300】锐利强度那一行的文案与可见性：只跟「锐利」档显示，切走就收起来 */
    private void refreshSharpLabel() {
        if (topView != null) topView.setSharpStrength(sharpStrength);
        if (bottomView != null) bottomView.setSharpStrength(sharpStrength);
        if (sharpRow != null) {
            sharpRow.setVisibility(currentFilter == ScreenView.FILTER_SHARP
                    ? android.view.View.VISIBLE : android.view.View.GONE);
        }
        if (sharpLabel == null) return;
        String lv;
        if (sharpStrength >= 100) lv = "满 · 纯三次核";
        else if (sharpStrength <= 0) lv = "关 · 纯双线性";
        else if (sharpStrength >= 70) lv = "强";
        else if (sharpStrength >= 35) lv = "中";
        else lv = "弱";
        sharpLabel.setText("锐利强度 " + sharpStrength + "% · " + lv);
    }

    private void addQuickRow(TextView v) {
        if (v == null || quickCurrentGroup == null) return;
        v.setTextSize(12f);
        v.setPadding(dp(10), dp(6), dp(10), dp(6));
        v.setSingleLine(false);
        v.setTextColor(Q_TEXT);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        bg.setColor(Q_CARD);
        bg.setStroke(dp(1), Q_BORDER);
        v.setBackground(bg);
        if (v.getParent() != null) ((android.view.ViewGroup) v.getParent()).removeView(v);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(160),
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(3);
        quickCurrentGroup.addView(v, lp);
    }

    private TextView quickText(String t) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextColor(Color.parseColor("#E6FFFFFF"));
        v.setTextSize(12f);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        bg.setColor(Color.parseColor("#33171C22"));
        bg.setStroke(dp(1), Color.parseColor("#553A4A56"));
        v.setBackground(bg);
        v.setOnClickListener(null);
        return v;
    }

    /**
     * 重启游戏（重新载入当前 ROM）。
     *
     * 不在这里自己 release + load：推流线程正在 stepFrame，手动拆内核很容易让
     * 它拿到已经释放的 native 指针。回到 MainActivity 走它那套
     * 「先断消费者、再放原生对象」的完整流程（releaseEmulator），再由它重新打开游戏画面。
     */
    private void restartGame() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        i.putExtra("dp_restart_rom", true);
        try {
            startActivity(i);
            finish();
        } catch (Throwable e) {
            CrashLog.note("restart-rom", e);
            Toast.makeText(this, "重启失败：" + e, Toast.LENGTH_SHORT).show();
        }
    }

    private void toggleQuickMenu() {
        if (quickPanel == null || quickBtn == null) return;
        quickOpen = !quickOpen;
        if (quickPanelScroll != null) {
            quickPanelScroll.setVisibility(quickOpen ? View.VISIBLE : View.GONE);
        } else if (quickPanel != null) {
            quickPanel.setVisibility(quickOpen ? View.VISIBLE : View.GONE);
        }
        quickBtn.setAlpha(quickOpen ? 1f : 0.35f);
        if (quickOpen) {
            if (quickLayoutRow != null && layoutSpec != null) {
                setQuickText(quickLayoutRow, "▤", "布局", DisplayProfile.name(layoutSpec.mode));
            }
            quickPanel.bringToFront();
            quickBtn.bringToFront();
        }
    }

    /** 缩放档的显示名：铺满 / 像素精确 / 整数倍 */
    private String scaleLabel() {
        if (!pixelPerfect) return "铺满";
        return integerScale ? "整数倍" : "像素精确";
    }

    /** 把当前缩放档推给两屏，并刷新按钮上的第二行 */
    private void applyScaleMode() {
        if (topView != null) {
            topView.setPixelPerfect(pixelPerfect);
            topView.setIntegerScale(integerScale);
        }
        if (bottomView != null) {
            bottomView.setPixelPerfect(pixelPerfect);
            bottomView.setIntegerScale(integerScale);
        }
        setQuickText(modeBtn, "◫", "缩放", scaleLabel());
    }

    /** 「⚙」跟着上屏矩形的顶部居中走：竖条画面时它在画面正上方，双屏时贴在上屏顶上 */
    private void positionQuickMenu() {
        if (quickBtn == null || root == null) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) quickBtn.getLayoutParams();
        int top = dp(6);
        if (topView != null && topView.getWidth() > 0 && topView.getVisibility() == View.VISIBLE) {
            top = Math.max(dp(4), topView.getTop() - dp(2));
        }
        if (lp.topMargin != top) {
            lp.topMargin = top;
            quickBtn.setLayoutParams(lp);
        }
        // 面板现在包在 ScrollView 里：位置要改滚动容器自己的 topMargin。
        // 以前改的是 quickPanel 的 margin —— ScrollView 会把子视图的 margin 当成内容偏移，
        // 结果是内容被整体往下推了 200 多像素却没有把可视高度算进去，最后一项永远露不出来。
        if (quickPanelScroll != null) {
            FrameLayout.LayoutParams slp =
                    (FrameLayout.LayoutParams) quickPanelScroll.getLayoutParams();
            int pt = top + dp(40);
            if (slp.topMargin != pt) {
                slp.topMargin = pt;
                quickPanelScroll.setLayoutParams(slp);
            }
            // 内容不许再带 margin：滚动区顶边已经负责定位，两处都加会白白吃掉可视高度
            if (quickPanel != null) {
                android.view.ViewGroup.LayoutParams clp = quickPanel.getLayoutParams();
                if (clp instanceof android.view.ViewGroup.MarginLayoutParams) {
                    android.view.ViewGroup.MarginLayoutParams mlp =
                            (android.view.ViewGroup.MarginLayoutParams) clp;
                    if (mlp.topMargin != 0 || mlp.bottomMargin != 0) {
                        mlp.topMargin = 0;
                        mlp.bottomMargin = 0;
                        quickPanel.setLayoutParams(mlp);
                    }
                }
            }
        }
    }

    /**
     * 一块屏的双重职责：
     *  1) 正常模式 → 触摸换算（矩阵逆映射，旋转/镜像/缩放一次抵消）；
     *  2) 拖动模式（{@link #dragSid}）→ 拖动这块屏在画布里的位置，松手落盘。
     */
    // ================= 0.1.62 三级调整面板 =================

    private FrameLayout buildAdjustPanel() {
        FrameLayout layer = new FrameLayout(this);
        layer.setBackgroundColor(Color.parseColor("#66000000"));
        layer.setOnClickListener(v -> showPanel(0));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(Color.parseColor("#F2101216"));
        bg.setStroke(dp(1), Color.parseColor("#3AFFFFFF"));
        box.setBackground(bg);
        box.setPadding(dp(10), dp(10), dp(10), dp(10));
        box.setOnClickListener(v -> { /* 吞掉，别点面板把自己关了 */ });

        panelTitle = new TextView(this);
        panelTitle.setTextColor(Color.parseColor("#FF7CFF9B"));
        panelTitle.setTextSize(13f);
        panelTitle.setPadding(dp(2), 0, 0, dp(6));
        box.addView(panelTitle);

        panelBody = new LinearLayout(this);
        panelBody.setOrientation(LinearLayout.VERTICAL);
        box.addView(panelBody);

        // 0.1.111-fix2：二级页（屏参数/镜像/翻转）比一级高得多，原来的做法是
        // 一个居中 WRAP_CONTENT 的盒子，超出屏幕的部分直接被裁掉、点不到。
        // 外面套一层 ScrollView，二级内容再长也能滚到。
        ScrollView sv = new ScrollView(this);
        sv.setClipToPadding(false);
        sv.setPadding(0, dp(6), 0, dp(6));
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        layer.addView(sv, slp);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                dp(258), FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.START | Gravity.TOP;
        lp.setMargins(dp(8), dp(6), 0, dp(6));
        sv.addView(box, lp);
        return layer;
    }

    /** 打开面板：0 关闭 / 1 一级 / 2 屏参数 / 3 按键设置 */
    private void showPanel(int level) {
        panelLevel = level;
        if (level == 0) {
            if (adjustPanel != null) adjustPanel.setVisibility(View.GONE);
            if (dragSid >= 0) setDrag(-1);
            setKeyEdit(false);
            if (panelBody != null) panelBody.clearFocus();
            return;
        }
        if (adjustPanel == null) return;
        adjustPanel.setVisibility(View.VISIBLE);
        panelBody.removeAllViews();
        if (level == 1) buildLevel1();
        else if (level == 2) buildLevel2();
        else if (level == 4) buildLevel4();
        else buildLevel3();
        // 【0.1.255】开面板就把焦点放到第一颗按钮上，手柄/遥控器一进来就有落脚点
        ui.post(() -> {
            View first = firstFocusable(panelBody);
            if (first != null) first.requestFocus();
        });
    }

    private View firstFocusable(android.view.ViewGroup g) {
        if (g == null) return null;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c.getVisibility() != View.VISIBLE) continue;
            if (c.isFocusable()) return c;
            if (c instanceof android.view.ViewGroup) {
                View r = firstFocusable((android.view.ViewGroup) c);
                if (r != null) return r;
            }
        }
        return null;
    }

    /**
     * 一级面板（0.1.135 改版）：只给「场景卡片」。
     * 之前的 A/B/C + 主屏 + 上屏/下屏 + 比例 + 缝± + 按版式重排 + 单上/单下/横排/一大一小
     * 一共二十多个按钮，语义互相覆盖（都在说位置和大小），用户得先分清谁覆盖谁。
     * 现在一级只有：掌机单屏 / 双屏并排 / 一大一小 / 手柄模式 + 两个动作（拖动微调、按键设置），
     * 数值级的东西（比例、缝、逐屏 x/y/宽/高、导出、朝向）全部收进「高级」。
     */
    private void buildLevel1() {
        panelTitle.setText("屏幕与按键");

        LinearLayout row1 = row();
        row1.addView(pbtn("掌机·单屏", !padOnly && appliedLayoutMode == DisplayProfile.MODE_POCKET,
                () -> {
                    // 已经在这个场景里再点一次 = 切换看哪块屏（少开一次二级页）
                    if (!padOnly && appliedLayoutMode == DisplayProfile.MODE_POCKET) {
                        boolean pt = layoutSpec != null && layoutSpec.profile().pocketTop;
                        setPocketTop(!pt);
                    } else {
                        setHostMode(DisplayProfile.MODE_POCKET);
                    }
                }));
        row1.addView(pbtn("双屏·并排", !padOnly && appliedLayoutMode == DisplayProfile.MODE_A,
                () -> setHostMode(DisplayProfile.MODE_A)));
        panelBody.addView(row1);

        LinearLayout row2 = row();
        row2.addView(pbtn("一大一小", !padOnly && appliedLayoutMode == DisplayProfile.MODE_B,
                () -> setHostMode(DisplayProfile.MODE_B)));
        row2.addView(pbtn("手柄模式 " + (padOnly ? "开" : "关"), padOnly, () -> enterPadMode()));
        panelBody.addView(row2);

        // 【0.1.205】手柄模式下的布局档位：FC/NES 默认简易，NDS/3DS 默认标准，
        // 点一下立刻重建按键层（不重启、不打断游戏）。没开手柄模式就不显示这一行，
        // 免得出现「没开手柄却选了布局」的无效状态。
        if (padOnly) {
            LinearLayout rowPadPreset = row();
            rowPadPreset.addView(pbtn("布局：标准", !padSimple,
                    () -> setPadPreset(PadPreset.STANDARD)));
            rowPadPreset.addView(pbtn("布局：简易", padSimple,
                    () -> setPadPreset(PadPreset.SIMPLE)));
            panelBody.addView(rowPadPreset);
        }

        // 掌机模式下要能指定看哪块屏：NDS 很多游戏菜单在下屏，3DS 不少游戏主画面在上屏
        if (!padOnly && appliedLayoutMode == DisplayProfile.MODE_POCKET) {
            boolean pt = layoutSpec != null && layoutSpec.profile().pocketTop;
            LinearLayout rowP = row();
            rowP.addView(pbtn("看上屏", pt, () -> setPocketTop(true)));
            rowP.addView(pbtn("看下屏", !pt, () -> setPocketTop(false)));
            panelBody.addView(rowP);
        }

        panelBody.addView(gap());
        LinearLayout row3 = row();
        row3.addView(pbtn(layoutMode ? "拖动微调 开" : "拖动微调", layoutMode, () -> toggleLayoutMode()));
        row3.addView(pbtn("按键设置", false, () -> showPanel(3)));
        // 【0.1.276】一键归位：拖歪/拖丢之后不用再翻两级面板找「位置复位」，
        // 就在摆位置的这一行点一下，确认后按键与上下屏框一起回出厂默认。
        row3.addView(pbtn("归位", false, () -> confirmResetLayout(1)));
        panelBody.addView(row3);

        // 【0.1.174】触摸坐标显示：NDS 起名/菜单点不准时，用它一次定位是「映射偏了」还是「游戏没响应」。
        // 打开后每次触摸都会在左下角显示归一化坐标和 256×192 / 400×240 的像素坐标。
        // 【0.1.259】调试项：只有长按 ⚙ 打开调试后才出现（⚙ 工具组里还有一份，别重复露两次）。
        if (debugItems) {
            LinearLayout rowT = row();
            rowT.addView(pbtn(touchHudOn ? "触摸坐标 开" : "触摸坐标", touchHudOn, () -> {
                setTouchHud(!touchHudOn);
                showPanel(1);
            }));
            panelBody.addView(rowT);
        }

        LinearLayout row4 = row();
        row4.addView(pbtn("高级（尺寸/朝向/导出）", false, () -> showPanel(4)));
        row4.addView(pbtn("关闭", false, () -> showPanel(0)));
        panelBody.addView(row4);

        TextView tip = new TextView(this);
        tip.setTextColor(Color.parseColor("#99FFFFFF"));
        tip.setTextSize(10f);
        tip.setPadding(dp(2), dp(6), 0, 0);
        tip.setText("选一个场景就能玩；要精调就开「拖动微调」→ 长按屏幕或按键直接拖。\n"
                + "比例/缝/逐屏坐标/导出这些不常用的在「高级」里。");
        panelBody.addView(tip);
    }

    /** 高级：低频但必要的能力都在这里，不再占一级页面 */
    private void buildLevel4() {
        panelTitle.setText("高级 · 尺寸与朝向");

        // B 模式主副大小一键互换；只改大小归属，不改画幅、不触发旋转。
        LinearLayout rowMain = row();
        String mainLabel = layoutSpec != null && layoutSpec.mainBottom
                ? "主屏：下（B2 下大）" : "主屏：上（B1 上大）";
        rowMain.addView(pbtn(mainLabel, appliedLayoutMode == DisplayProfile.MODE_B,
                () -> toggleMainSide()));
        panelBody.addView(rowMain);

        panelBody.addView(gap());
        // 画布参数（上游同构）：aspect_ratio / screen_gap / upright
        LinearLayout row3 = row();
        row3.addView(pbtn("比例 " + AdjustBus.aspectName(AdjustBus.aspect), true, () -> {
            AdjustBus.nextAspect();
            layoutScreens();
            showPanel(4);
        }));
        row3.addView(pbtn("缝 −", false, () -> {
            AdjustBus.setGap(AdjustBus.gap - 5);
            layoutScreens();
            showPanel(4);
        }));
        row3.addView(pbtn(AdjustBus.gap + "", true, () -> {
        }));
        row3.addView(pbtn("缝 +", false, () -> {
            AdjustBus.setGap(AdjustBus.gap + 5);
            layoutScreens();
            showPanel(4);
        }));
        panelBody.addView(row3);

        LinearLayout row3b = row();
        row3b.addView(pbtn("按版式重排", false, () -> {
            seedLayout(appliedLayoutMode < 0 ? DisplayProfile.MODE_A : appliedLayoutMode);
            layoutScreens();
            showPanel(4);
        }));
        panelBody.addView(row3b);

        panelBody.addView(gap());
        LinearLayout row3c = row();
        row3c.addView(pbtn("上屏", false, () -> {
            panelSid = AdjustBus.TOP;
            showPanel(2);
        }));
        row3c.addView(pbtn("下屏", false, () -> {
            panelSid = AdjustBus.BOTTOM;
            showPanel(2);
        }));
        panelBody.addView(row3c);

        // 0.1.135：单屏只显一块（给副屏/竖排游戏用），一级不再出现，收到这里
        LinearLayout rowOnly = row();
        rowOnly.addView(pbtn("只显上屏", !padOnly && appliedLayoutMode == DisplayProfile.MODE_C_TOP,
                () -> setHostMode(DisplayProfile.MODE_C_TOP)));
        rowOnly.addView(pbtn("只显下屏", !padOnly && appliedLayoutMode == DisplayProfile.MODE_C_BOTTOM,
                () -> setHostMode(DisplayProfile.MODE_C_BOTTOM)));
        panelBody.addView(rowOnly);

        // 0.1.111-fix3：上下颠倒在像素层统一修正，主机和副屏一起翻，
        // 这里只留一颗总开关；单屏微调不再暴露，避免两处叠加翻两次。
        LinearLayout rowFlip = row();
        rowFlip.addView(pbtn("画面翻转（含副屏） " + (EmulatorCore.frameFlipV() ? "开" : "关"),
                EmulatorCore.frameFlipV(), () -> {
                    boolean v = !EmulatorCore.frameFlipV();
                    EmulatorCore.setFrameFlipV(v);
                    getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                            .putBoolean("ndsflipv", v).apply();
                    toast(v ? "画面翻转：开（主机+副屏）" : "画面翻转：关（主机+副屏）");
                    layoutScreens();
                    showPanel(4);
                }));
        panelBody.addView(rowFlip);

        LinearLayout row5 = row();
        row5.addView(pbtn("导出布局参数", false, () -> exportLayout()));
        row5.addView(pbtn("导出按键布局", false, () -> exportKeys()));
        panelBody.addView(row5);

        // 0.1.68：每颗 ROM 各自的朝向。默认不转(横屏)，竖排游戏在这里拨一档即被记住。
        LinearLayout rowOrient = row();
        String pid = core instanceof Emulator3DS ? Emulator3DS.programId() : null;
        int cur = PerGameOrientation.has(this, pid)
                ? PerGameOrientation.get(this, pid) : Emulator3DS.screenRotate();
        rowOrient.addView(pbtn("本游戏朝向：" + PerGameOrientation.label(cur), false,
                () -> cyclePerGameOrientation()));
        panelBody.addView(rowOrient);

        // 【0.1.153】退出时自动存一份即时存档、下次进入自动接上；个别游戏存不出来时
        // 会转成「进度将丢失，确定 / 取消」的确认框。这里给一个总开关。
        LinearLayout rowResume = row();
        boolean autoResume = getSharedPreferences("dp", MODE_PRIVATE)
                .getBoolean("auto_resume", true);
        rowResume.addView(pbtn("退出自动存档续玩：" + (autoResume ? "开" : "关"), autoResume,
                () -> {
                    boolean now = !getSharedPreferences("dp", MODE_PRIVATE)
                            .getBoolean("auto_resume", true);
                    getSharedPreferences("dp", MODE_PRIVATE).edit()
                            .putBoolean("auto_resume", now).apply();
                    Toast.makeText(this, now
                                    ? "关闭时会自动存档，下次进入从上次退出处继续"
                                    : "已关闭：退出即彻底中断，下次从游戏开头开始",
                            Toast.LENGTH_LONG).show();
                    showPanel(4);
                }));
        panelBody.addView(rowResume);

        // 0.1.111-fix4：游戏内直接重载 / 退出，不必先退回主页
        LinearLayout rowGame = row();
        rowGame.addView(pbtn("重载 ROM", false, () -> {
            Intent i = new Intent(this, MainActivity.class);
            i.putExtra("dp_reload_rom", true);
            i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
            finish();
        }));
        rowGame.addView(pbtn("关闭游戏", false, () -> requestCloseGame()));
        panelBody.addView(rowGame);

        LinearLayout row6 = row();
        row6.addView(pbtn("全部复位", false, () -> {
            AdjustBus.resetAll();
            layoutScreens();
            applyKeyOverrides();
            showPanel(4);
        }));
        row6.addView(pbtn("关闭", false, () -> showPanel(0)));
        panelBody.addView(row6);

        TextView tip = new TextView(this);
        tip.setTextColor(Color.parseColor("#99FFFFFF"));
        tip.setTextSize(10f);
        tip.setPadding(dp(2), dp(6), 0, 0);
        tip.setText("上屏/下屏 → 进二级，微调 x/y/宽/高（横屏画布 1600×720）\n"
                + "布局模式开着时，长按屏幕或按键就能拖；布局不触发旋转");
        panelBody.addView(tip);
    }

    /**
     * 【0.1.153】✕ / 「关闭游戏」：交回主页做「自动存档 → 彻底中断内核 → 回主页」。
     * 页面先退掉，主页那边存不上会弹确认框；用户点「取消」时主页会重新拉起这个页面。
     */
    private void requestCloseGame() {
        // 【1.0.8】点 ✕ 的第一现场就打标记：接下来这一拍 stepFrame 会被停帧/存档/拆内核
        // 打断 2 秒左右，别让它进 emu-slow 现场记录（真机 logcat 里被误读过）。
        MjpegServer s = MjpegServer.current();
        if (s != null) s.markCoreReleasing();
        Intent i = new Intent(this, MainActivity.class);
        i.putExtra("dp_close_core", true);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
        finish();
    }

    /** 0.1.68：循环切换「当前 ROM 的朝向」，即时生效并按 title id 记住。 */
    private void cyclePerGameOrientation() {
        if (!(core instanceof Emulator3DS)) {
            toast("仅 3DS 游戏支持按游戏朝向");
            return;
        }
        String pid = Emulator3DS.programId();
        int cur = PerGameOrientation.has(this, pid)
                ? PerGameOrientation.get(this, pid) : 0;
        // 0 不转 → 2 逆时针 → 1 顺时针 → 回 0（竖排游戏一般 1/2 二选一即可正）
        int next = (cur == 0) ? 2 : (cur == 2 ? 1 : 0);
        PerGameOrientation.set(this, pid, next);
        Emulator3DS.setScreenRotate(next);
        toast("本游戏朝向：" + PerGameOrientation.label(next) + "（已记住）");
        showPanel(panelLevel == 4 ? 4 : 1); // 重建面板刷新文案（showPanel 会先 removeAllViews）
    }

    private void buildLevel2() {
        String n = panelSid == AdjustBus.TOP ? "上屏" : "下屏";
        panelTitle.setText(n + " · 上游 custom_ 参数");
        int sid = panelSid;

        // x / y
        panelBody.addView(stepRow("x", AdjustBus.rx[sid], 10,
                v -> AdjustBus.setX(sid, v)));
        panelBody.addView(stepRow("y", AdjustBus.ry[sid], 10,
                v -> AdjustBus.setY(sid, v)));
        // 0.1.71：宽/高按自然语义显示，不再沿用 0.1.65 的「高写进 width」交换叫法。
        panelBody.addView(stepRow("宽", AdjustBus.rw[sid], 20,
                v -> AdjustBus.setW(sid, v)));
        panelBody.addView(stepRow("高", AdjustBus.rh[sid], 20,
                v -> AdjustBus.setH(sid, v)));

        LinearLayout fixRow = row();
        fixRow.addView(pbtn("按内容比例", false, () -> {
            // 保持宽度不动，把高度改成内容真实比例 → 一键消掉拉伸
            ScreenView v = sid == AdjustBus.TOP ? topView : bottomView;
            float ar = v == null ? 1f : v.displayAspect();
            if (ar > 0) AdjustBus.setH(sid, Math.round(AdjustBus.rw[sid] / ar));
            layoutScreens();
            showPanel(2);
        }));
        fixRow.addView(pbtn("缩放 2×", false, () -> {
            AdjustBus.setW(sid, AdjustBus.rw[sid] * 2);
            AdjustBus.setH(sid, AdjustBus.rh[sid] * 2);
            layoutScreens();
            showPanel(2);
        }));
        fixRow.addView(pbtn("缩放 ½", false, () -> {
            AdjustBus.setW(sid, AdjustBus.rw[sid] / 2);
            AdjustBus.setH(sid, AdjustBus.rh[sid] / 2);
            layoutScreens();
            showPanel(2);
        }));
        panelBody.addView(fixRow);

        LinearLayout rotRow = row();
        for (int deg : new int[]{0, 90, 180, 270}) {
            rotRow.addView(pbtn(deg + "°", AdjustBus.rot[sid] == deg, () -> {
                AdjustBus.setRot(sid, deg);
                layoutScreens();
                showPanel(2);
            }));
        }
        panelBody.addView(rotRow);

        LinearLayout flipRow = row();
        flipRow.addView(pbtn("镜像 开", AdjustBus.flip[sid], () -> {
            AdjustBus.setFlip(sid, true);
            layoutScreens();
            showPanel(2);
        }));
        flipRow.addView(pbtn("镜像 关", !AdjustBus.flip[sid], () -> {
            AdjustBus.setFlip(sid, false);
            layoutScreens();
            showPanel(2);
        }));
        flipRow.addView(pbtn("本屏复位", false, () -> {
            AdjustBus.resetScreen(sid);
            layoutScreens();
            showPanel(2);
        }));
        panelBody.addView(flipRow);

        TextView tip = new TextView(this);
        tip.setTextColor(Color.parseColor("#99FFFFFF"));
        tip.setTextSize(10f);
        tip.setPadding(dp(2), dp(6), 0, 0);
        tip.setText("宽=rw / 高=rh，与导出 JSON 的 custom_*_width/height 一一对应（下屏同理）。\n"
                + "横屏画布 1600×720；布局不触发旋转，朝向只认「本游戏朝向」。\n"
                + "想直接拖：退出面板 → 打开「布局模式」→ 长按画面拖动。");
        panelBody.addView(tip);

        panelBody.addView(gap());
        panelBody.addView(row(pbtn("返回", false, () -> showPanel(1))));
    }

    /** 一行参数：名称 −/当前值/+，step 为逻辑像素 */
    private LinearLayout stepRow(String label, int value, int step, IntOp apply) {
        LinearLayout r = row();
        r.addView(pbtn(label + " −", false, () -> {
            apply.run(value - step);
            layoutScreens();
            showPanel(2);
        }));
        r.addView(pbtn(label + " " + value, true, () -> {
        }));
        r.addView(pbtn(label + " +", false, () -> {
            apply.run(value + step);
            layoutScreens();
            showPanel(2);
        }));
        return r;
    }

    /** 面板参数按钮用的最简单回调（不用 java.util.function，避免旧机型 desugar 差异） */
    private interface IntOp {
        void run(int v);
    }

    private void buildLevel3() {
        panelTitle.setText("按键设置");
        setKeyEdit(true);

        // 旋转是「全部按键一起转」（0.1.63 用户口径）：单键只调位置，不单独调方向。
        // 0.1.135：原来「−90 / 当前值 / +90 / 全部归零」四个按钮合成一个循环按钮。
        float[] first = keyPad.keys().isEmpty() ? new float[]{0f, 0f, 0f}
                : AdjustBus.key((String) keyPad.keys().get(0)[0]);
        int curDeg = Math.round(first[2]);
        LinearLayout r1 = row();
        r1.addView(pbtn("整体旋转 " + curDeg + "°", curDeg != 0, () -> {
            int next = (curDeg + 90) % 360;
            rotateAllKeys(next - curDeg);
            showPanel(3);
        }));
        boolean marksOn = dirLabels != null && dirLabels.getVisibility() == View.VISIBLE;
        r1.addView(pbtn("方向标记 " + (marksOn ? "开" : "关"), marksOn, () -> {
            if (dirLabels != null) {
                dirLabels.setVisibility(marksOn ? View.GONE : View.VISIBLE);
                dirLabels.invalidate();
            }
            showPanel(3);
        }));
        panelBody.addView(r1);

        // 0.1.72：虚拟键显隐策略 + 物理键录制入口
        LinearLayout r2 = row();
        String visLabel = "虚拟键：" + ("auto".equals(keysMode) ? "自动"
                : ("always".equals(keysMode) ? "常显" : "常隐"));
        r2.addView(pbtn(visLabel, false, () -> {
            keysMode = "auto".equals(keysMode) ? "always"
                    : ("always".equals(keysMode) ? "hidden" : "auto");
            getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                    .putString("keysMode", keysMode).apply();
            externalInputActive = false;
            refreshKeyVisibility();
            showPanel(3);
        }));
        r2.addView(pbtn("按键映射", false, () ->
                startActivity(new Intent(this, InputMappingActivity.class))));
        panelBody.addView(r2);

        // 位置复位 / 导出：低频，放最后一行
        // 【0.1.276】原来这颗「位置复位」只清按键（`AdjustBus.resetKeys()`），
        // 屏幕框拖歪了还是得回上一级按「全部复位」。现在并成一颗「归位」，
        // 语义 = 按键 + 上下屏框全复位，且加确认框，避免误点一次清光。
        LinearLayout r3 = row();
        r3.addView(pbtn("归位（按键+屏）", false, () -> confirmResetLayout(3)));
        r3.addView(pbtn("导出按键布局", false, () -> exportKeys()));
        panelBody.addView(r3);

        TextView tip = new TextView(this);
        tip.setTextColor(Color.parseColor("#99FFFFFF"));
        tip.setTextSize(10f);
        tip.setPadding(dp(2), dp(6), 0, 0);
        tip.setText("按键半透明压画面；接手柄/键盘后自动隐藏，停手 3 秒恢复。\n"
                + "开「拖动微调」后长按任意按键即可拖位置；「按键映射」里可为键盘/手柄录制绑定。");
        panelBody.addView(tip);

        panelBody.addView(gap());
        panelBody.addView(row(pbtn("返回", false, () -> showPanel(1))));
    }

    /** 全部按键一起转：把每个键的旋转增量统一加 deg（0.1.63 用户要求「整组旋转」） */
    private void rotateAllKeys(int deg) {
        keyPad.rotateAll(deg);
        if (dirLabels != null) dirLabels.invalidate();
    }

    /**
     * 【0.1.276】一键归位：虚拟按键的位置/旋转 + 上下屏矩形/比例/朝向，一起恢复出厂默认。
     *
     * 为什么加这一颗：开着「拖动微调」时很容易把某颗键拖出画面或压住另一颗，
     * 原来只能进两级面板找「位置复位」，而那颗只清按键、不动屏幕框；
     * 屏框被拖歪时又得再上一层点「全部复位」，而且两颗都不带确认，误点就清空。
     * 现在布局面板与按键设置面板各一颗，走同一个确认框，确认后当场重排并写盘
     * （`AdjustBus.save`），重启/换 ROM 回来仍是默认。
     *
     * @param backTo 归位后回到哪一级面板：布局=1，按键设置=3
     */
    private void confirmResetLayout(int backTo) {
        new android.app.AlertDialog.Builder(this)
                .setTitle("恢复初始布局")
                .setMessage("把按键位置/旋转和上下屏框都恢复出厂默认？\n"
                        + "当前调好的差异会丢失；游戏存档与进度不受影响。")
                .setNegativeButton("取消", null)
                .setPositiveButton("恢复", (d, w) -> {
                    AdjustBus.resetAll();
                    layoutScreens();
                    applyKeyOverrides();
                    AdjustBus.save(this);
                    toast("已恢复初始布局");
                    showPanel(backTo);
                })
                .show();
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        return r;
    }

    private LinearLayout row(View v) {
        LinearLayout r = row();
        r.addView(v);
        return r;
    }

    private View gap() {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(8)));
        return v;
    }

    private TextView pbtn(String text, boolean on, Runnable r) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(11f);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        bg.setColor(Color.parseColor(on ? "#337CFF9B" : "#33FFFFFF"));
        bg.setStroke(dp(1), Color.parseColor(on ? "#7CFF9B" : "#40FFFFFF"));
        // 【0.1.255】面板也要能用手柄/遥控器走：焦点态给一圈亮黄，不然看不出选中了哪颗
        GradientDrawable bgFocus = new GradientDrawable();
        bgFocus.setCornerRadius(dp(8));
        bgFocus.setColor(Color.parseColor("#4DF0C060"));
        bgFocus.setStroke(dp(2), Color.parseColor("#F0C060"));
        android.graphics.drawable.StateListDrawable sld = new android.graphics.drawable.StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_focused}, bgFocus);
        sld.addState(new int[]{android.R.attr.state_pressed}, bgFocus);
        sld.addState(new int[]{}, bg);
        b.setBackground(sld);
        b.setTextColor(Color.parseColor(on ? "#FF7CFF9B" : "#E6FFFFFF"));
        b.setFocusable(true);
        b.setFocusableInTouchMode(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> r.run());
        return b;
    }

    /** 面板里切布局：和旧的循环按钮同一条路径，接副屏时先关自动切 */
    private void setLayoutMode(int mode) {
        if (layoutSpec == null) return;
        padOnly = false;
        if (layoutSpec.autoOnRemote && MjpegServer.current() != null
                && MjpegServer.current().clientCount() > 0) {
            layoutSpec.autoOnRemote = false;
        }
        layoutSpec.mode = mode;
        layoutSpec.save(this);
        applyLayout(true);
        showPanel(panelLevel == 4 ? 4 : 1);
    }

    /** 0.1.111-fix4：选择主机显示模式（单上/单下/并排/一大一小），顺手退出手柄模式。 */
    private void setHostMode(int mode) {
        padOnly = false;
        setLayoutMode(mode);
    }

    /** 0.1.135：掌机模式指定看哪块屏（NDS 菜单多在下屏，3DS 主画面多在上屏） */
    private void setPocketTop(boolean top) {
        if (layoutSpec == null) return;
        layoutSpec.profile().pocketTop = top;
        layoutSpec.mode = DisplayProfile.MODE_POCKET;
        layoutSpec.save(this);
        padOnly = false;
        applyLayout(true);
        showPanel(panelLevel == 4 ? 4 : 1);
    }

    /** 0.1.111-fix4：手柄模式——主机不画屏，两块屏交给副屏，主机只留按键。 */
    private void enterPadMode() {
        padOnly = !padOnly;
        if (padOnly) {
            RemoteProfile.get().setFromHost(() -> {
                RemoteProfile p = RemoteProfile.get();
                p.sid = RemoteProfile.SID_BOTH;
                p.layout = DisplayProfile.MODE_A;
                p.mainBottom = false;
            });
        }
        layoutScreens();
        showPanel(1);
        toast(padOnly ? "手柄模式：两块屏已投副屏，主机只留按键" : "已退出手柄模式");
    }

    // ---- 【0.1.205】手柄交付的两档布局 ----

    /** 当前内核的档位 key（与 PadPreset.defaultFor 对应）：FC/NES 简易，其余标准 */
    private String padSysKey() {
        if (core instanceof NesCore) return "nes";
        if (core instanceof GbaCore) return "gba";      // 0.1.230：与 SFC 分开记档，按键布局各自独立
        if (core instanceof SnesCore) return "snes";
        if (core instanceof Emulator3DS) return "3ds";
        return "nds";
    }

    /** 切档：落盘 + 立刻重建按键层（不重启 Activity，也不动画面） */
    private void setPadPreset(int v) {
        PadPreset.set(this, padSysKey(), v);
        padSimple = v == PadPreset.SIMPLE;
        rebuildKeys();
        toast("按键布局：" + PadPreset.label(v)
                + (padSimple ? "（十字 + A/B + Select/Start）" : "（十字 + L/R + ABXY）"));
        showPanel(1);
    }

    private void rebuildKeys() {
        if (keyLayer == null) return;
        android.view.ViewParent p = keyLayer.getParent();
        if (!(p instanceof ViewGroup)) return;
        ViewGroup parent = (ViewGroup) p;
        int idx = parent.indexOfChild(keyLayer);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) keyLayer.getLayoutParams();
        parent.removeView(keyLayer);
        sticks.clear();
        keyPad = new KeyPadLayout(this, this::toast);
        keyLayer = buildLandscapeKeys();
        if (idx >= 0) parent.addView(keyLayer, idx, lp);
        else parent.addView(keyLayer, lp);
        keyPad.apply();
        layoutScreens();
    }

    /** B 模式主副大小互换：只改「哪块屏大」，不改画幅、不触发旋转。 */
    private void toggleMainSide() {
        if (layoutSpec == null) return;
        layoutSpec.mainBottom = !layoutSpec.mainBottom;
        layoutSpec.mode = DisplayProfile.MODE_B;
        layoutSpec.save(this);
        applyLayout(true);
        showPanel(panelLevel == 4 ? 4 : 1);
        toast(layoutSpec.mainBottom ? "B2：下屏大、上屏小" : "B1：上屏大、下屏小");
    }

    /** 长按判定阈值（毫秒）：布局模式里要按住一会儿才开始拖，避免误拖 */
    private static final long LONG_PRESS_MS = 420;
    private long downAtMs;
    private float downRawX, downRawY;

    /**
     * 布局模式开关（0.1.63）：单独一个按钮，不藏在面板里。
     * 开着时：屏幕与按键都能「长按后拖动」，短按不生效、也不往游戏里传触摸。
     */
    private void toggleLayoutMode() {
        layoutMode = !layoutMode;
        if (keyPad != null) keyPad.setMode(layoutMode);
        if (layoutModeBtn != null) {
            layoutModeBtn.setText(layoutMode ? "布局模式 ON" : "布局模式");
            layoutModeBtn.setTextColor(Color.parseColor(layoutMode ? "#FF7CFF9B" : "#CCFFFFFF"));
        }
        // 布局模式下顺带显示方向标记，拖十字/摇杆时能对着画面核对
        if (dirLabels != null) {
            dirLabels.setVisibility(layoutMode ? View.VISIBLE : View.GONE);
            dirLabels.invalidate();
        }
        if (topView != null) topView.setHighlight(layoutMode);
        if (bottomView != null) bottomView.setHighlight(layoutMode);
        if (!layoutMode) {
            dragKey = null;
            setDrag(-1);
        } else {
            showPanel(0);   // 面板挡住画面没法拖，进来先收起
        }
        toast(layoutMode ? "布局模式：长按屏幕或按键后可拖动" : "布局模式已关闭");
    }

    private void toast(String msg) {
        try {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 0.1.67：统一走 ACTION_CREATE_DOCUMENT 弹系统保存对话框，用户选「下载」等能找到的目录。
     * 旧实现直接写 Android/data/io.dualpane.app/files/，Android 11+ 文件管理器进不去，
     * 导致「导出成功但找不到文件」。这里和 MainActivity.exportText() 保持同一套机制。
     */
    private void saveJsonToUser(String fileName, String json, String label) {
        pendingExportText = json;
        pendingExportLabel = label;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, fileName);
        try {
            startActivityForResult(intent, REQ_EXPORT_JSON);
        } catch (Throwable t) {
            pendingExportText = null;
            toast("打不开保存对话框：" + t);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_EXPORT_JSON) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            pendingExportText = null;
            return;
        }
        Uri uri = data.getData();
        String text = pendingExportText;
        String label = pendingExportLabel;
        pendingExportText = null;
        if (text == null) return;
        try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
            out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            toast("已保存" + label + "：可在「下载」里找到并发回");
        } catch (Exception e) {
            toast("保存失败：" + e.getMessage());
        }
    }

    /**
     * 导出布局参数（0.1.63）：把内存里这套矩形落成 JSON，字段名对齐上游 custom_*。
     * 0.1.67 起改走系统保存对话框，不再写死 Android/data。
     */
    private void exportLayout() {
        try {
            AdjustBus.save(this);
            int W = root == null ? 0 : root.getWidth();
            int H = root == null ? 0 : root.getHeight();
            StringBuilder sb = new StringBuilder();
            sb.append("{\n");
            sb.append("  \"version\": \"").append(appVersion()).append("\",\n");
            sb.append("  \"viewport\": {\"w\": ").append(W).append(", \"h\": ").append(H).append("},\n");
            sb.append("  \"layout\": \"").append(layoutKey(appliedLayoutMode)).append("\",\n");
            DisplayProfile dp = layoutSpec == null ? new DisplayProfile() : layoutSpec.profile();
            sb.append("  \"display_profile\": {")
                    .append("\"layout\": \"").append(DisplayProfile.name(appliedLayoutMode < 0 ? dp.layout : appliedLayoutMode))
                    .append("\", \"main_bottom\": ").append(dp.mainBottom)
                    .append(", \"rotation\": ").append(dp.rotation)
                    .append(", \"portrait_slot\": ").append(dp.portraitSlot)
                    .append("},\n");
            sb.append("  \"canvas\": {")
                    .append("\"logic_w\": ").append(AdjustBus.LOGIC_W)
                    .append(", \"logic_h\": ").append(AdjustBus.LOGIC_H)
                    .append(", \"upright\": ").append(AdjustBus.upright)
                    .append(", \"aspect_ratio\": \"").append(AdjustBus.aspectName(AdjustBus.aspect))
                    .append("\", \"screen_gap\": ").append(AdjustBus.gap)
                    .append(", \"scale_x\": ").append(round2(logicSx))
                    .append(", \"scale_y\": ").append(round2(logicSy))
                    .append(", \"origin_x\": ").append(round2(logicOx))
                    .append(", \"origin_y\": ").append(round2(logicOy))
                    .append("},\n");
            // 上游同名参数（CustomFrameLayout 就是读这 8 个数）
            sb.append("  \"custom_top_x\": ").append(AdjustBus.rx[AdjustBus.TOP])
                    .append(", \"custom_top_y\": ").append(AdjustBus.ry[AdjustBus.TOP])
                    .append(", \"custom_top_width\": ").append(AdjustBus.rw[AdjustBus.TOP])
                    .append(", \"custom_top_height\": ").append(AdjustBus.rh[AdjustBus.TOP]).append(",\n");
            sb.append("  \"custom_bottom_x\": ").append(AdjustBus.rx[AdjustBus.BOTTOM])
                    .append(", \"custom_bottom_y\": ").append(AdjustBus.ry[AdjustBus.BOTTOM])
                    .append(", \"custom_bottom_width\": ").append(AdjustBus.rw[AdjustBus.BOTTOM])
                    .append(", \"custom_bottom_height\": ").append(AdjustBus.rh[AdjustBus.BOTTOM]).append(",\n");

            sb.append("  \"screens\": [\n");
            sb.append(screenJson(AdjustBus.TOP, topView));
            sb.append(",\n");
            sb.append(screenJson(AdjustBus.BOTTOM, bottomView));
            sb.append("\n  ],\n");

            sb.append("  \"keys\": [\n");
            for (int i = 0; i < keyPad.keys().size(); i++) {
                Object[] e = keyPad.keys().get(i);
                float[] kk = AdjustBus.key((String) e[0]);
                sb.append("    {\"name\": \"").append(e[0]).append("\", \"dx_dp\": ").append(round2(kk[0]))
                        .append(", \"dy_dp\": ").append(round2(kk[1]))
                        .append(", \"rot\": ").append(round2(kk[2])).append('}')
                        .append(i == keyPad.keys().size() - 1 ? "\n" : ",\n");
            }
            sb.append("  ]\n}\n");

            // 一个文件一套布局：A/B/C 各存各的，互不覆盖
            saveJsonToUser("layout-export-" + layoutKey(appliedLayoutMode) + ".json",
                    sb.toString(), "布局参数");
        } catch (Throwable t) {
            toast("导出失败：" + t);
        }
    }

    private String screenJson(int sid, ScreenView v) {
        Bitmap b = v == null ? null : v.bitmap();
        StringBuilder sb = new StringBuilder();
        sb.append("    {\"sid\": \"").append(sid == AdjustBus.TOP ? "top" : "bot")
                .append("\", \"src_w\": ").append(b == null ? 0 : b.getWidth())
                .append(", \"src_h\": ").append(b == null ? 0 : b.getHeight())
                .append(", \"display_aspect\": ").append(v == null ? 0 : round2(v.displayAspect()))
                .append(", \"rot\": ").append(AdjustBus.rot[sid])
                .append(", \"flip\": ").append(AdjustBus.flip[sid]);
        if (v != null) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
            if (lp != null) {
                sb.append(", \"box_px\": [").append(lp.leftMargin).append(", ").append(lp.topMargin)
                        .append(", ").append(lp.width).append(", ").append(lp.height).append(']');
                sb.append(", \"box_aspect\": ").append(lp.height == 0 ? 0
                        : round2((float) lp.width / lp.height));
            }
        }
        sb.append(", \"visible\": ").append(v != null && v.getVisibility() == View.VISIBLE);
        sb.append('}');
        return sb.toString();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /** 布局名当文件名用：A/B/C 模式各自独立 */
    private static String layoutKey(int mode) {
        return DisplayProfile.key(mode);
    }

    private String appVersion() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v == null ? "unknown" : v;
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /**
     * 导出按键布局（0.1.63）：一套按键，一个文件。
     * 每组按键的位置（dx/dy dp）、旋转增量、基础旋转、实际尺寸都写清楚，
     * 后面直接拿这份数据做「初始按键设定」。
     */
    private void exportKeys() {
        try {
            AdjustBus.save(this);
            StringBuilder sb = new StringBuilder();
            sb.append("{\n");
            sb.append("  \"version\": \"").append(appVersion()).append("\",\n");
            sb.append("  \"layout\": \"").append(layoutKey(appliedLayoutMode)).append("\",\n");
            sb.append("  \"viewport\": {\"w\": ").append(root == null ? 0 : root.getWidth())
                    .append(", \"h\": ").append(root == null ? 0 : root.getHeight()).append("},\n");
            sb.append("  \"screen_gap\": ").append(AdjustBus.gap)
                    .append(", \"aspect_ratio\": \"").append(AdjustBus.aspectName(AdjustBus.aspect))
                    .append("\", \"upright\": ").append(AdjustBus.upright).append(",\n");
            sb.append("  \"keys\": [\n");
            for (int i = 0; i < keyPad.keys().size(); i++) {
                Object[] e = keyPad.keys().get(i);
                View v = (View) e[1];
                float[] kk = AdjustBus.key((String) e[0]);
                sb.append("    {\"name\": \"").append(e[0]).append("\"")
                        .append(", \"base_rot\": ").append(((Float) e[2]).intValue())
                        .append(", \"dx_dp\": ").append(round2(kk[0]))
                        .append(", \"dy_dp\": ").append(round2(kk[1]))
                        .append(", \"rot\": ").append(round2(kk[2]))
                        .append(", \"w_px\": ").append(v.getWidth())
                        .append(", \"h_px\": ").append(v.getHeight()).append('}')
                        .append(i == keyPad.keys().size() - 1 ? "\n" : ",\n");
            }
            sb.append("  ],\n");
            sb.append("  \"keys_mode\": \"").append(keysMode).append("\",\n");
            sb.append("  \"input_mapping\": ")
                    .append(inputMapping == null ? new InputMapping().exportJson()
                            : inputMapping.exportJson()).append("\n}\n");

            saveJsonToUser("keys-export-" + layoutKey(appliedLayoutMode) + ".json",
                    sb.toString(), "按键布局");
        } catch (Throwable t) {
            toast("导出按键失败：" + t);
        }
    }

    private void setDrag(int sid) {
        dragSid = sid;
        if (topView != null) topView.setHighlight(sid == AdjustBus.TOP);
        if (bottomView != null) bottomView.setHighlight(sid == AdjustBus.BOTTOM);
    }

    private void setKeyEdit(boolean on) {
        keyEdit = on;
        if (dirLabels != null) {
            dirLabels.setVisibility(on ? View.VISIBLE : View.GONE);
            dirLabels.invalidate();
        }
    }

    /** 把 AdjustBus 里的按键偏移/旋转应用到所有按键（拖动时逐帧调用） */
    private void applyKeyOverrides() {
        keyPad.apply();
    }

    /** 方向标记：把 上/下/左/右 画在对应按钮旁边，方便核对旋转后方向对不对 */
    private void buildDirLabels() {
        if (dirLabels == null) return;
        dirLabels.removeAll();
        String[][] map = {
                {"dpadP.up", "上", "0", "-44"}, {"dpadP.down", "下", "0", "44"},
                {"dpadP.left", "左", "-44", "0"}, {"dpadP.right", "右", "44", "0"},
                {"dpadL.up", "上", "0", "-44"}, {"dpadL.down", "下", "0", "44"},
                {"dpadL.left", "左", "-44", "0"}, {"dpadL.right", "右", "44", "0"},
                {"stickP", "上", "0", "-58"}, {"stickP", "下", "0", "58"},
                {"stickP", "左", "-58", "0"}, {"stickP", "右", "58", "0"},
                {"stickL", "上", "0", "-58"}, {"stickL", "下", "0", "58"},
                {"stickL", "左", "-58", "0"}, {"stickL", "右", "58", "0"},
        };
        for (String[] m : map) {
            Object[] reg = findKey(m[0]);
            if (reg == null) continue;
            dirLabels.add((View) reg[1], m[1],
                    Integer.parseInt(m[2]) * dp(1), Integer.parseInt(m[3]) * dp(1));
        }
    }

    private Object[] findKey(String name) {
        return keyPad.find(name);
    }

    /**
     * 布局模式下的按键拖动：逻辑已抽到 {@link KeyPadLayout}，与小游戏共用。
     * 必须「按住超过长按阈值」才开始拖，松手落盘；没拖成只是一下轻点 → 选中该键。
     */
    private boolean touchKeyInLayoutMode(View v, String name, MotionEvent ev) {
        return keyPad.onTouch(v, name, ev);
    }

    private boolean keyDragMoved;

    private void attachTouch(ScreenView view, int sid) {
        view.setOnTouchListener((v, ev) -> {
            // 布局模式（0.1.63）：长按后按逻辑像素拖这块屏，短按不往游戏里传触摸
            if (layoutMode) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downAtMs = System.currentTimeMillis();
                        downRawX = ev.getRawX();
                        downRawY = ev.getRawY();
                        dragLastX = downRawX;
                        dragLastY = downRawY;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        if (dragSid != sid) {
                            if (System.currentTimeMillis() - downAtMs < LONG_PRESS_MS) return true;
                            setDrag(sid);
                            dragLastX = downRawX;
                            dragLastY = downRawY;
                        }
                        float dxPx = ev.getRawX() - dragLastX;
                        float dyPx = ev.getRawY() - dragLastY;
                        dragLastX = ev.getRawX();
                        dragLastY = ev.getRawY();
                        AdjustBus.setX(sid, AdjustBus.rx[sid]
                                + Math.round(dxPx / Math.max(0.05f, logicSx)));
                        AdjustBus.setY(sid, AdjustBus.ry[sid]
                                + Math.round(dyPx / Math.max(0.05f, logicSy)));
                        layoutScreens();
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (dragSid == sid) {
                            setDrag(-1);
                            toast((sid == AdjustBus.TOP ? "上屏" : "下屏") + " x="
                                    + AdjustBus.rx[sid] + " y=" + AdjustBus.ry[sid]);
                        }
                        return true;
                    default:
                        return true;
                }
            }

            CoreSource c = core;
            if (c == null || !c.isReady()) return true;
            // 0.1.74：本机触摸可配置关闭；开启时记录时间戳供副机去重参考
            if (!InputPolicy.get().localTouch) return true;
            InputPolicy.get().noteLocalTouch();
            // 只有能触摸的那块屏收输入（3DS/NDS 都是下屏）
            if (sid != touchSidIndex()) return true;

            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_MOVE: {
                    float[] n = new float[2];
                    if (view.mapTouch(ev, n)) {
                        c.touch(c.touchSid(), n[0], n[1]);
                        updateTouchHud(c, n[0], n[1]);
                    }
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    c.releaseTouch();
                    break;
                default:
                    break;
            }
            return true;
        });
    }

    /**
     * 【0.1.174】触摸坐标显示：把归一化坐标和「换算成内核像素」的结果直接打在左下角。
     * 用法：⚙ → 触摸坐标 → 在游戏里点字/点确认，看显示的点是否落在手指位置。
     *   · 显示的点跟着手指走但偏一格 → 屏幕矩阵/翻转对不上（我们修映射）
     *   · 显示正确但游戏没反应 → 游戏侧问题（比如它要的是按下-抬起序列）
     */
    private void updateTouchHud(CoreSource c, float nx, float ny) {
        if (!touchHudOn || root == null) return;
        ensureTouchHud();
        if (touchHud == null) return;
        int w = Math.max(1, c.widthOf(c.touchSid()) - 1);
        int h = Math.max(1, c.heightOf(c.touchSid()) - 1);
        // 【0.1.178】同时打「显示层坐标」和「真正下发给内核的像素」。
        // 只看显示层坐标判断不了翻转有没有多翻一次，这一行两个数一比就清楚。
        touchHud.setText(String.format(java.util.Locale.US,
                "触摸 n=(%.3f, %.3f) 显示(%d, %d) 内核(%d, %d) / %d×%d",
                nx, ny, Math.round(nx * w), Math.round(ny * h),
                EmulatorCore.lastTouchKx, EmulatorCore.lastTouchKy, w + 1, h + 1));
        touchHud.setVisibility(View.VISIBLE);
    }

    /** 【0.1.176】懒建坐标尺，并统一从这里开关：开的时候立刻显示一行提示，别让人以为没生效 */
    private void setTouchHud(boolean on) {
        touchHudOn = on;
        if (touchHudBtn != null) setQuickText(touchHudBtn, "✛", "触摸坐标", on ? "开" : "关");
        if (on) {
            ensureTouchHud();
            if (touchHud != null) {
                touchHud.setText("触摸坐标：点一下下屏，这里显示换算结果");
                touchHud.setVisibility(View.VISIBLE);
            }
        } else if (touchHud != null) {
            touchHud.setVisibility(View.GONE);
        }
    }

    private void ensureTouchHud() {
        if (touchHud != null || root == null) return;
        touchHud = new TextView(this);
        touchHud.setTextColor(Color.WHITE);
        touchHud.setTextSize(11f);
        touchHud.setPadding(dp(6), dp(3), dp(6), dp(3));
        touchHud.setBackgroundColor(0xB0000000);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.START;
        lp.leftMargin = dp(6);
        lp.bottomMargin = dp(40);
        root.addView(touchHud, lp);
    }

    private int touchSidIndex() {        CoreSource c = core;
        if (c == null || !c.isReady()) return AdjustBus.BOTTOM;
        String[] sids = c.sids();
        String touch = c.touchSid();
        return (sids.length > 1 && touch != null && touch.equals(sids[1]))
                ? AdjustBus.BOTTOM : AdjustBus.TOP;
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // 【0.1.214】系统收进程之前常常先发这一手。0.1.213 真机上出现过「跑着跑着直接回主界面」，
        // 日志里既没有异常也没有 native crash —— 那种情况十有八九是被系统收走的，
        // 有了这条就能把「自己退出」和「被回收」分开。
        if (level >= TRIM_MEMORY_RUNNING_CRITICAL) {
            CrashLog.note("trim-memory",
                    new RuntimeException("系统要求回收内存 level=" + level + " " + Thermo.summary()));
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        CrashLog.note("activity-stop", new RuntimeException(
                "onStop：离开游戏画面 finishing=" + isFinishing() + " " + Thermo.summary()));
    }

    @Override
    protected void onDestroy() {
        // 【0.1.266】渲染建议框是「不许点外面关掉」的，Activity 走了必须自己收掉，
        // 否则窗口会挂在已销毁的 Activity 上（真机表现为黑屏 + 只能杀进程）
        if (ndsTierDlg != null && ndsTierDlg.isShowing()) ndsTierDlg.dismiss();
        ndsTierDlg = null;
        super.onDestroy();
        CrashLog.note("activity-destroy", new RuntimeException(
                "onDestroy：模拟器页面被销毁 finishing=" + isFinishing()));
    }

    @Override
    protected void onResume() {
        super.onResume();
        core = EmulatorCoreHolder.core();
        ticking = true;
        ui.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ticking = false;
        ui.removeCallbacks(tick);
        // 离开这一屏就把按键全放开，避免「退出时还按着 A」让游戏一直连跳
        if (keyMask != 0) {
            keyMask = 0;
            MjpegServer.setHostMask(0);
        }
        CoreSource c = core;
        if (c != null && c.isReady()) {
            c.releaseTouch();
            saveLastFrame(c);
        }
        if (!sticks.isEmpty()) {
            for (StickView s : sticks) s.reset();
        }
        // 手动调整（大小/方向/镜像/拖动/按键位置）落盘，下次进来沿用
        AdjustBus.save(this);
        setDrag(-1);
        setKeyEdit(false);
    }

    /**
     * 退出游戏画面时把上下两屏各存一张 PNG，主页的预览槽直接读它。
     * 只落一份「最后一帧」：不追求实时，只要求「载入过就能看见画」，
     * 真正的活动预览要等 LayoutSpec 把帧来源和布局解耦（P1 尾）。
     */
    private void saveLastFrame(CoreSource c) {
        try {
            final Bitmap top = c.snapshot(topSid);
            final Bitmap bottom = c.snapshot(bottomSid);
            if (top == null && bottom == null) return;
            // 内核会原地改同一张 Bitmap，所以必须立刻拷贝，否则后台写盘时内容已经变了
            final Bitmap topCopy = top == null ? null : top.copy(Bitmap.Config.ARGB_8888, false);
            final Bitmap bottomCopy =
                    bottom == null ? null : bottom.copy(Bitmap.Config.ARGB_8888, false);
            final java.io.File dir = new java.io.File(getFilesDir(), "preview");
            new Thread(() -> {
                dir.mkdirs();
                writePng(topCopy, new java.io.File(dir, "top.png"));
                writePng(bottomCopy, new java.io.File(dir, "bottom.png"));
            }, "preview-save").start();
        } catch (Throwable ignored) {
            // 存预览失败不影响退出，绝不能因此抛到主线程
        }
    }

    private static void writePng(Bitmap b, java.io.File f) {
        if (b == null) return;
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (Throwable ignored) {
        } finally {
            b.recycle();
        }
    }
}

