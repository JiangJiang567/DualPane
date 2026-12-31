package io.dualpane.app;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 主机端界面：选 ROM、启动服务、显示接入地址与实时状态。
 * ROM 支持两种来源：SAF 选单个文件、SAF 选一个目录后从列表里挑；
 * 也保留「应用私有目录下的 rom.nds」这条无权限路径。
 */
public class MainActivity extends Activity {

    private static final int REQ_ROM_FILE = 1001;
    private static final int REQ_ROM_TREE = 1002;
    private static final int REQ_KEY_FILE = 1003;
    private static final int REQ_SEED_FILE = 1004;
    private static final int REQ_CRASH_EXPORT = 1005;
    private static final int REQ_CIA_INSTALL = 1006;
    /** 【0.1.305】PS1 BIOS 导入：拷进 files/ps1，内核按内容识别，不用改名 */
    private static final int REQ_PS1_BIOS = 1007;
    private String pendingExportText;

    private MjpegServer server;
    private Throwable bootError;
    private Button autoLoadBtn;
    /** 【0.1.319】设置页「局域网可见」开关与状态行 */
    private Button peerVisibleBtn;
    private TextView peerStatTv;
    /** 【0.1.305】设置页「PS1 BIOS：xxx / 未检测到」状态行 */
    private TextView ps1BiosText;
    private Button qualityBtn;
    private Button aaBtn;
    private Button texBtn;
    private Button ndsQBtn;
    /** 【0.1.265】NDS 渲染档：自动 / 画质优先 / 帧率优先（自动档按本机实测档位选渲染器） */
    private Button ndsRenderBtn;
    private Button rotBtn;
    private Button flipBtn;
    /** 0.1.239：3DS 渲染后端（GLES / Vulkan）。换库必须重启 App，按钮放在设置页 */
    private Button vkBtn;
    /** 0.1.272：清 3DS 着色器缓存（冷/热启动对照与卡顿自查用，仅调试项可见） */
    private Button shaderClearBtn;
    /** 0.1.239：主页主按钮（回到游戏 / 继续上次 / 选择 ROM 三态） */
    private Button startBtn;
    private boolean autoLoadEnabled;
    private final AudioOut audio = new AudioOut();
    private CoreSource emulator;
    private String kernelLabel = "测试图案";
    private boolean romLoaded;
    private String romLabel = "未载入";
    private TextView status;
    private TextView romText;
    private ImageView qrView;
    private TextView urlText;
    private TextView deviceText;
    private TextView qrTip;
    private Button protoBtn;
    private Button audioBtn;
    private Button portBtn;
    /** 【0.1.252】主页菜单「简单模式」总开关 + 几个只在高级模式里出现的入口 */
    private Button simpleBtn;
    private Button allSecBtn;
    private Button streamDiagBtn;
    private Button devBtn;
    /** 【1.0.1】「开发者菜单」显式开关（与设置页标题长按共用 debugItems 偏好）。 */
    private Button devMenuBtn;
    private Button backBtn;
    private android.view.View homePage;
    private android.view.View pageSettings;
    private android.view.View pageLibrary;
    private LinearLayout libraryList;
    /** T5 二级导航：null = 机种顶层，否则是当前机种 id（底部导航切走再回来也停在这层）。 */
    private String libSystem;
    /** 二级列表排序：0 名称 / 1 最近 / 2 收藏。 */
    private int libSort = 1;
    /** T5-1 搜索：非空时跨机种平铺结果，忽略 libSystem 层级。 */
    private String libQuery = "";
    private android.widget.EditText libSearch;
    /** T4-5 主机端存档槽：当前载入的游戏（sys + romId 就是存档目录的身份）。 */
    private String curSys = "";
    private String curRomId = "";
    private String curRomName = "";
    private Button slotBtn;
    private Button sendScaleBtn;
    private TextView libraryDir;
    /** 【F1】库页常驻状态条：只在"没全盘权限 / 目录读不到"时出现，平时不占地方。 */
    private TextView libStatus;
    /** 0.1.139 库页单行头：‹ 返回 / 层级·款数 / 排序 / ⌕ / ⋮ */
    private TextView libBack;
    private TextView libHeadTitle;
    private TextView libSortBtn;
    private LinearLayout libSearchRow;
    private TextView libMoreAnchor;
    private LinearLayout libraryPageRoot;
    /** 游戏库索引（T0-1）：受管根 + 三路扫描 + library.json 持久化 */
    private Library library;
    private LinearLayout homePreviewBox;
    private android.view.View homeTopBox;
    private android.view.View homeBottomBox;
    private Button layoutBtn;
    private Button mainSideBtn;
    private Button layoutAutoBtn;
    private Button remoteSidBtn;
    private Button remoteLayoutBtn;
    private Button remoteMainBtn;
    private Button remoteKeysBtn;
    private Button inputLocalBtn;
    private Button inputRemoteBtn;
    private Button inputDedupeBtn;
    private Button portraitSlotBtn;
    private RemotePreviewView remotePreview;
    private LayoutSpec spec;
    private TextView homeRom;
    private ImageView homeTopImg;
    private ImageView homeBottomImg;
    private TextView homeTopLabel;
    private TextView homeBottomLabel;
    private String qrFor = "";
    private final Handler handler = new Handler(Looper.getMainLooper());
    // 底部导航（0.1.77）
    private Button navHome, navLibrary, navSettings;
    /** 【1.0.4】本次启动是不是全新安装（决定首启引导弹不弹） */
    private boolean freshInstall;
    // 0.1.119 主机风统一色板：之前黄/绿/白描边四套强调色混用，这里收敛成一套。
    // 【0.1.327】C 方案换皮：底色压深一档、描边降饱和、文字提亮一档，
    // 并把「语义色」单独收口（成功/警告/错误只给状态行用，按钮一律不染语义色）。
    private static final int UI_BG = Color.parseColor("#0B0F14");
    private static final int UI_CARD = Color.parseColor("#151A21");
    private static final int UI_CARD_ALT = Color.parseColor("#1B222B");
    private static final int UI_ACCENT = Color.parseColor("#F0B429");
    private static final int UI_ACCENT_DARK = Color.parseColor("#C98F14");
    private static final int UI_TEXT = Color.parseColor("#E8EEF5");
    private static final int UI_MUTED = Color.parseColor("#8A97A6");
    private static final int UI_BORDER = Color.parseColor("#262E38");
    private static final int UI_OK = Color.parseColor("#3FB950");
    private static final int UI_WARN = Color.parseColor("#D29922");
    private static final int UI_ERR = Color.parseColor("#F85149");

    private static final int NAV_ON = UI_CARD_ALT;
    private static final int NAV_OFF = UI_BG;

    // ---- 0.1.81 掌机结构：一块屏幕 + 两侧按键区 ----
    /** 屏幕宿主（整屏），两块屏叠在里面按比例居中 */
    private android.widget.FrameLayout screenHost;
    /** 上屏：小游戏 WebView（5:3），默认隐藏但持续渲染 */
    private android.widget.FrameLayout topScreen;
    /** 下屏：App 菜单（4:3），触摸操作 */
    private android.widget.FrameLayout bottomScreen;
    /** 两块屏的内容容器：各自按画幅等比居中，外层铺满整屏以便被遮挡时仍持续绘制 */
    private android.widget.FrameLayout topInner, bottomInner;
    private android.webkit.WebView gameWeb;
    private boolean gameReady;
    /** 主机界面是否在前台（MjpegServer.setUiForeground 的镜像；小游戏删了但这个状态还在用） */
    private boolean uiForeground;
    /** 当前是否显示上屏（false = 显示下屏菜单） */
    private boolean showingTop;
    /** 【0.1.261】设置页左侧滚动容器，主页「串流副屏」要滚到配对区 */
    private android.widget.ScrollView settingsScroll;
    /** 【0.1.328】设置页内容列（平板/电视上要限宽居中，否则一行字贯穿 1000dp） */
    private LinearLayout settingsContent;
    /** 两侧按键区宽度（像素） */
    private int padWidth;
    /** 「显示：上屏/下屏」那颗按钮（原「主机手柄模式」分区里唯一留下的屏切换入口） */
    private TextView pocketBtn;
    /** 【0.1.207】中枢模式：主机不跑游戏，只把按键发给本地跑游戏的副屏 */
    private boolean hubMode;
    private TextView hubModeBtn;
    /** 【0.1.209】纯手柄入口：本机当手柄连另一台主机 */
    private TextView padClientBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        BootTrace.stage(this, "onCreate:开始");
        // 【0.1.267】金手指投放目录要知道库根在哪，先给导入器一个 Context
        CheatImporter.init(this);
        // 【1.0.4】全新安装判定：fix111f 是 0.1.132 就写下的老键，有它说明这台机器
        // 至少跑过老版本——升级用户已经会用，不该被引导拦一次。
        freshInstall = !getSharedPreferences("dp_pref", MODE_PRIVATE).contains("fix111f");
        // 布局规格先读出来：设置页的按钮文案、主页预览、进游戏后的摆放都用它
        spec = LayoutSpec.load(this);
        // 游戏库索引：先读盘上的 library.json，界面上立刻有东西，扫描随后在后台补
        library = new Library(this);
        library.load();
        // B 通道 /rom 需要按 romId 反查文件
        MjpegServer.setLibrary(library);

        // 【0.1.319】上次开了「局域网可见」就接着常驻，不用每次进来手动点一遍
        if (PeerService.enabled(this)) {
            try {
                PeerService.start(this);
            } catch (Throwable ignored) {
            }
        }
        // 【0.1.319】已配对设备可以请求把本机当主机：接到界面里，先问一句再动手
        installRemoteHostHook();

        // 横屏下竖向堆一列会被切掉（二维码只剩上半截），改成左右两栏：
        // 左边按钮列（可滚动），右边二维码单独一栏。
        // 两层页面：主页（双屏预览 + 4 个入口）与设置页（参数与高级操作），用一个 FrameLayout 切换。
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(UI_BG);
        // 【0.1.328】异形屏/手势条：把系统栏与挖孔的安全区转成 padding。
        // 正常窗口（非 edge-to-edge）下这里拿到的 inset 是 0，等于不生效；
        // 一旦系统强制 edge-to-edge（Android 15+ targetSdk 35）或跑在车机上，
        // 这条就是标题和底部导航不被压住的唯一保险。不能靠"默认没事"赌设备。
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            android.graphics.Insets safe = ins.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.displayCutout());
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return ins;
        });

        LinearLayout settingsPage = new LinearLayout(this);
        settingsPage.setOrientation(LinearLayout.HORIZONTAL);
        settingsPage.setGravity(Gravity.CENTER_VERTICAL);
        settingsPage.setPadding(dp(12), dp(8), dp(12), dp(8));

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setGravity(Gravity.CENTER_HORIZONTAL);
        settingsContent = left;
        applyContentLayoutWidth();
        // 【0.1.328】容器真正量到宽度后（第一帧布局完）再校一次列数：
        // onCreate 阶段宽度是 0，只能用 4:3 下屏规则估算，可能与真实值差一档。
        left.addOnLayoutChangeListener((v, l, t, rr, b, ol, ot, orr, ob) -> {
            if ((rr - l) != (orr - ol)) v.post(this::relayoutGridsIfNeeded);
        });
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setFillViewport(true);
        settingsScroll = scroll;
        scroll.addView(left, new android.widget.ScrollView.LayoutParams(
                android.widget.ScrollView.LayoutParams.MATCH_PARENT,
                android.widget.ScrollView.LayoutParams.WRAP_CONTENT));
        settingsPage.addView(scroll, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        // 标题行：左边「设置」，右边一个全局展开/收起（0.1.93 折叠分区配套）
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView settingsTitle = new TextView(this);
        settingsTitle.setText("设置");
        settingsTitle.setTextColor(UI_TEXT);
        settingsTitle.setTextSize(20f);
        settingsTitle.setTypeface(Typeface.DEFAULT_BOLD);
        // 【0.1.327】标题左对齐加粗（以前 22sp 居中，右边两颗亮胶囊比标题还抢眼，层级是反的）
        settingsTitle.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        // 【0.1.260】长按标题 2 秒 = 显示/隐藏设置页里的调试项（与游戏内 ⚙ 同一个开关）
        settingsTitle.setOnLongClickListener(v -> {
            boolean now = !debugItemsOn();
            getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                    .putBoolean("debugItems", now).apply();
            applyDebugUi();
            Toast.makeText(this, now ? "调试项已显示，再长按标题隐藏" : "调试项已隐藏",
                    Toast.LENGTH_SHORT).show();
            return true;
        });
        titleRow.addView(settingsTitle, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // 【0.1.252】默认「简单模式」：密钥/诊断/副屏布局/输入分工/界面布局这些调试与进阶项整块隐藏，
        // 只留 游戏与存储 + 手柄模式 + 视频 + 副屏与推流，做到默认就能开玩。要用进阶项点一下这个开关。
        simpleBtn = chip(button(R.drawable.ic_dp_settings, "高级设置：关", v -> {
            boolean now = simpleUiOn();
            getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                    .putBoolean("simple_ui", !now).apply();
            applySimpleUi();
        }));
        titleRow.addView(simpleBtn);

        allSecBtn = chip(button(R.drawable.ic_dp_tools, "全部展开", v -> {
            boolean all = toggleAllSections();
            allSecBtn.setText(iconLabel(R.drawable.ic_dp_tools,
                    all ? "全部收起" : "全部展开", UI_MUTED, 13));
        }));
        titleRow.addView(allSecBtn);
        left.addView(titleRow);
        // 分区是后面逐段建的，等这一轮布局跑完再统一按模式收一次
        left.post(this::applySimpleUi);

        LinearLayout sec_game = beginSection(left, "游戏", "game", R.drawable.ic_dp_cartridge);

        romText = new TextView(this);
        // 【0.1.327】当前 ROM 行：以前是整段强调金 + 居中 + 不换行限制，长文件名能铺三行，
        // 还把分区里唯一的金色让给了它（比标题还亮）。现在走正文色、左对齐、单行中间省略。
        romText.setTextColor(UI_TEXT);
        romText.setTextSize(13f);
        romText.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        romText.setPadding(dp(10), dp(8), dp(10), 0);
        romText.setSingleLine(true);
        romText.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        sec_game.addView(romText, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 【0.1.327】C 方案：等宽栅格。
        // 【0.1.328】改走 gridRows：列数按屏宽自动分（2/3/4 列），超出的自己起新行。
        // 【0.1.305】PS1 BIOS 状态：没 BIOS 也照样能跑（HLE 兜底），但要让人知道现在走的是哪条
        // 【0.1.327】改成左对齐的说明行 + 语义色（有 BIOS 绿、没 BIOS 橙），不再居中当按钮残骸
        // 【0.1.328】位置提到按钮栅格之前，紧跟 ROM 名下面（栅格会重排，说明行不该跟着挪）
        ps1BiosText = new TextView(this);
        ps1BiosText.setTextSize(12f);
        ps1BiosText.setGravity(Gravity.START);
        ps1BiosText.setPadding(dp(12), dp(6), dp(12), dp(2));
        refreshPs1BiosText();
        sec_game.addView(ps1BiosText);

        autoLoadBtn = button("", v -> toggleAutoLoad());
        streamDiagBtn = button(R.drawable.ic_dp_tools, "推流诊断", v -> showStreamDiag());
        streamDiagBtn.setVisibility(simpleUiOn() ? android.view.View.GONE : android.view.View.VISIBLE);
        gridRows(sec_game, 12,
                button(R.drawable.ic_dp_cartridge, "选 ROM 目录", v -> pickRomTree()),
                button(R.drawable.ic_dp_library, "从目录选择", v -> showRomList()),
                button(R.drawable.ic_dp_cartridge, "重载 ROM", v -> reloadCurrent()),
                autoLoadBtn,
                button(R.drawable.ic_dp_display, "打开游戏画面", v -> openEmulator()),
                button(R.drawable.ic_dp_stream, "副机模式", v -> connectAsClient()),
                streamDiagBtn,
                button(R.drawable.ic_dp_save, "存储管理", v -> showStorageManager()),
                button(R.drawable.ic_dp_key, "金手指目录", v -> showCheatDirs()),
                button(R.drawable.ic_dp_chip, "PS1 BIOS", v -> pickPs1Bios()));
        updateAutoLoadBtn();

        // 【1.0.10】3DS 补丁 / DLC 默认不进游戏列表（它们不是能直接启动的游戏）。
        // 想全看见就打开这个开关，重扫一次即生效；关掉后折叠到 3DS 页底部那行入口。
        gridRows(sec_game, 6, button(R.drawable.ic_dp_chip, extrasBtnText(), v -> {
            boolean on = !Library.show3dsExtras(this);
            Library.setShow3dsExtras(this, on);
            ((Button) v).setText(iconLabel(R.drawable.ic_dp_chip, extrasBtnText(),
                    on ? UI_ACCENT : UI_MUTED, 13));
            Toast.makeText(this, on
                            ? "补丁 / DLC 会直接列在游戏库里"
                            : "补丁 / DLC 折叠到 3DS 页底部「已隐藏」那行",
                    Toast.LENGTH_SHORT).show();
            refreshLibrary(true);
        }));

        // 【0.1.305】PS1 BIOS 状态行已提到栅格之前（见 ROM 名下方）
        // 密钥/种子库、诊断、画质实验室已挪到页尾「高级」组（见 sec_adv）

        // 【0.1.278】内置小游戏彻底撤除：这里原来放「切到上屏（小游戏）/切到下屏（菜单）」两颗按钮。
        // 切屏入口在「主机手柄模式」里有全局的一份，这里不再重复摆。

        // 显示：主副屏怎么摆、单屏时是否铺满高度、接副屏是否自动切、上下屏切换、画质
        LinearLayout sec_layout = beginSection(left, "显示", "show", R.drawable.ic_dp_display);
        layoutBtn = button(R.drawable.ic_dp_display, "布局：左右", v -> cycleLayoutMode());
        layoutAutoBtn = button(R.drawable.ic_dp_display, "副屏自动切：开", v -> toggleLayoutAuto());
        // 【0.1.328】同样走 gridRows：列数和「游戏」组一致，平板/宽屏会自然并成一行
        gridRows(sec_layout, 6, layoutBtn, layoutAutoBtn);

        // B 模式的主副大小切换：与游戏内布局面板同一份状态。
        mainSideBtn = button("", v -> toggleMainSide());
        gridRows(sec_layout, 4, mainSideBtn);

        // 【0.1.280】「手柄模式 / 布局档位」两行删除，这套虚拟按键只服务已撤除的内置小游戏。
        // 原「主机与副屏」分区已拆开：上下屏切换并入「显示」，中枢/纯手柄/说明书并入「副屏与联机」。
        // 具体构建在下文 sec_remote 之后（那里才有联机组的容器）。

        // 副屏与联机：布局参数 + 实时预览 + 输入分工 + 推流/协议/音频 + 中枢/纯手柄/说明书
        LinearLayout sec_remote = beginSection(left, "副屏与联机", "link", R.drawable.ic_dp_stream);
        remotePreview = new RemotePreviewView(this);
        LinearLayout previewBox = new LinearLayout(this);
        previewBox.setOrientation(LinearLayout.VERTICAL);
        previewBox.setBackgroundColor(Color.rgb(16, 20, 26));
        previewBox.addView(remotePreview, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(96)));
        sec_remote.addView(previewBox, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        remoteSidBtn = button("", v -> cycleRemoteSid());
        remoteLayoutBtn = button("", v -> cycleRemoteLayout());
        remoteMainBtn = button("", v -> toggleRemoteMain());
        remoteKeysBtn = button("", v -> toggleRemoteKeys());
        // 【0.1.328】四颗合成一组栅格（宽屏一行四列，窄屏两行两列）
        gridRows(sec_remote, 6, remoteSidBtn, remoteLayoutBtn, remoteMainBtn, remoteKeysBtn);

        // 【1.0.4】引导常驻入口：首次启动弹过之后，想再确认「怎么连第二块屏」从这里看
        Button guideBtn = button("使用引导", v -> showGuide());
        gridRows(sec_remote, 6, guideBtn);

        // 【0.1.319】局域网可见：不开副屏也能被对面扫到（前台服务常驻，代价是通知栏一条）
        peerVisibleBtn = button("", v -> togglePeerVisible());
        peerVisibleBtn.setText(PeerService.enabled(this) ? "局域网可见：开" : "局域网可见：关");
        gridRows(sec_remote, 6, peerVisibleBtn);

        peerStatTv = new TextView(this);
        peerStatTv.setTextSize(12f);
        peerStatTv.setTextColor(UI_MUTED);
        peerStatTv.setPadding(dp(2), dp(2), 0, dp(2));
        peerStatTv.setText(peerStat());
        sec_remote.addView(peerStatTv);

        // 【0.1.319】看另一台的库：扫同网段 → 挑一台 → 列它的 ROM（可拉过来 / 或让对方当主机）
        gridRows(sec_remote, 4, button("看另一台的游戏库", v -> openPeerLib()));

        // 全局上/下屏切换：原来只有按键层里那颗「切屏」，按键层一藏就没有入口了 —— 属显示，回填到上面的组
        pocketBtn = button("", v -> switchScreen());
        gridRows(sec_layout, 4, pocketBtn);

        // 【0.1.207】中枢模式：电视/副屏自己跑内核时，主机只当输入中枢
        hubModeBtn = button("", v -> toggleHubMode());
        gridRows(sec_remote, 4, hubModeBtn);

        // 【0.1.209】纯手柄：本机不跑内核，直接当另一台主机的虚拟手柄
        // 【1.1.1】副屏画面改走原生渲染，不经过 WebView——车机/电视的老内核也能正常显示
        padClientBtn = button(R.drawable.ic_dp_gamepad, "原生副屏（画面 + 按键）", v -> connectAsPad());
        gridRows(sec_remote, 4, padClientBtn);

        // 【0.1.210】内置说明书：菜单里随手就能翻，不依赖服务与网络
        gridRows(sec_remote, 4, button(R.drawable.ic_dp_book, "说明书（离线可读）", v ->
                startActivity(new Intent(this, HelpActivity.class))));

        // 输入分工与冲突（P4）+ 竖持接口预留（P5）——并入「副屏与联机」组
        LinearLayout sec_input = sec_remote;
        inputLocalBtn = button("", v -> toggleLocalTouch());
        inputRemoteBtn = button("", v -> toggleRemoteTouch());
        inputDedupeBtn = button("", v -> cycleDedupe());
        portraitSlotBtn = button("", v -> togglePortraitSlot());
        gridRows(sec_input, 6, inputLocalBtn, inputRemoteBtn, inputDedupeBtn, portraitSlotBtn);

        // 画质（3DS 倍率/抗锯齿/旋转翻转/纹理、NDS 画质与渲染档、渲染后端、着色器缓存）
        // ——并入「显示」组
        LinearLayout sec_video = sec_layout;
        qualityBtn = button("", v -> cycle3dsQuality());
        aaBtn = button("", v -> cycle3dsAA());
        rotBtn = button("", v -> cycle3dsRotate());
        flipBtn = button("", v -> toggle3dsFlip());
        gridRows(sec_video, 10, qualityBtn, aaBtn, rotBtn, flipBtn);

        // 0.1.90：纹理采样（3DS 侧）。双三次柔和 / 最近邻让菜单与对话框文字更锐
        texBtn = button("", v -> toggle3dsTexture());
        dbgAdd(texBtn);   // 【0.1.260】纹理采样是画质调参项，普通玩家不用切
        ndsQBtn = button("", v -> cycleNdsQuality());
        // 【0.1.265】NDS 渲染档。NDS 侧快不快只看 GPU 填充率（2x 比 1x 多 9~16ms），
        // 旗舰机能 2x 拿 3D 细节，中低端机软 1x 才稳 60fps —— 所以默认交给自动档实测。
        // 【1.0.1】这颗现在是「全局默认」：某款 ROM 想单独指定，去游戏库长按它 → 渲染方式。
        ndsRenderBtn = button("", v -> cycleNdsRenderMode());
        ndsRenderBtn.setOnLongClickListener(v -> {
            // 【0.1.266】长按 = 我想重新测：档位和模式一起归位（模式若被锁在画质优先，
            // 单清档位是不会重新探测的），提示里把「回到自动」说出来
            NdsAutoTier.clear(this);
            updateQualityBtn();
            Toast.makeText(this, "已清除本机探测结果并回到「自动」，下次载入 NDS 会重新测一遍",
                    Toast.LENGTH_LONG).show();
            return true;
        });
        gridRows(sec_video, 10, texBtn, ndsQBtn, ndsRenderBtn);

        // 【0.1.239】3DS 渲染后端：GLES ↔ Vulkan。两版 so 都进包，但同一进程只能装一份，
        // 所以切换后必须换进程 —— 写偏好 → 拉起自己 → 自杀。以前放在游戏内面板，用户以为能热切，
        // 挪到设置页并把「自动重启」一起做掉。
        vkBtn = button("", v -> cycleRendererBackend());
        gridRows(sec_video, 10, vkBtn);
        // 【1.0.8】改为常显，不再 dbgAdd：Vulkan 已是默认后端，GL 是花屏/黑屏时唯一的后路，
        // 藏在开发者菜单后面等于没给退路（实测用户找不到这颗按钮）。
        // 误切有兜底：确认弹窗写清了代价，切完自动重启，随时能再切回来。
        updateVkBtn();

        // 【0.1.272】着色器缓存手动清理。Android 16 上 adb 已经删不了 ext_data_rw
        // （全部 Permission denied）、release 包又不给 run-as，所以「冷启动没有缓存」
        // 这件事只能让 App 自己干。清完下次载入就是首次编译（几十秒），
        // 再载第二次就是热启动（缓存命中，编译 0ms）—— 冷/热对照靠这个入口。
        LinearLayout rowQ4 = new LinearLayout(this);
        rowQ4.setOrientation(LinearLayout.HORIZONTAL);
        rowQ4.setGravity(Gravity.CENTER);
        rowQ4.setPadding(0, dp(10), 0, 0);
        shaderClearBtn = button(R.drawable.ic_dp_tools, "清 3DS 着色器缓存", v -> {
            ShaderCache.clear(0);
            Toast.makeText(this, String.format("已清 %d 个着色器缓存文件（%.1f MB），下次载入 3DS 会重新编译",
                    ShaderCache.lastFiles, ShaderCache.lastBytes / 1024.0 / 1024.0), Toast.LENGTH_LONG).show();
            refreshShaderClearBtn();
        });
        rowQ4.addView(shaderClearBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sec_video.addView(rowQ4);
        dbgAdd(rowQ4);   // 只给排查/对照用，普通玩家看不到
        refreshShaderClearBtn();

        // 状态行挂在主页，设置页不再重复放一份

        // 联机（二维码/端口/协议/音频路由/存档槽/在线设备）——并入「副屏与联机」组
        LinearLayout sec_stream = sec_remote;

        qrView = new ImageView(this);
        qrView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        // 【0.1.328】以前这里是 LayoutParams(320, 320) 裸 px：480dpi 上只有 107dp（小得扫不出），
        // mdpi 车机上却变 320dp（把整屏顶爆）。改成 dp 尺寸，并限制不超过屏宽的 45%。
        int qrPx = Math.min(dp(260),
                (int) (getResources().getDisplayMetrics().widthPixels * 0.45f));
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(qrPx, qrPx);
        qrLp.gravity = Gravity.CENTER_HORIZONTAL;
        qrLp.topMargin = dp(8);
        qrView.setLayoutParams(qrLp);
        sec_stream.addView(qrView);

        urlText = new TextView(this);
        urlText.setTextColor(UI_TEXT);
        urlText.setTextSize(15f);
        urlText.setGravity(Gravity.CENTER);
        urlText.setPadding(0, dp(12), 0, 0);
        urlText.setTextIsSelectable(true);
        sec_stream.addView(urlText);

        qrTip = new TextView(this);
        qrTip.setText("电视/平板：浏览器打开上面的地址即可（手输或扫码等价）");
        qrTip.setTextColor(UI_MUTED);
        qrTip.setTextSize(12f);
        qrTip.setGravity(Gravity.CENTER);
        qrTip.setPadding(0, dp(8), 0, 0);
        sec_stream.addView(qrTip);

        // 【0.1.295】副屏页面一览：自动分流失灵时（老设备被 UA 认错而白屏、只有慢速才出图、
        // 没有触屏只能按键……）用户可以自己挑最合适那页，点一行即复制整条地址。
        Button pagesBtn = button(R.drawable.ic_dp_stream, "副屏页面地址（手动选）", v -> showPagePicker());
        LinearLayout.LayoutParams pagesLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pagesLp.gravity = Gravity.CENTER_HORIZONTAL;
        pagesLp.topMargin = 8;
        sec_stream.addView(pagesBtn, pagesLp);

        // 0.1.136：副屏协议可切。默认 WebRTC（低延迟、60fps、丢包隐藏），
        // 老设备/老浏览器认不了 WebRTC 时退回 MJPEG 页，地址和二维码一起跟着变。
        protoBtn = button("", v -> toggleStreamProto());
        LinearLayout.LayoutParams protoLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        protoLp.gravity = Gravity.CENTER_HORIZONTAL;
        protoLp.topMargin = 8;
        sec_stream.addView(protoBtn, protoLp);
        refreshProtoLabel();

        // 0.1.137：声音从哪端出。主机 / 副屏 / 两端，改了立刻生效，不用重载 ROM。
        audioBtn = button("", v -> cycleAudioRoute());
        LinearLayout.LayoutParams audioLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        audioLp.gravity = Gravity.CENTER_HORIZONTAL;
        audioLp.topMargin = 8;
        sec_stream.addView(audioBtn, audioLp);
        refreshAudioLabel();

        // 0.1.136+lib17：监听端口可改（默认 8080，有些路由器/别的服务会占）
        portBtn = button("", v -> editPort());
        LinearLayout.LayoutParams portLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        portLp.gravity = Gravity.CENTER_HORIZONTAL;
        portLp.topMargin = 8;
        sec_stream.addView(portBtn, portLp);
        refreshPortLabel();


        // T4-5：主机端存档槽（选槽 / 存槽 / 用槽），身份是「当前载入的游戏」
        slotBtn = button("", v -> showSlotDialog());
        LinearLayout.LayoutParams slotLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slotLp.gravity = Gravity.CENTER_HORIZONTAL;
        slotLp.topMargin = 8;
        sec_stream.addView(slotBtn, slotLp);
        refreshSlotLabel();

        // T10-1：主机发帧方式（2× 预览 / 原生 1× 交给副屏放大锐化）
        sendScaleBtn = button("", v -> toggleSendScale());
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sendLp.gravity = Gravity.CENTER_HORIZONTAL;
        sendLp.topMargin = 8;
        sec_stream.addView(sendScaleBtn, sendLp);
        dbgAdd(sendScaleBtn);   // 发帧方式（2× / 原生 1×）是推流调参项
        refreshSendScaleLabel();

        // C-2：协议自测页（浏览器里把 /api/caps → /ws 帧 → 整数倍上屏 走一遍）
        Button capsBtn = button(R.drawable.ic_dp_tools, "协议自测页（caps）", v -> showCapsUrl());
        LinearLayout.LayoutParams capsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        capsLp.gravity = Gravity.CENTER_HORIZONTAL;
        capsLp.topMargin = 4;
        sec_stream.addView(capsBtn, capsLp);
        dbgAdd(capsBtn);   // 协议自测页只在排查推流协议时用

        deviceText = new TextView(this);
        deviceText.setTextColor(UI_ACCENT);
        deviceText.setTextSize(13f);
        deviceText.setGravity(Gravity.CENTER);
        deviceText.setPadding(0, dp(10), 0, 0);
        sec_stream.addView(deviceText);

        // ===== 高级（默认收起；简单模式下整块隐藏）=====
        LinearLayout sec_adv = beginSection(left, "高级", "adv", R.drawable.ic_dp_tools);

        // 3DS 密钥 / 种子库：只导入用户自己的文件，程序不内置任何密钥
        LinearLayout row4 = new LinearLayout(this);
        row4.setOrientation(LinearLayout.HORIZONTAL);
        row4.setGravity(Gravity.CENTER);
        row4.setPadding(0, dp(10), 0, 0);
        row4.addView(button(R.drawable.ic_dp_key, "导入密钥", v -> pickKeysFile()));
        row4.addView(button(R.drawable.ic_dp_key, "导入种子库", v -> pickSeedFile()));
        sec_adv.addView(row4);

        // 【1.0.7 #221】这一行解释"为什么不内置"：新用户最容易问"你们是不是没带密钥所以跑不了"。
        TextView keyHint = new TextView(this);
        keyHint.setText("aes_keys.txt 由你自己主机的 boot9.bin 生成，程序不内置任何密钥；"
                + "加密 .cia 需要它，未加密 .3ds / .cci / decrypted .cia 不需要。");
        keyHint.setTextColor(UI_MUTED);
        keyHint.setTextSize(11.5f);
        keyHint.setPadding(dp(6), dp(4), dp(6), 0);
        sec_adv.addView(keyHint);

        // 崩溃记录：Android 11 之后 Android/data 用文件管理器进不去，改成应用内导出到「下载」
        LinearLayout row5 = new LinearLayout(this);
        row5.setOrientation(LinearLayout.HORIZONTAL);
        row5.setGravity(Gravity.CENTER);
        row5.setPadding(0, dp(10), 0, 0);
        row5.addView(button(R.drawable.ic_dp_save, "导出崩溃记录", v -> exportCrashLog()));
        row5.addView(button(R.drawable.ic_dp_tools, "设备诊断", v -> showDiag()));
        sec_adv.addView(row5);

        // 【1.0.1】开发者菜单：工程向入口（ROM 体检 / 3DS 批量体检 / 单款深挖 / 画质实验室 /
        // 渲染后端 / 采样 / 发帧方式 / 协议自测）集中到这一个显式开关下，默认关。
        // 以前只有「长按设置页标题 2 秒」这个隐藏手势，用户找不到；现在是可点的一行。
        // 两级门：简单模式下「高级」整块隐藏，开了高级设置才看得到这一行。
        LinearLayout rowDev = new LinearLayout(this);
        rowDev.setOrientation(LinearLayout.HORIZONTAL);
        rowDev.setGravity(Gravity.CENTER);
        rowDev.setPadding(0, dp(10), 0, 0);
        devMenuBtn = button("", v -> {
            boolean on = !debugItemsOn();
            getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                    .putBoolean("debugItems", on).apply();
            applyDebugUi();
            Toast.makeText(this, on
                            ? "开发者菜单已开：设置页出现调试项"
                            : "开发者菜单已关",
                    Toast.LENGTH_SHORT).show();
        });
        devMenuBtn.setText(debugItemsOn() ? "开发者菜单：开" : "开发者菜单：关");
        rowDev.addView(devMenuBtn);
        sec_adv.addView(rowDev);

        // M1 画质实验室（实验性）：SGSR1 GPU 微基准 + LiteRT NPU 探测。
        // 只在用户明确点击时进入，不加载内核、不改主渲染路径，不影响正常使用。
        LinearLayout rowLab = new LinearLayout(this);
        rowLab.setOrientation(LinearLayout.HORIZONTAL);
        rowLab.setGravity(Gravity.CENTER);
        rowLab.addView(button(R.drawable.ic_dp_tools, "画质实验室 (M1 实验)", v ->
                startActivity(new Intent(this, QualityLabActivity.class))));
        rowLab.addView(button(R.drawable.ic_dp_gamepad, "按键映射", v ->
                startActivity(new Intent(this, InputMappingActivity.class))));
        // 【实验】超分档开关：以前藏在高级区（还要开开发者菜单），【0.1.402】挪进「显示」组并默认开。
        // 采样数是现有档的 3~4 倍，只对 Android 12+ 生效；档位名带「实验」，嫌卡自己关。
        sec_adv.addView(rowLab);
        dbgAdd(rowLab);

        // 超分档挪进「显示」组（以前在高级区、还要先开开发者菜单才看得见），默认开。
        LinearLayout rowGsr = new LinearLayout(this);
        rowGsr.setOrientation(LinearLayout.HORIZONTAL);
        rowGsr.setGravity(Gravity.CENTER);
        rowGsr.setPadding(0, dp(10), 0, 0);
        Button btnGsr = button(R.drawable.ic_dp_display,
                gsrDefaultOn() ? "超分档：开（实验）" : "超分档：关", v -> {
                    boolean on = !getSharedPreferences("dp_pref", MODE_PRIVATE)
                            .getBoolean("exp_gsr", gsrDefaultOn());
                    getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                            .putBoolean("exp_gsr", on).apply();
                    ((Button) v).setText(on ? "超分档：开（实验）" : "超分档：关");
                    Toast.makeText(this, on
                                    ? "游戏内「滤镜」多一档「超分（实验）」，卡就再关掉"
                                    : "已关掉超分档，游戏内不再出现这一档",
                            Toast.LENGTH_SHORT).show();
                });
        rowGsr.addView(btnGsr);
        sec_layout.addView(rowGsr);
        // 不再 dbgAdd：用户要求「别放那么深」，这一项常驻「显示」组，不用先开高级设置。

        // 设置页顶部「返回主页」
        backBtn = button(R.drawable.ic_dp_home, "← 返回主页", v -> showHome());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        backLp.gravity = Gravity.CENTER_HORIZONTAL;
        backLp.topMargin = 10;
        left.addView(backBtn, backLp);

        // 服务端要先建起来：后面的推流参数回填、密钥状态都挂在它身上
        //（原代码在这里用了还没 new 的 server，一启动就空指针）
        try {
            // 【1.0.8】复用已有服务实例：主界面重建时不能每次 new 一个，
            // 否则新实例挂着内核、旧实例握着端口，副屏只会拿到测试图案。
            server = MjpegServer.obtain(getAssets());

            // 端口：上次改过就用上次的（1024~65535，非法值忽略）
            int savedPort = getSharedPreferences("dp_pref", MODE_PRIVATE)
                    .getInt("port", MjpegServer.PORT);
            if (savedPort >= MjpegServer.PORT_MIN && savedPort <= MjpegServer.PORT_MAX) {
                MjpegServer.PORT = savedPort;
            }
            // T10-1：发帧方式（1 = 原生，2 = 主机 2×），默认 2 保持老行为
            server.setSendScale(getSharedPreferences("dp_pref", MODE_PRIVATE)
                    .getInt("sendScale", 2));

            // 摇杆手感参数：启动读盘，面板改动后落盘
            StickTuning.load(this);
            android.content.SharedPreferences perf = getSharedPreferences("dp_perf", MODE_PRIVATE);
            // 【0.1.279】副屏默认帧率 30 → 60（用户拍板「要 60」）。
            // 老版本已落盘过 fps=30 的，用一次性标记迁移一次；之后抽屉里手动改回 30 不再被覆盖。
            if (!perf.getBoolean("fps60mig", false)) {
                perf.edit().putInt("fps", 60).putBoolean("fps60mig", true).apply();
            }
            server.setPerf(perf.getInt("fps", 60), perf.getInt("q", 70));
            // 【0.1.288 / P0-3】画质档持久化：默认 1 = 清晰（JPEG 92）；2 = 无损 PNG 需手动开
            server.setQGrade(perf.getInt("qg", 1));
            server.setOnSettingsChanged(() -> {
                StickTuning.save(this);
                getSharedPreferences("dp_perf", MODE_PRIVATE).edit()
                        .putInt("fps", server.fps())
                        .putInt("q", server.jpegQuality())
                        .putInt("qg", server.qGrade())
                        .apply();
            });
            // 【0.1.224】/api/settings 的 q：3DS 画质远程切换，落盘到 dp_pref.q3ds（与游戏内 ▣ 画质同一处）
            server.setOnQ3dsChanged(q -> getSharedPreferences("dp_pref", MODE_PRIVATE)
                    .edit().putInt("q3ds", q).apply());
            // 【0.1.226】/api/settings 的 vk：3DS 渲染后端（1=Vulkan 试验 / 0=OpenGL），重载 ROM 生效
            server.setOnVk3dsChanged(v -> getSharedPreferences("dp_pref", MODE_PRIVATE)
                    .edit().putBoolean("vk3ds", v).apply());
            // 【0.1.227】副屏探针落盘：换设备时翻 files/probe.log 就能对比
            server.setOnProbe(s -> appendProbeLog(s));

            // 0.1.193：副屏页里「下载 APK」要发的是自己这份安装包
            try {
                android.content.pm.PackageInfo pi = getPackageManager()
                        .getPackageInfo(getPackageName(), 0);
                long vc = (android.os.Build.VERSION.SDK_INT >= 28)
                        ? pi.getLongVersionCode() : pi.versionCode;
                MjpegServer.setApkInfo(getPackageCodePath(), pi.versionName, vc);
            } catch (Throwable ignored) {
                MjpegServer.setApkInfo(getPackageCodePath(), "", 0);
            }
        } catch (Throwable e) {
            // 这一步失败就把原因写盘并显示在屏幕上，不要再变成「点了图标就没了」
            CrashLog.note("init-server", e);
            bootError = e;
        }

        // ---- 下屏：三层页面（主页 / 游戏库 / 设置）+ 底部导航 ----
        pageSettings = settingsPage;
        homePage = buildHomePage();
        pageLibrary = buildLibraryPage();
        root.addView(settingsPage, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(homePage, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(pageLibrary, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        settingsPage.setVisibility(android.view.View.GONE);
        pageLibrary.setVisibility(android.view.View.GONE);
        loadLastPreview();

        // 下屏外壳：页面区 + 底部导航，整体放进 4:3 的下屏容器
        LinearLayout menuShell = new LinearLayout(this);
        menuShell.setOrientation(LinearLayout.VERTICAL);
        menuShell.setBackgroundColor(Color.BLACK);
        menuShell.addView(root, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        menuShell.addView(buildBottomNav());

        bottomScreen = new android.widget.FrameLayout(this);
        bottomScreen.setBackgroundColor(Color.BLACK);
        bottomInner = new android.widget.FrameLayout(this);
        bottomInner.setBackgroundColor(Color.BLACK);
        bottomInner.addView(menuShell, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        bottomScreen.addView(bottomInner, new android.widget.FrameLayout.LayoutParams(0, 0));

        // ---- 上屏：小游戏 WebView ----
        // 两块屏外层都铺满整屏（黑底），内容各自按画幅居中。
        // 这样被盖住的那块仍然 VISIBLE 且在绘制，WebView 不会因为「看不见」而停止出帧。
        topScreen = new android.widget.FrameLayout(this);
        topScreen.setBackgroundColor(Color.BLACK);
        topInner = new android.widget.FrameLayout(this);
        topInner.setBackgroundColor(Color.BLACK);
        gameWeb = buildGameWeb();
        topInner.addView(gameWeb, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        // 【0.1.278】内置小游戏撤除：上屏原来的菜单/说明/排行浮层不再创建。
        topScreen.addView(topInner, new android.widget.FrameLayout.LayoutParams(0, 0));

        screenHost = new android.widget.FrameLayout(this);
        screenHost.setBackgroundColor(Color.BLACK);
        screenHost.addView(topScreen, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        screenHost.addView(bottomScreen, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));

        // 掌机外壳：屏幕居中，左右黑边放按键
        android.widget.FrameLayout host = new android.widget.FrameLayout(this);
        host.setBackgroundColor(Color.BLACK);
        host.addView(screenHost, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        AdjustBus.load(this);
        // 【0.1.280】「主机手柄模式」两档按键层（padStdLayer / padSimpleLayer）与左上角
        // 「✕ 手柄」退出键整体删除：小游戏撤除后这套键没有任何接收方，留着只是摆设。
        // 全局「显示：上屏/下屏」入口还在设置页「主机与副屏」分区里。
        refreshPadUi();
        setContentView(host);

        // 【0.1.234】冷启动开屏：把「一大屏 + 一小屏联动」那张图铺满，停 0.5s 淡出。
        // 图跟桌面图标同一张；热启动（从后台切回、旋转）不重复闪。
        if (savedInstanceState == null) splashFlash(host);

        // 默认显示下屏（菜单），上屏在后台跑
        bottomScreen.setTranslationZ(2f);
        topScreen.setTranslationZ(1f);

        screenHost.addOnLayoutChangeListener(new android.view.View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(android.view.View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                layoutPocket();
            }
        });
        screenHost.post(this::layoutPocket);

        // WebRTC 改成按需初始化：要建 EGL 上下文和 PeerConnectionFactory，
        // 放在启动路径上既慢又容易在个别机型上崩，等副屏真请求 RTC 时再建。
        // WebRtcBridge.init(...) 现在由 WebRtcBridge.answer() 内部触发。

        // 存档目录：外部私有目录下 saves/，不占存储权限
        java.io.File saveDir = new java.io.File(getExternalFilesDir(null), "saves");
        if (!saveDir.exists()) saveDir.mkdirs();
        EmulatorCore.setSaveDir(saveDir.getAbsolutePath());
        Emulator3DS.setSaveDir(saveDir.getAbsolutePath());
        installSharedFont(saveDir);

        try {
            if (server != null) {
                server.setSaveRoot(saveDir);
                server.start();
                // 【0.1.208】菜单遥控：/api/nav 收到的方向键，回到主线程分给当前焦点
                server.setNavSink(k -> runOnUiThread(() -> dispatchNav(k)));
                refreshKeyInfo();
            }
        } catch (Throwable e) {
            CrashLog.note("init-server-start", e);
            if (bootError == null) bootError = e;
        }

        // 服务已在跑，这时候才拿得到 MjpegServer 实例。
        // 【0.1.280】小游戏链路已彻底删除（MiniGameCore/Mapping/Activity 三文件 + 附件源），
        // 副屏没有 ROM 时显示欢迎页，只有内核真的出帧才会盖掉它。

        // 0.1.111-fix：从 0.1.132 回退后，画质/滤镜的旧偏好会带过来。
        // qnds/q3ds 被调到 3~4、抗锯齿 4x 时，单帧回读要几十毫秒 —— 主机卡、
        // 副屏等不到首帧就会一直「连接中」。这里一次性复位到能跑的默认，之后用户可再调。
        android.content.SharedPreferences dpFix = getSharedPreferences("dp_pref", MODE_PRIVATE);
        if (!dpFix.getBoolean("fix111f", false)) {
            dpFix.edit()
                    .putInt("qnds", 2)
                    .putInt("q3ds", 1)
                    .putInt("aa3ds", 0)
                    .putInt("filternds", 0)     // 关滤镜：先保帧率，想要锐利再手动开
                    .putBoolean("fix111f", true)
                    .apply();
        }

        // 3DS 内部渲染倍率读回上次设定，同时给按钮刷文案
        int q3 = getSharedPreferences("dp_pref", MODE_PRIVATE).getInt("q3ds", 1);
        Emulator3DS.setQuality(q3);
        // 【0.1.279】一次性把 vk3ds 迁到 Vulkan：老版本里它是「试验后端」、默认关，
        // 落盘的 false 不是用户的选择，直接覆盖一次；迁移后用户再切回 GL 不会被改回去。
        android.content.SharedPreferences dpvk = getSharedPreferences("dp_pref", MODE_PRIVATE);
        if (!dpvk.getBoolean("vkdefmig", false)) {
            dpvk.edit().putBoolean("vk3ds", true).putBoolean("vkdefmig", true).apply();
        }
        // 【0.1.279】3DS 渲染后端默认改为 Vulkan（用户拍板）：同一 ROM 实测 Vulkan 片头 60.0fps·14.8ms，
        // GL 关卡内只有 39.6fps·21.5ms。库装不上 / 设备缺 libvulkan 时 Emulator3DS 自己退回 GLES。
        Emulator3DS.setVulkan(getSharedPreferences("dp_pref", MODE_PRIVATE).getBoolean("vk3ds", true));
        // 0.1.93：纹理滤镜改成六档直传。老版本只存了 tex3ds 的 0/1（双三次/最近邻），
        // 这里做一次迁移，映射到新枚举 2/0，之后以 tex3dsf 为准。
        android.content.SharedPreferences pref93 = getSharedPreferences("dp_pref", MODE_PRIVATE);
        int tf93 = pref93.getInt("tex3dsf", -2);
        if (tf93 == -2) {
            // 【0.1.236】默认落到「最近邻(0)」：双三次会把点阵字一起软化，是「倍率上去反而糊」的主因。
            tf93 = 0;
            pref93.edit().putInt("tex3dsf", tf93).apply();
        }
        // 【0.1.236】老默认迁移把所有人写成了双三次(2)，一次性改回最近邻；之后用户自己选的滤镜不再覆盖
        if (!pref93.getBoolean("tf236", false)) {
            if (tf93 == 2) {
                tf93 = 0;
                pref93.edit().putInt("tex3dsf", 0).apply();
            }
            pref93.edit().putBoolean("tf236", true).apply();
        }
        Emulator3DS.setTextureFilter(tf93);
        Emulator3DS.setUiSharp(0);
        EmulatorCore.setQuality(getSharedPreferences("dp_pref", MODE_PRIVATE).getInt("qnds", 2));
        // 0.1.111-fix3：NDS 帧源上下颠倒由像素层统一翻正（主机 + 副屏同时生效）
        EmulatorCore.setFrameFlipV(getSharedPreferences("dp_pref", MODE_PRIVATE)
                .getBoolean("ndsflipv", true));
        Emulator3DS.setAA(getSharedPreferences("dp_pref", MODE_PRIVATE).getInt("aa3ds", 0));
        Emulator3DS.setScreenRotate(getSharedPreferences("dp_pref", MODE_PRIVATE).getInt("rot3ds", 3));
        Emulator3DS.setScreenFlip(getSharedPreferences("dp_pref", MODE_PRIVATE).getBoolean("flip3ds", false));
        updateQualityBtn();

        // ROM 自动载入往后挪 1.5 秒：先让界面画出来、服务端口开好。
        // 这样万一载入内核时进程挂了，现象是「界面出来一下再退」，能直接区分
        // 是「启动就死」还是「载入内核才死」；两种情况排查方向完全不同。
        //
        // 安全启动：上次载入没走完（进程被内核崩掉）就跳过自动载入，
        // 否则每次开 App 都在 1.5 秒后重演崩溃，用户连导出日志的按钮都点不到。
        BootTrace.stage(this, "boot:onCreate 完成，romLoaded=" + romLoaded);
        autoLoadEnabled = getSharedPreferences("dp_pref", MODE_PRIVATE).getBoolean("autoLoad", false);
        updateAutoLoadBtn();
        if (BootTrace.crashedWhileLoading(this)) {
            String what = BootTrace.inflightWhat(this).trim();
            BootTrace.stage(this, "boot:跳过自动载入（上次载入「" + what + "」未完成）");
            // 上次把进程搞死了，就别再自动重演一次
            autoLoadEnabled = false;
            getSharedPreferences("dp_pref", MODE_PRIVATE).edit().putBoolean("autoLoad", false).apply();
            updateAutoLoadBtn();
            Toast.makeText(this, "上次载入「" + what + "」时进程被系统杀掉，已关掉自动载入。\n点「导出崩溃记录」把日志发出来",
                    Toast.LENGTH_LONG).show();
            status.setText("已跳过自动载入（上次停在：" + what + "）\n"
                    + "最后几步：\n" + BootTrace.tail(this, 6)
                    + "\n点「导出崩溃记录」可取完整日志；点「选 ROM 文件」可手动再试一次。");
        } else if (autoLoadEnabled) {
            handler.postDelayed(() -> {
                try {
                    loadInitialRom();
                } catch (Throwable e) {
                    CrashLog.note("load-initial-rom", e);
                    status.setText("载入初始 ROM 出错：" + e);
                }
            }, 1500);
        } else {
            BootTrace.stage(this, "boot:自动载入已关闭，停在主界面");
        }

        if (bootError != null) {
            status.setText("启动阶段出错：" + bootError.getClass().getSimpleName()
                    + "：" + String.valueOf(bootError.getMessage())
                    + "\n崩溃记录已写到 Android/data/io.dualpane.app/files/ 下："
                + "真崩溃是 crash-*.txt，运行现场的例行记录是 note-*.txt");
        }
        handler.post(updateLoop);

        // 【1.0.4】首次启动引导：等开屏图淡出之后再弹，别和 splash 抢注意力
        if (savedInstanceState == null) host.postDelayed(this::maybeShowGuide, 1100);
    }

    // ─────────────────────── 首次启动引导（1.0.4） ───────────────────────
    // 定位是「双屏游戏的两块屏分到两台设备上」，但新装后第一眼只有一台黑屏手机：
    // 不知道要先去放 ROM，也不知道第二块屏从哪连。这里用一屏图文说清四件事，
    // 不做分步遮罩——能一眼看完的就别拦着人。

    private void maybeShowGuide() {
        if (!freshInstall) return;   // 升级用户不打扰，设置页有「使用引导」入口
        if (getSharedPreferences("dp_pref", MODE_PRIVATE).getBoolean("guideSuppressed", false)) return;
        showGuide();
    }

    /** 设置页「使用引导」常驻入口，任何时候都能重看。 */
    private void showGuide() {
        final android.app.Dialog dlg = new android.app.Dialog(this);
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(UI_BG);
        box.setPadding(dp(28), dp(16), dp(28), dp(12));

        // 横屏只有 360dp 高，标题单独占一行太浪费：标题和一句话说明并排。
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, 0, 0, dp(6));

        TextView title = new TextView(this);
        title.setText("两块屏，分开摆");
        title.setTextColor(UI_TEXT);
        title.setTextSize(19f);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        head.addView(title);

        TextView sub = new TextView(this);
        sub.setText("上屏是游戏画面，下屏是地图和触摸。把下屏交给身边第二台设备。");
        sub.setTextColor(UI_MUTED);
        sub.setTextSize(12.5f);
        sub.setPadding(dp(14), 0, 0, 0);
        head.addView(sub, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(head);

        // 【1.0.7 #221】密钥放在最上面：这条是"能不能跑起来"的前提，藏在底部要滚才看得到等于没说。
        TextView keyTip = new TextView(this);
        keyTip.setText("装加密 .cia / 跑加密游戏要密钥：设置页开「高级设置」→「导入密钥」，"
                + "选自己主机的 aes_keys.txt。未加密 .3ds / .cci 不用管这条。");
        keyTip.setTextColor(UI_ACCENT);
        keyTip.setTextSize(12f);
        keyTip.setPadding(0, dp(6), 0, 0);
        box.addView(keyTip);

        // 2×2 平铺：横屏一屏看完，不用滚。
        box.addView(guideRow(
                guideStep("1", "先放游戏",
                        "设置页「游戏」组选 ROM 目录，或「从目录选择」挑单个文件。ROM 需自备。"),
                guideStep("2", "接第二块屏",
                        "「副屏与联机」里扫码，或浏览器输 http://主机IP:8080/ ，同一 Wi-Fi。")));
        box.addView(guideRow(
                guideStep("3", "连上怎么分工",
                        "本机只画上屏（不走网络，无延迟），下屏自动投给副屏。"),
                guideStep("4", "没有副屏也能玩",
                        "布局切「A 双屏并排」或「掌机」，两块屏都摆在本机。")));

        TextView footTip = new TextView(this);
        footTip.setText("想直接用副屏设备点下屏：设置页打开「副机接管下屏」。");
        footTip.setTextColor(UI_MUTED);
        footTip.setTextSize(12f);
        footTip.setPadding(0, dp(8), 0, 0);
        box.addView(footTip);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setPadding(dp(28), dp(10), dp(28), dp(12));

        final android.widget.CheckBox cb = new android.widget.CheckBox(this);
        cb.setText("下次不再提示");
        cb.setTextColor(UI_MUTED);
        cb.setTextSize(13f);
        cb.setButtonTintList(android.content.res.ColorStateList.valueOf(UI_ACCENT));
        bottom.addView(cb, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        bottom.addView(button("知道了", v -> {
            if (cb.isChecked()) {
                getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                        .putBoolean("guideSuppressed", true).apply();
            }
            dlg.dismiss();
        }));
        // 【1.0.7 #221】加密钥说明后内容变高，横屏 360dp 装不下、底部「知道了」会被裁掉。
        // 结构改成「可滚内容区 + 固定底部条」，窗口高度取屏高的 88%，按钮永远点得到。
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(UI_BG);

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(box, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT));
        root.addView(sv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(bottom, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        dlg.setContentView(root);
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(UI_BG));
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = Math.round(getResources().getDisplayMetrics().widthPixels * 0.72f);
            lp.height = Math.round(getResources().getDisplayMetrics().heightPixels * 0.94f);
            lp.gravity = Gravity.CENTER;
            w.setAttributes(lp);
        }
        dlg.show();
    }

    /** 引导里的一条：左侧序号圆点 + 右侧标题与说明。 */
    private LinearLayout guideStep(String no, String head, String body) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);
        row.setPadding(0, dp(3), 0, dp(3));

        TextView badge = new TextView(this);
        badge.setText(no);
        badge.setTextSize(13f);
        badge.setTextColor(Color.parseColor("#0E1116"));
        badge.setGravity(Gravity.CENTER);
        badge.setTypeface(null, android.graphics.Typeface.BOLD);
        android.graphics.drawable.GradientDrawable oval =
                new android.graphics.drawable.GradientDrawable();
        oval.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        oval.setColor(UI_ACCENT);
        badge.setBackground(oval);
        row.addView(badge, new LinearLayout.LayoutParams(dp(24), dp(24)));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(12), 0, 0, 0);

        TextView h = new TextView(this);
        h.setText(head);
        h.setTextColor(UI_TEXT);
        h.setTextSize(15f);
        h.setTypeface(null, android.graphics.Typeface.BOLD);
        col.addView(h);

        TextView b = new TextView(this);
        b.setText(body);
        b.setTextColor(UI_MUTED);
        b.setTextSize(13f);
        b.setLineSpacing(dp(3), 1f);
        b.setPadding(0, dp(3), 0, 0);
        col.addView(b);

        row.addView(col, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    /** 引导里并排两条，左条不能为空。 */
    private LinearLayout guideRow(android.view.View left, android.view.View right) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBaselineAligned(false);
        row.setPadding(0, dp(7), 0, dp(7));
        row.addView(left, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        if (right != null) {
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            rp.leftMargin = dp(20);
            row.addView(right, rp);
        }
        return row;
    }

    /**
     * 副机模式：这块屏不当主机，改成连另一台手机（全屏 WebView 打开主机页面）。
     * 主机地址记在 dp_client 里，下次直接回填；填错也能改，不用重装。
     */
    private void connectAsClient() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setSingleLine(true);
        input.setText(ClientActivity.host(this));
        input.setHint("主机地址，不填就扫描局域网");

        new AlertDialog.Builder(this)
                .setTitle("副机模式：连接哪台主机")
                .setView(input)
                .setPositiveButton("连接", (d, w) -> {
                    String host = input.getText().toString().trim();
                    ClientActivity.setHost(this, host);   // 空着也记下来，进去还能扫
                    Intent it = new Intent(this, ClientActivity.class);
                    if (!host.isEmpty()) {
                        it.putExtra(ClientActivity.EXTRA_URL, ClientActivity.buildUrl(host));
                    }
                    // 进副机模式后本机就当显示器用，先松掉音频与内核占的内存
                    audio.stop();
                    releaseEmulator();
                    refreshRomText();
                    startActivity(it);
                })
                .setNeutralButton("扫描局域网", (d, w) -> scanClients())
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 【0.1.305】副机模式不再要求手输 IP：扫本机所在 /24 网段的 8080，
     * 拿 /api/time 握手（0.1.138 起就有，老主机也认得出来），列出真的活着的主机。
     */
    private void scanClients() {
        Toast.makeText(this, "正在扫描局域网…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final java.util.List<ClientActivity.Peer> hits = ClientActivity.scanHosts();
            runOnUiThread(() -> {
                if (hits.isEmpty()) {
                    Toast.makeText(this,
                            "没扫到设备：确认对方装着 DualPane、两台设备连同一个 Wi-Fi",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle("找到 " + hits.size() + " 台设备")
                        .setItems(ClientActivity.labels(hits), (d, i) -> {
                            String host = hits.get(i).host();
                            ClientActivity.setHost(this, host);
                            Intent it = new Intent(this, ClientActivity.class);
                            it.putExtra(ClientActivity.EXTRA_URL, ClientActivity.buildUrl(host));
                            audio.stop();
                            releaseEmulator();
                            refreshRomText();
                            startActivity(it);
                        })
                        .setNegativeButton("取消", null)
                        .show();
            });
        }, "dp-scan").start();
    }

    /**
     * 【0.1.209】纯手柄：这块屏不当主机也不当副屏，只发按键。
     *
     * 场景是"电视跑游戏，手机当手柄"：手机上不必再开浏览器、不必输入网址，
     * 进这个 Activity 就是一套整屏手柄，退出自动松键。
     */
    private void connectAsPad() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setSingleLine(true);
        String last = PadClientActivity.host(this);
        input.setText(last.isEmpty() ? (localIp() + ":" + MjpegServer.PORT) : last);
        input.setHint("主机地址，如 192.168.1.8:8080");

        new AlertDialog.Builder(this)
                .setTitle("原生副屏：连哪台主机")
                .setMessage("本机只拉画面 + 发按键、不跑内核。连上后顶栏可切上屏/下屏/双屏，"
                        + "长按「屏」那颗切 30/60fps。画面走原生渲染，跟系统 WebView 版本无关。")
                .setView(input)
                .setPositiveButton("开始", (d, w) -> {
                    String host = input.getText().toString().trim();
                    if (host.isEmpty()) {
                        Toast.makeText(this, "地址不能为空", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (!host.contains(":")) host = host + ":" + MjpegServer.PORT;
                    int slot = PadClientActivity.slot(this);
                    PadClientActivity.save(this, host, slot);
                    Intent it = new Intent(this, PadClientActivity.class);
                    it.putExtra(PadClientActivity.EXTRA_HOST, host);
                    it.putExtra(PadClientActivity.EXTRA_SLOT, slot);
                    startActivity(it);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 0.1.194：推流诊断。只读不改——「连不上 / 连上没画面 / 一会儿断」时先看这个：
     * 模拟时钟跳数涨不涨（内核在不在跑）、编码耗时、帧龄、连接进出与回收原因。
     */
    private void showStreamDiag() {
        final String text = MjpegServer.diagText();
        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12f);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(6), dp(6), dp(6), dp(6));
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("推流诊断")
                .setView(sv)
                .setPositiveButton("复制", (d, w) -> {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(
                            android.content.ClipData.newPlainText("dualpane-diag", text));
                    Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 现代化按钮：圆角卡片 + 深色渐变底 + 描边，所有页面统一走这里（0.1.77）
     *  【0.1.327】C 方案栅格化：统一 44dp 行高（正好过触控下限），文字 13sp 不变，
     *  外边距一律 4dp —— 以前这里是 5/3 混着来，同一屏里按钮缝宽窄不一。 */
    private Button button(String text, android.view.View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13f);
        b.setTextColor(UI_TEXT);
        b.setAllCaps(false);
        b.setMinHeight(dp(44));
        b.setMinWidth(0);
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        b.setOnClickListener(listener);
        // 【0.1.208】菜单遥控：Button 本来就可聚焦，但触摸模式下 requestFocus 会被拒，
        // 所以额外打开 focusableInTouchMode，遥控才能从屏幕上"接管"焦点。
        b.setFocusable(true);
        b.setFocusableInTouchMode(true);
        android.graphics.drawable.StateListDrawable sld = new android.graphics.drawable.StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, cardBg("#2B2411", "#211B0C"));
        // 焦点态必须比常态明显，否则遥控时看不出选中了哪一项
        sld.addState(new int[]{android.R.attr.state_focused}, cardBg("#35301A", "#28240F"));
        sld.addState(new int[]{}, cardBg("#1B222B", "#151A21"));
        b.setBackground(sld);
        // 【0.1.319】只在「非触摸」入射时滚到可见：手指点按钮也会顺带拿到焦点，
        // 若这时去滚 ScrollView，父容器会把这次点击判成滑动并取消 —— 表现就是
        // 按钮只亮一下、onClick 不触发（设置页所有按钮都点不动的成因）。
        b.setOnFocusChangeListener((v, has) -> {
            if (has && !v.isInTouchMode()) scrollIntoView(v);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(4), dp(2), dp(4), dp(2));
        b.setLayoutParams(lp);
        return b;
    }

    /** 【0.1.327】标题行上的「胶囊」：比卡片按钮矮一档、字小一号、文字走次要色。
     *  高级设置/全部展开这类是相对低频的开关，不该跟正文按钮一个体量。 */
    private Button chip(Button b) {
        b.setTextSize(12f);
        b.setMinHeight(dp(34));
        b.setPadding(dp(8), dp(3), dp(8), dp(3));
        b.setTextColor(UI_MUTED);
        return b;
    }

    /** 【0.1.327】状态按钮统一画法：图标 + 文案，开=图标上金、关=图标转灰。
     *  以前有的状态按钮带图标、有的是纯文字（「自动载入：开」光秃秃一颗），同一屏里两种长相。 */
    private void setStateLabel(Button b, int icon, String text, boolean on) {
        if (b == null) return;
        b.setText(iconLabel(icon, text, on ? UI_ACCENT : UI_MUTED, 13));
    }

    /** 自动载入那颗的文案（开/关两处以上要同步，收成一个入口） */
    private void updateAutoLoadBtn() {
        setStateLabel(autoLoadBtn, R.drawable.ic_dp_save,
                autoLoadEnabled ? "自动载入：开" : "自动载入：关", autoLoadEnabled);
    }

    /** 【0.1.327】PS1 BIOS 状态行：有 BIOS 走绿、没 BIOS（HLE 兜底）走橙，别再用居中灰小字 */
    private void refreshPs1BiosText() {
        if (ps1BiosText == null) return;
        boolean has = Ps1Bios.has();
        ps1BiosText.setText("PS1 BIOS：" + Ps1Bios.status());
        ps1BiosText.setTextColor(has ? UI_OK : UI_WARN);
    }

    /** 【0.1.328】当前屏宽（dp）。所有"几列、多宽"的判断都从这一个数出，不再写死。 */
    private float widthDp() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return dm.widthPixels / dm.density;
    }

    /**
     * 【0.1.328】菜单实际可用宽度（像素）。
     * 坑在这里：菜单不是铺满全屏，而是渲染在 4:3 的「下屏」容器里（见 layoutPocket/placeInner）——
     * 设备 2400×1080 上这个容器只有 1248px 宽（约 416dp），屏宽 800dp 是它的 2 倍。
     * 所以任何"几列"的判断都必须量容器，量屏幕会把 416dp 当成 800dp，三列直接挤在一起。
     */
    private int contentWidthPx() {
        if (settingsContent != null && settingsContent.getWidth() > 0) return settingsContent.getWidth();
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = dm.widthPixels, h = dm.heightPixels;
        int pad = Math.max(dp(146), Math.round(w * 0.2f));
        int midW = Math.max(dp(120), w - pad * 2);
        return Math.min(midW, Math.round(h * 4f / 3f));
    }

    private float contentWidthDp() {
        return contentWidthPx() / getResources().getDisplayMetrics().density;
    }

    /** 【0.1.328】设置页内容限宽：宽屏上内容最宽 760dp、两侧留白；窄屏侧边为 0（原行为）。 */
    private void applyContentLayoutWidth() {
        if (settingsContent == null) return;
        float w = contentWidthDp();
        int side = w > 760f ? (int) ((w - 760f) / 2f * getResources().getDisplayMetrics().density) : 0;
        settingsContent.setPadding(side, 0, side, 0);
    }

    /** 【0.1.328】每行放几颗：按菜单容器宽度分档 —— 窄(<380dp)两列 / 常规三列 / 宽(>600dp)四列 */
    private int cellsPerRow() {
        float w = contentWidthDp();
        if (w < 380f) return 2;
        if (w > 600f) return 4;
        return 3;
    }

    /** 一组栅格：单元格视图 + 已生成的行 + 一个 0 高度的占位标记（0.1.328）
     *  重排是"摘掉旧行再加回来"，没有标记就只会 append 到父容器末尾，
     *  把后面的分区头/说明行全顶到前面。标记是建布局时插进去的稳定锚点，行一律插在它前面。 */
    private static final class GridGroup {
        LinearLayout parent;
        int topDp;
        final java.util.List<android.view.View> cells = new java.util.ArrayList<>();
        final java.util.List<LinearLayout> rows = new java.util.ArrayList<>();
        int cols;
        android.view.View mark;
    }

    private final java.util.List<GridGroup> gridGroups = new java.util.ArrayList<>();

    /** 【0.1.327】单颗按钮占满整行的参数：以前 wrap 宽度居中，一颗按钮又窄又孤零零，点起来也小。
     *  【0.1.328】高度改「至少 44dp、可随字号长高」：系统字号调到 1.3 倍时定高会把字裁掉。 */
    private LinearLayout.LayoutParams fullCell() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(4), dp(2), dp(4), dp(2));
        return lp;
    }

    /** 设置页一行：横向、顶部留白走 dp（以前这里是 setPadding(0,10,0,0) 的裸 px） */
    private LinearLayout settingsRow(int topDp) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.setPadding(0, dp(topDp), 0, 0);
        return row;
    }

    /** 【0.1.327/0.1.328】把按钮铺成等宽格子：列数按容器宽度自动分，超出的自己起新行。 */
    private void gridRows(LinearLayout parent, int topDp, android.view.View... cells) {
        GridGroup g = new GridGroup();
        g.parent = parent;
        g.topDp = topDp;
        java.util.Collections.addAll(g.cells, cells);
        // 先立一个 0 高度标记，之后所有行都插在它前面，位置不会跑到分区末尾
        g.mark = new android.view.View(this);
        g.mark.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0));
        gridGroups.add(g);
        layGrid(g);
        parent.addView(g.mark);
    }

    /** 按当前列数把一组单元格重新铺一遍（先摘旧行，再按标记位置插回去） */
    private void layGrid(GridGroup g) {
        for (LinearLayout old : g.rows) {
            old.removeAllViews();
            g.parent.removeView(old);
        }
        g.rows.clear();
        int per = cellsPerRow();
        g.cols = per;
        LinearLayout row = null;
        int inRow = 0;
        for (android.view.View v : g.cells) {
            if (v.getParent() instanceof android.view.ViewGroup) {
                ((android.view.ViewGroup) v.getParent()).removeView(v);
            }
            if (row == null || inRow >= per) {
                row = settingsRow(inRow == 0 ? g.topDp : 6);
                if (g.mark != null && g.mark.getParent() == g.parent) {
                    g.parent.addView(row, g.parent.indexOfChild(g.mark));
                } else {
                    g.parent.addView(row);
                }
                g.rows.add(row);
                inRow = 0;
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp(4), dp(2), dp(4), dp(2));
            row.addView(v, lp);
            inRow++;
        }
        // 【0.1.328】收尾：一行只有一颗时不铺满整行（满行会变成横幅，和栅格节奏打架），
        // 补一个等宽空白撑到半宽，左对齐
        if (row != null && inRow == 1 && per >= 2) {
            android.view.View gap = new android.view.View(this);
            row.addView(gap, new LinearLayout.LayoutParams(0, 1, 1f));
        }
    }

    /** 容器宽度变了（换设备/外接显示器/改显示大小）→ 列数跟着变，就地重排，不用重进 Activity */
    private void relayoutGridsIfNeeded() {
        int per = cellsPerRow();
        for (GridGroup g : gridGroups) {
            if (g.cols != per) layGrid(g);
        }
        applyContentLayoutWidth();
    }

    /** 兼容旧调用点：单行版（不换行，调用方自己保证颗数） */
    private void addCells(LinearLayout row, android.view.View... cells) {
        for (android.view.View v : cells) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp(4), dp(2), dp(4), dp(2));
            row.addView(v, lp);
        }
    }

    /** 【1.0.2】带图标的设置项按钮：文案前塞一枚 ImageSpan，和宫格/导航同一套画法。
     *  图标跟着文字走，居中排布时也不会像 setCompoundDrawables 那样和文字分家。 */
    private Button button(int iconRes, String text, android.view.View.OnClickListener listener) {
        Button b = button(text, listener);
        b.setText(iconLabel(iconRes, text, UI_ACCENT, 14));
        // 图标已经占了左侧空间，左右内边距各收 2dp，一屏能多放一颗
        b.setPadding(dp(8), dp(6), dp(9), dp(6));
        return b;
    }

    /** 卡片背景工厂：圆角 + 描边 + 上下渐变，供按钮/导航复用 */
    private android.graphics.drawable.Drawable cardBg(String top, String bottom) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.parseColor(top), Color.parseColor(bottom)});
        g.setCornerRadius(dp(10));
        g.setStroke(dp(1), UI_BORDER);
        return g;
    }

    /** 主页唯一的主操作：琥珀实心，深色字，和次要卡片拉开层级。 */
    private Button primaryButton(String text, android.view.View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(16f);
        b.setTextColor(Color.parseColor("#201704"));
        b.setAllCaps(false);
        b.setMinHeight(dp(44));
        b.setOnClickListener(listener);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setCornerRadius(dp(12));
        g.setColor(UI_ACCENT);
        b.setBackground(g);
        return b;
    }

    /**
     * 统一图标入口（1.0.1 UI 美化）：res/drawable/ic_dp_* 是纯描边矢量，
     * 源色恒为白，实际颜色一律由这里染色，尺寸也在这里收敛，
     * 免得同一种图标在不同页面出现三种大小/三种黄。
     */
    private android.graphics.drawable.Drawable dpIcon(int resId, int color, float sizeDp) {
        android.graphics.drawable.Drawable d = getResources().getDrawable(resId, getTheme());
        if (d == null) return null;
        d = d.mutate();
        d.setTint(color);
        int px = dp(sizeDp);
        // bounds 必须在这里设：Button/TextView 用 setCompoundDrawables 时按 bounds 摆，
        // 不设就会退回 vector 自带的 24dp intrinsic，三个并排的宫格按钮会被撑爆。
        d.setBounds(0, 0, px, px);
        return d;
    }

    /**
     * 图标 + 文字排成一段（1.0.1 UI 美化）。
     *
     * 为什么不用 setCompoundDrawables：Button 默认 gravity=center 时，文字会单独居中、
     * drawable 却仍贴 padding 左边界，两者之间空出一大块（_i1.png 里"游戏库"就是这问题）。
     * 把图标做成 ImageSpan 塞进文本，图标和文字就成了同一段，居中/靠左都天然一致。
     */
    private CharSequence iconLabel(int iconRes, String text, int color, float iconDp) {
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder(" ");
        android.graphics.drawable.Drawable d = dpIcon(iconRes, color, iconDp);
        if (d != null) {
            sb.setSpan(new android.text.style.ImageSpan(
                            d, android.text.style.ImageSpan.ALIGN_BASELINE),
                    0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        sb.append("  ").append(text);
        return sb;
    }

    /** 宫格入口：矢量图标 + 文案（1.0.1 起不再用几何字符当图标）。 */
    private Button tileButton(int iconRes, String label,
                              android.view.View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(iconLabel(iconRes, label, UI_ACCENT, 16));
        b.setTextSize(13f);
        b.setTextColor(UI_TEXT);
        b.setAllCaps(false);
        b.setMinHeight(dp(36));
        b.setPadding(dp(10), dp(5), dp(10), dp(5));
        b.setGravity(Gravity.CENTER);
        b.setOnClickListener(listener);
        android.graphics.drawable.StateListDrawable sld =
                new android.graphics.drawable.StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, cardBg("#3A2E12", "#2E240D"));
        sld.addState(new int[]{}, cardBg("#1C2128", "#161B22"));
        b.setBackground(sld);
        return b;
    }

    /** 底部导航栏：主页 / 游戏库 / 设置，常驻三栏 */
    private View buildBottomNav() {
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(UI_BG);
        nav.setPadding(dp(6), dp(6), dp(6), dp(6));
        navHome = navBtn(R.drawable.ic_dp_home, "主页", v -> showHome());
        navLibrary = navBtn(R.drawable.ic_dp_library, "游戏库", v -> showLibrary());
        navSettings = navBtn(R.drawable.ic_dp_settings, "设置", v -> showSettings());
        for (Button b : new Button[]{navHome, navLibrary, navSettings}) {
            nav.addView(b, new LinearLayout.LayoutParams(0, dp(46), 1f));
        }
        updateNav(0);
        return nav;
    }

    private Button navBtn(int iconRes, String text, android.view.View.OnClickListener tap) {
        Button b = new Button(this);
        // 底部栏只有 46dp 高，图标压到 15dp 才不会把文字挤出去
        b.setText(iconLabel(iconRes, text, UI_TEXT, 15));
        b.setTextSize(14f);
        b.setTextColor(UI_TEXT);
        b.setAllCaps(false);
        b.setGravity(Gravity.CENTER);
        b.setOnClickListener(tap);
        return b;
    }

    /** index: 0主页 1游戏库 2设置 */
    private void updateNav(int index) {
        Button[] all = {navHome, navLibrary, navSettings};
        for (int i = 0; i < all.length; i++) {
            if (all[i] == null) continue;
            android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
            g.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
            g.setColor(i == index ? NAV_ON : NAV_OFF);
            g.setCornerRadius(dp(8));
            g.setStroke(dp(1), i == index ? UI_ACCENT : UI_BORDER);
            all[i].setBackground(g);
        }
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent ev) {
        // 【0.1.280】小游戏撤除：方向键 / ABXY 不再转给网页小游戏，全部还给系统。
        // 0.1.252 之后只要「显示：上屏」，padMapping 那一支就会把方向键吞掉，
        // 菜单和焦点动不了 —— 这就是「物理手柄方向键被吞」的根，随小游戏一起删掉。
        int code = ev.getKeyCode();
        boolean down = ev.getAction() == android.view.KeyEvent.ACTION_DOWN;
        // 手柄的 A 键在 Android 里不会自动点焦点控件（只有方向键中点/回车会），这里补一刀；
        // B 键当返回用，和触屏的返回一致。
        if (down && (code == android.view.KeyEvent.KEYCODE_BUTTON_A
                || code == android.view.KeyEvent.KEYCODE_BUTTON_1)) {
            android.view.View f = getCurrentFocus();
            if (f != null && f.isClickable()) { f.performClick(); return true; }
        }
        if (down && code == android.view.KeyEvent.KEYCODE_BUTTON_B) {
            onBackPressed();
            return true;
        }
        return super.dispatchKeyEvent(ev);
    }

    // ============================================================
    // 0.1.81 掌机结构：上屏小游戏 + 下屏菜单 + 两侧按键区
    // ============================================================

    /** 上屏 WebView：加载彩蛋小游戏，并注册成副屏的「上屏」帧源 */
    private android.webkit.WebView buildGameWeb() {
        android.webkit.WebView web = new android.webkit.WebView(this);
        android.webkit.WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            ws.setMixedContentMode(android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        web.setBackgroundColor(Color.BLACK);
        web.setWebViewClient(new android.webkit.WebViewClient() {
            @Override
            public void onPageFinished(android.webkit.WebView v, String url) {
                // 【0.1.278】内置小游戏彻底撤除：上屏改成待机页，不再有小游戏那套
                // 「页面就绪 → 静默开局 → 弹难度」的链路。
                gameReady = true;
            }
        });
        web.loadUrl("file:///android_asset/standby.html");
        return web;
    }

    /** 屏幕摆位：左右各留一段黑边给按键，屏幕按画幅等比居中 */
    private void layoutPocket() {
        if (screenHost == null) return;
        int W = screenHost.getWidth();
        int H = screenHost.getHeight();
        if (W <= 0 || H <= 0) return;
        // 【0.1.205】按键变大后两侧要跟着放宽，否则简易档的 A/B 会盖到中间画面上
        padWidth = Math.max(dp(146), Math.round(W * 0.2f));
        placeInner(bottomInner, 4f / 3f, W, H);
        placeInner(topInner, 5f / 3f, W, H);
    }

    private void placeInner(android.view.View v, float ar, int W, int H) {
        if (v == null) return;
        int midW = Math.max(dp(120), W - padWidth * 2);
        int w = Math.min(midW, Math.round(H * ar));
        int h = Math.max(dp(80), Math.round(w / ar));
        android.widget.FrameLayout.LayoutParams lp =
                (android.widget.FrameLayout.LayoutParams) v.getLayoutParams();
        if (lp == null) lp = new android.widget.FrameLayout.LayoutParams(w, h);
        lp.width = w;
        lp.height = h;
        lp.gravity = Gravity.CENTER;
        v.setLayoutParams(lp);
    }

    /** 切上屏 / 下屏：只改层级，两块屏都保持可见持续绘制 */
    private void switchScreen() {
        showingTop = !showingTop;
        if (showingTop) {
            topScreen.setTranslationZ(2f);
            bottomScreen.setTranslationZ(1f);
        } else {
            bottomScreen.setTranslationZ(2f);
            topScreen.setTranslationZ(1f);
        }
        // 【0.1.278】内置小游戏撤除后，切屏只换层级，不再触发「进小游戏 / 弹难度」。
        // 【0.1.280】按钮文字刷新统一走 refreshPadUi（原来那套 padHint/padSwitchBtn 已删）。
        refreshPadUi();
    }

    /**
     * 【0.1.207】中枢模式开关。
     *
     * 这个开关不改主机自己的行为（主机照旧能开游戏、能推流），它只是告诉副屏
     * "/api/state.hub = true"：主机此刻是中枢，别按 0.1.204 那条"没载 ROM 就待在小游戏里"
     * 的判据处理，该切哪块屏就切哪块。真正的画面在电视/副屏本地跑。
     */
    private void toggleHubMode() {
        hubMode = !hubMode;
        if (server != null) server.setHub(hubMode);
        refreshPadUi();
        KeyPadLayout.shortToast(this, hubMode
                ? "中枢模式：开 · 电视/副屏打开浏览器本地跑游戏，按键从这里转发"
                : "中枢模式：关");
    }

    // ---- 【0.1.208】菜单遥控：手机发 up/down/left/right/ok/back，主机照着搬焦点 ----

    /** 焦点项滚进可视区。Button 在 ScrollView 里，不主动滚的话遥控会"选到看不见的项" */
    private void scrollIntoView(android.view.View v) {
        android.graphics.Rect r = new android.graphics.Rect();
        v.getDrawingRect(r);
        v.requestRectangleOnScreen(r, false);
    }

    /** 收集当前屏幕上所有"能点又能聚焦"的可见项，按布局顺序（就是视觉上的从上到下） */
    private void collectNavTargets(android.view.View v, java.util.List<android.view.View> out) {
        if (v == null || v.getVisibility() != android.view.View.VISIBLE) return;
        if (v.isFocusable() && v.isClickable()) out.add(v);
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectNavTargets(g.getChildAt(i), out);
        }
    }

    /**
     * 遥控落地：不依赖 Android 的方向键分发（触摸模式下有各种边角），
     * 自己按"顺序表"搬焦点，行为可预期：↑/← 上一项、↓/→ 下一项、OK 执行当前项。
     */
    private void dispatchNav(String k) {
        if ("back".equals(k)) {
            KeyPadLayout.shortToast(this, "菜单遥控：已在菜单");
            return;
        }
        java.util.List<android.view.View> list = new java.util.ArrayList<>();
        collectNavTargets(getWindow().getDecorView(), list);
        if (list.isEmpty()) return;
        int idx = list.indexOf(getCurrentFocus());
        if ("ok".equals(k)) {
            if (idx < 0) {
                list.get(0).requestFocus();
                scrollIntoView(list.get(0));
                KeyPadLayout.shortToast(this, "遥控已接管 · ↑↓ 选项，OK 执行");
                return;
            }
            list.get(idx).performClick();
            return;
        }
        int step = ("down".equals(k) || "right".equals(k)) ? 1 : -1;
        int next = idx < 0 ? (step > 0 ? 0 : list.size() - 1) : idx + step;
        if (next < 0) next = list.size() - 1;
        if (next >= list.size()) next = 0;
        list.get(next).requestFocus();
        scrollIntoView(list.get(next));
    }

    /**
     * 【0.1.234】冷启动开屏：整屏铺「一大屏 + 一小屏联动」那张图（与桌面图标同一张），
     * 停 500ms 后 400ms 淡出并移除。只在冷启动调（热启动不重复闪）。
     */
    private void splashFlash(android.widget.FrameLayout host) {
        final android.widget.ImageView iv = new android.widget.ImageView(this);
        iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        iv.setBackgroundColor(Color.rgb(13, 13, 27));
        try {
            iv.setImageResource(R.drawable.splash_art);
        } catch (Throwable t) {
            return;
        }
        host.addView(iv, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        iv.postDelayed(new Runnable() {
            @Override
            public void run() {
                iv.animate().alpha(0f).setDuration(400).withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        try { host.removeView(iv); } catch (Throwable ignored) { }
                    }
                }).start();
            }
        }, 500);
    }

    /** 只刷「显示：上屏/下屏」与「中枢模式」两颗按钮（手柄模式已随 0.1.280 整体删除） */
    private void refreshPadUi() {
        if (pocketBtn != null) {
            pocketBtn.setText(showingTop ? "显示：上屏" : "显示：下屏");
        }
        if (hubModeBtn != null) {
            hubModeBtn.setText("中枢模式：" + (hubMode ? "开" : "关"));
        }
    }

    private int dp(float v) {
        return Math.round(android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    /** 分区标题：左侧金色竖条 + 标题，现代化分组视觉 */
    private TextView sectionHeader(String text) {
        TextView tv = new TextView(this);
        tv.setText("▍ " + text);
        tv.setTextColor(Color.parseColor("#F0C060"));
        tv.setTextSize(14f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.START);
        tv.setPadding(dp(6), dp(16), 0, dp(6));
        return tv;
    }

    // ---- 0.1.93：设置页折叠分组 ----
    /** key → [标题行, 内容容器]，给"全部展开/收起"用；LinkedHashMap 保住插入顺序 */
    private final java.util.LinkedHashMap<String, android.view.View[]> sectionParts =
            new java.util.LinkedHashMap<>();

    /**
     * 折叠分区：一个可点的标题卡片 + 内容容器。
     * 默认全收起（8 个分区一屏放得下），状态记在 dp_pref 的 sec_&lt;key&gt;，下次进来保持。
     * 返回内容容器，本节后续控件都往里加。
     */
    private LinearLayout beginSection(LinearLayout parent, String title, String key, int iconRes) {
        final String prefKey = "sec_" + key;
        final android.content.SharedPreferences sp = getSharedPreferences("dp_pref", MODE_PRIVATE);
        // 「游戏与存储」是主路径，第一次进来就展开；其余分区保持折叠，菜单不糊一屏
        final boolean open = sp.contains(prefKey) ? sp.getBoolean(prefKey, false) : "game".equals(key);

        final LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setVisibility(open ? android.view.View.VISIBLE : android.view.View.GONE);

        final TextView head = new TextView(this);
        head.setText((open ? "▾  " : "▸  ") + title);
        // 【0.1.327】C 方案：分区头不再用绿底金字。
        // 以前是 #16241C 一档绿 + #F0C060 一档金，跟全局冷灰蓝撞成第三套色系，还比按钮更亮。
        // 现在：标题用正文色加粗，▾/▸ 三角用强调金（唯一的一点金），底色跟卡片同源、只压暗一档。
        head.setTextColor(UI_TEXT);
        head.setTextSize(14f);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setPadding(dp(10), dp(12), dp(10), dp(12));
        head.setCompoundDrawables(dpIcon(iconRes, UI_ACCENT, 18), null, null, null);
        head.setCompoundDrawablePadding(dp(8));
        head.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        head.setLetterSpacing(0.04f);
        android.graphics.drawable.StateListDrawable sb = new android.graphics.drawable.StateListDrawable();
        sb.addState(new int[]{android.R.attr.state_pressed}, cardBg("#22293380", "#1B222B"));
        sb.addState(new int[]{}, cardBg("#161C24", "#12171E"));
        head.setBackground(sb);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hp.topMargin = dp(6);
        head.setOnClickListener(v -> {
            boolean now = body.getVisibility() != android.view.View.VISIBLE;
            body.setVisibility(now ? android.view.View.VISIBLE : android.view.View.GONE);
            head.setText((now ? "▾  " : "▸  ") + title);
            getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                    .putBoolean(prefKey, now).apply();
        });

        parent.addView(head, hp);
        parent.addView(body, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        sectionParts.put(key, new android.view.View[]{head, body});
        return body;
    }

    /** 简单模式（默认开）：只露日常要用的分区，调试/进阶整块藏起来 */
    private boolean simpleUiOn() {
        return getSharedPreferences("dp_pref", MODE_PRIVATE).getBoolean("simple_ui", true);
    }

    // 简单模式（默认）下整块隐藏的分区：只剩「高级」。
    // 「显示」「副屏与联机」是产品主路径，一直可见；诊断/密钥/画质实验室全在「高级」里。
    private static final String[] ADV_SECTIONS = {"adv"};

    /** 【0.1.260】调试项（画质实验室 / 按键映射 / 协议自测 / 渲染后端 / 采样 / 发帧方式…）
     *  默认不出现在设置页；与游戏内面板共用同一个开关：长按设置页标题「设置」2 秒切换。 */
    private final java.util.ArrayList<android.view.View> dbgViews = new java.util.ArrayList<>();

    private boolean debugItemsOn() {
        return getSharedPreferences("dp_pref", MODE_PRIVATE).getBoolean("debugItems", false);
    }

    /** 超分档默认开（SGSR1 的 AGSL 实现要 API 31+）；低于 31 保持关，免得出现没效果的档。 */
    private static boolean gsrDefaultOn() {
        return android.os.Build.VERSION.SDK_INT >= 31;
    }

    private void dbgAdd(android.view.View v) {
        if (v != null) {
            dbgViews.add(v);
            v.setVisibility(debugItemsOn() ? android.view.View.VISIBLE : android.view.View.GONE);
        }
    }

    private void applyDebugUi() {
        boolean on = debugItemsOn();
        for (android.view.View v : dbgViews) v.setVisibility(on ? android.view.View.VISIBLE : android.view.View.GONE);
        // 【1.0.1】显式开关的文案跟着走（长按标题切换时也要同步，所以放这里而不是点击回调里）
        if (devMenuBtn != null) devMenuBtn.setText(on ? "开发者菜单：开" : "开发者菜单：关");
    }

    private void applySimpleUi() {
        boolean simple = simpleUiOn();
        android.content.SharedPreferences sp = getSharedPreferences("dp_pref", MODE_PRIVATE);
        for (String k : ADV_SECTIONS) {
            android.view.View[] p = sectionParts.get(k);
            if (p == null) continue;
            if (simple) {
                p[0].setVisibility(android.view.View.GONE);
                p[1].setVisibility(android.view.View.GONE);
            } else {
                p[0].setVisibility(android.view.View.VISIBLE);
                p[1].setVisibility(sp.getBoolean("sec_" + k, false)
                        ? android.view.View.VISIBLE : android.view.View.GONE);
            }
        }
        if (simpleBtn != null) simpleBtn.setText(iconLabel(R.drawable.ic_dp_settings,
                simple ? "高级设置：关" : "高级设置：开", UI_MUTED, 13));
        int adv = simple ? android.view.View.GONE : android.view.View.VISIBLE;
        if (allSecBtn != null) allSecBtn.setVisibility(adv);
        if (streamDiagBtn != null) streamDiagBtn.setVisibility(adv);
    }

    /** 全部展开 / 全部收起，返回操作后是否全展开 */
    private boolean toggleAllSections() {
        if (sectionParts.isEmpty()) return false;
        boolean allOpen = true;
        for (android.view.View[] p : sectionParts.values()) {
            if (p[1].getVisibility() != android.view.View.VISIBLE) {
                allOpen = false;
                break;
            }
        }
        final boolean target = !allOpen;
        android.content.SharedPreferences.Editor ed =
                getSharedPreferences("dp_pref", MODE_PRIVATE).edit();
        for (java.util.Map.Entry<String, android.view.View[]> e : sectionParts.entrySet()) {
            TextView head = (TextView) e.getValue()[0];
            android.view.View body = e.getValue()[1];
            // 简单模式下被整块隐藏的分区不参与「全部展开」，否则会出现没标题只有内容
            if (head.getVisibility() == android.view.View.GONE) continue;
            body.setVisibility(target ? android.view.View.VISIBLE : android.view.View.GONE);
            String t = head.getText().toString();
            String name = t.length() > 3 ? t.substring(3) : t;
            head.setText((target ? "▾  " : "▸  ") + name);
            ed.putBoolean("sec_" + e.getKey(), target);
        }
        ed.apply();
        return target;
    }

    // ---- 主页 ----

    /**
     * 主页：双屏预览 + 四个入口（开始游戏 / 游戏库 / 设置 / 日志）。
     *
     * 预览用两条占位条表示主屏（400x240）和副屏（320x240）的相对关系：
     * 未载入时是灰框 + "未载入"，载入后显示 ROM 名与内核。
     * 布局真正可调要等 LayoutSpec（P1），这里先把"两块屏是两块屏"这件事画出来。
     */
    private android.view.View buildHomePage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(UI_BG);
        page.setPadding(dp(20), dp(6), dp(20), dp(4));

        // 保留原来能正常显示的元素顺序和 weight 结构。0.1.119 改成 ROM卡 + 独立大按钮
        // + 宫格后，横屏下屏空间不足，ROM 卡和四个入口全被挤出可视区。这里只升级样式。
        TextView title = new TextView(this);
        title.setText("DualPane");
        title.setTextColor(UI_TEXT);
        title.setTextSize(24f);
        title.setPadding(0, 0, 0, dp(2));
        page.addView(title);

        homeRom = new TextView(this);
        homeRom.setTextColor(UI_ACCENT);
        homeRom.setTextSize(13f);
        homeRom.setPadding(0, dp(4), 0, 0);
        homeRom.setText("未载入 · 选了 ROM 就能开始");
        page.addView(homeRom);

        // 预览区：主屏在上、副屏在下（和真机摆放一致），各按自己的宽高比画
        LinearLayout preview = new LinearLayout(this);
        preview.setOrientation(LinearLayout.VERTICAL);
        preview.setGravity(Gravity.CENTER);
        preview.setPadding(0, dp(10), 0, 0);
        homePreviewBox = preview;
        LinearLayout.LayoutParams previewLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(92));
        page.addView(preview, previewLp);

        ImageView[] ti = new ImageView[1];
        TextView[] tl = new TextView[1];
        homeTopBox = previewSlot(preview, "主屏 400×240", 400, 240, ti, tl);
        homeTopImg = ti[0];
        homeTopLabel = tl[0];

        ImageView[] bi = new ImageView[1];
        TextView[] bl = new TextView[1];
        homeBottomBox = previewSlot(preview, "副屏 320×240", 320, 240, bi, bl);
        homeBottomImg = bi[0];
        homeBottomLabel = bl[0];
        applyHomeLayout();

        // 主操作用琥珀实心按钮，其余入口是次要卡片
        LinearLayout rowA = new LinearLayout(this);
        rowA.setOrientation(LinearLayout.HORIZONTAL);
        rowA.setPadding(0, dp(2), 0, 0);
        // 【0.1.239】文案不再固定「开始游戏」：跟着状态走（回到游戏 / 继续：上次 ROM / 选择 ROM）
        startBtn = primaryButton("▶ 选择 ROM", v -> startGame());
        rowA.addView(startBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        updateStartBtn();
        LinearLayout.LayoutParams libLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        libLp.leftMargin = dp(6);
        rowA.addView(tileButton(R.drawable.ic_dp_library, "游戏库", v -> showLibrary()), libLp);
        page.addView(rowA);

        LinearLayout rowB = new LinearLayout(this);
        rowB.setOrientation(LinearLayout.HORIZONTAL);
        rowB.setPadding(0, dp(2), 0, 0);
        rowB.addView(tileButton(R.drawable.ic_dp_settings, "设置", v -> showSettings()),
                new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        // 更新包 / DLC 的安装入口：.cia 没有可执行程序，不能当 ROM 打开。
        LinearLayout.LayoutParams instLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        instLp.leftMargin = dp(6);
        rowB.addView(tileButton(R.drawable.ic_dp_install, "安装包", v -> pickCia()), instLp);
        // 【1.0.1】「日志」磁贴撤掉：它是「导出崩溃记录」的重复入口，已在 设置 → 高级 里，
        // 0.1.111-fix4：小游戏入口重新放回主页（之前只在设置-诊断里，很容易以为被删了）
        // 【0.1.261】小游戏按钮下架，原位改成「串流副屏」——直接跳到副屏与推流（配对页）。
        LinearLayout.LayoutParams eggLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        eggLp.leftMargin = dp(6);
        rowB.addView(tileButton(R.drawable.ic_dp_stream, "串流副屏", v -> openPairingPage()), eggLp);
        page.addView(rowB);

        status = new TextView(this);
        status.setTextColor(UI_MUTED);
        status.setTextSize(12f);
        status.setMaxLines(1);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, dp(4), 0, 0);
        page.addView(status);

        // 0.1.239：建完就把「上次 ROM / 主按钮」状态刷一遍，免得顶部还挂着「未载入」、
        // 下面按钮却写着「继续：xxx」，自相矛盾。
        if (romText != null) refreshRomText();

        return page;
    }

    private LinearLayout.LayoutParams tileLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(4), dp(3), dp(4), dp(3));
        return lp;
    }

    /**
     * 一块屏的预览槽：灰框里嵌一张 ImageView（贴上次退出时的最后一帧），
     * 左下角一行小字标尺寸/内核。没有帧时就是纯灰框。
     */
    private android.view.View previewSlot(LinearLayout parent, String label, int w, int h,
                                          ImageView[] outImg, TextView[] outLabel) {
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setColor(UI_CARD_ALT);
        bg.setStroke(dp(1), UI_BORDER);
        bg.setCornerRadius(dp(10));
        box.setBackground(bg);

        ImageView img = new ImageView(this);
        // 不能给这张 ImageView 设占位 drawable：它是 FIT_CENTER，任何固定尺寸的 drawable
        // 都会被放大到填满整块预览框（0.1.119 就踩了这个坑，巨大的占位块把按钮全挤没了）。
        // 空态就保持卡片底色，有帧时外部 setImageBitmap 会画上去。
        img.setScaleType(ImageView.ScaleType.FIT_CENTER);
        box.addView(img, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(UI_MUTED);
        tv.setTextSize(11f);
        tv.setGravity(Gravity.BOTTOM | Gravity.START);
        tv.setPadding(dp(6), 0, dp(6), dp(4));
        android.widget.FrameLayout.LayoutParams tlp =
                new android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM | Gravity.START);
        box.addView(tv, tlp);

        // 按宽高比给高度：先给个估值，布局完再按实际可用宽/高重算（横向/纵向两套算法）
        box.setTag(new int[]{w, h});
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(110));
        lp.setMargins(0, dp(6), 0, dp(6));
        parent.addView(box, lp);
        box.post(() -> sizePreviewSlot(box));

        if (outImg != null && outImg.length > 0) outImg[0] = img;
        if (outLabel != null && outLabel.length > 0) outLabel[0] = tv;
        return box;
    }

    /** 一块预览槽的尺寸：父容器竖排时按可用宽度算高度，横排时按半宽算 */
    private void sizePreviewSlot(android.view.View box) {
        Object tag = box.getTag();
        if (!(tag instanceof int[])) return;
        if (!(box.getParent() instanceof LinearLayout)) return;
        LinearLayout parent = (LinearLayout) box.getParent();
        int w = ((int[]) tag)[0];
        int h = ((int[]) tag)[1];
        if (parent.getWidth() <= 0 || parent.getHeight() <= 0) return;

        LinearLayout.LayoutParams p = (LinearLayout.LayoutParams) box.getLayoutParams();
        if (parent.getOrientation() == LinearLayout.HORIZONTAL) {
            int slotW = Math.max(dp(90), (parent.getWidth() - dp(20)) / 2);
            p.width = slotW;
            p.height = Math.min(Math.round(slotW * (float) h / w),
                    Math.max(dp(60), parent.getHeight() - dp(12)));
        } else {
            p.width = LinearLayout.LayoutParams.MATCH_PARENT;
            int slotH = Math.round(parent.getWidth() * (float) h / w);
            p.height = Math.min(slotH,
                    Math.max(dp(60), (parent.getHeight() - dp(12)) / 2));
        }
        box.setLayoutParams(p);
    }

    /** 主页预览按 DisplayProfile 摆：A / B / C 单上 / C 单下，并同步设置页按钮文案 */
    private void applyHomeLayout() {
        if (spec == null) return;
        int clients = 0;
        MjpegServer srv = MjpegServer.current();
        if (srv != null) clients = srv.clientCount();
        int mode = spec.effectiveMode(clients);
        boolean vertical = LayoutSpec.isStacked(mode);

        if (homePreviewBox != null) {
            homePreviewBox.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
            if (homeTopBox != null) {
                homeTopBox.setVisibility(mode == LayoutSpec.MODE_BOTTOM_ONLY
                        ? android.view.View.GONE : android.view.View.VISIBLE);
            }
            if (homeBottomBox != null) {
                homeBottomBox.setVisibility(mode == LayoutSpec.MODE_TOP_ONLY
                        ? android.view.View.GONE : android.view.View.VISIBLE);
            }
            homePreviewBox.requestLayout();
            final android.view.View top = homeTopBox;
            final android.view.View bottom = homeBottomBox;
            homePreviewBox.post(() -> {
                if (top != null && top.getVisibility() == android.view.View.VISIBLE) sizePreviewSlot(top);
                if (bottom != null && bottom.getVisibility() == android.view.View.VISIBLE)
                    sizePreviewSlot(bottom);
            });
        }

        if (layoutBtn != null) layoutBtn.setText("布局：" + spec.modeLabel());
        if (mainSideBtn != null) mainSideBtn.setText(spec.mainBottom
                ? "B 主屏：下（下大上小）" : "B 主屏：上（上大下小）");
        if (layoutAutoBtn != null)
            layoutAutoBtn.setText(spec.autoOnRemote ? "副屏自动切：开" : "副屏自动切：关");
    }

    /** 布局顺序：A 并排 → B 一大一小 → C 单上 → C 单下 → A */
    private void cycleLayoutMode() {
        spec.mode = LayoutSpec.modeNext(spec.mode);
        spec.save(this);
        applyHomeLayout();
        String tip;
        switch (spec.mode) {
            case DisplayProfile.MODE_A:
                tip = "A 双屏并排：两屏等高，上 5:3 / 下 4:3，横屏握持默认";
                break;
            case DisplayProfile.MODE_B:
                tip = "B 一大一小：主大副小，小屏固定右上；用下方按钮切 B1/B2";
                break;
            case DisplayProfile.MODE_C_TOP:
                tip = "C 单上屏：本机画上屏，下屏缩在右下角并投给副屏";
                break;
            case DisplayProfile.MODE_C_BOTTOM:
                tip = "C 单下屏：只画下屏（带触摸），上屏留给副屏";
                break;
            case DisplayProfile.MODE_POCKET:
                tip = "掌机：单屏居中，左右黑边放按键，可切上/下屏";
                break;
            default:
                tip = "布局已切换";
                break;
        }
        Toast.makeText(this, tip, Toast.LENGTH_SHORT).show();
    }

    /** B 模式主副大小切换，与游戏内面板共用同一份 DisplayProfile。 */
    private void toggleMainSide() {
        spec.mainBottom = !spec.mainBottom;
        spec.mode = DisplayProfile.MODE_B;
        spec.save(this);
        applyHomeLayout();
        Toast.makeText(this, spec.mainBottom ? "B2：下屏大、上屏小" : "B1：上屏大、下屏小",
                Toast.LENGTH_SHORT).show();
    }

    private void toggleLayoutAuto() {
        spec.autoOnRemote = !spec.autoOnRemote;
        spec.save(this);
        applyHomeLayout();
        Toast.makeText(this, spec.autoOnRemote
                ? "副屏一连上就自动切成「仅上屏」：上屏留本机，下屏投出去"
                : "不会随副屏自动切，布局只按这里选的来", Toast.LENGTH_SHORT).show();
    }

    /**
     * 读「上次退出游戏画面时的最后一帧」（EmulatorActivity.onPause 落的 top/bottom.png）。
     * 没有文件就保持灰框，不报错——第一次装完还没玩过就是这种情况。
     */
    private void loadLastPreview() {
        java.io.File dir = new java.io.File(getFilesDir(), "preview");
        Bitmap top = decodePreview(new java.io.File(dir, "top.png"));
        Bitmap bottom = decodePreview(new java.io.File(dir, "bottom.png"));
        if (top != null && homeTopImg != null) homeTopImg.setImageBitmap(top);
        if (bottom != null && homeBottomImg != null) homeBottomImg.setImageBitmap(bottom);
        if (top != null && homeTopLabel != null) {
            homeTopLabel.setText("主屏 · " + (romLoaded ? kernelLabel : "上次画面"));
        }
    }

    private Bitmap decodePreview(java.io.File f) {
        try {
            if (!f.exists() || f.length() == 0) return null;
            return android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath());
        } catch (Throwable t) {
            return null;
        }
    }

    // ---- 游戏库 ----

    /**
     * 游戏库页：列出选定目录里的 ROM，一行一个，点一下就载入。
     * 长按出详情——重点是如实写明「直接运行、不进 NAND」，
     * 以及更新包 / DLC 现在还没接入（P1.5 才做），不能让人以为装过就是完整版。
     */
    private android.view.View buildLibraryPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(Color.BLACK);
        page.setPadding(dp(20), dp(14), dp(20), dp(10));

        // 0.1.139 方案A：头部压成一行 —— 层级·款数 / 排序 / 搜索 / ⋮。
        // 路径两行、扫描、换目录、浏览器通道、归位、回收站全收进 ⋮，把高度还给列表
        // （原来五层头部 ≈190dp，4:3 下屏只剩 1 行半列表）。
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, dp(2), 0, dp(4));

        libBack = miniText("‹", 22f, () -> {
            if (libSystem != null) {
                libSystem = null;
                rebuildLibraryView();
            } else {
                showHome();
            }
        });
        libBack.setVisibility(android.view.View.GONE);
        head.addView(libBack);

        libHeadTitle = new TextView(this);
        libHeadTitle.setText("游戏库");
        libHeadTitle.setTextColor(Color.WHITE);
        libHeadTitle.setTextSize(14f);
        libHeadTitle.setTypeface(Typeface.DEFAULT_BOLD);
        libHeadTitle.setSingleLine(true);
        libHeadTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        libHeadTitle.setPadding(dp(4), 0, dp(6), 0);
        head.addView(libHeadTitle, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        libSortBtn = miniText("排序·名称", 12f, () -> {
            libSort = (libSort + 1) % 3;
            rebuildLibraryView();
        });
        libSortBtn.setTextColor(Color.parseColor("#F0C060"));
        libSortBtn.setVisibility(android.view.View.GONE);
        head.addView(libSortBtn);

        head.addView(miniText("⌕", 17f, () -> {
            boolean show = libSearchRow.getVisibility() != android.view.View.VISIBLE;
            libSearchRow.setVisibility(show ? android.view.View.VISIBLE : android.view.View.GONE);
            if (show) libSearch.requestFocus();
        }));
        libMoreAnchor = miniText("⋮", 18f, () -> showLibraryMore());
        head.addView(libMoreAnchor);
        page.addView(head);

        // 库信息只当数据用（⋮ →「库信息」弹窗读它），不再占列表上方两行
        libraryDir = new TextView(this);
        libraryDir.setVisibility(android.view.View.GONE);

        // 【F1】状态条：默认收起；没全盘权限 / 目录读不到时才露出来，点一下直接去授权。
        libStatus = new TextView(this);
        libStatus.setVisibility(android.view.View.GONE);
        libStatus.setTextSize(12f);
        libStatus.setLineSpacing(dp(2), 1f);
        libStatus.setPadding(dp(12), dp(8), dp(12), dp(8));
        libStatus.setTextColor(Color.parseColor("#FFB74D"));
        libStatus.setBackgroundColor(Color.parseColor("#33FF9800"));
        libStatus.setOnClickListener(v -> {
            if (Library.hasAllFiles()) {
                // 权限有了还亮着，说明是"目录读不到"，去重扫一次
                startLibraryScan(true);
            } else {
                askAllFilesPermission();
            }
        });
        page.addView(libStatus);

        // T5-1：搜索框默认收起，点 ⌕ 才展开一行（跨机种，边打边筛）
        libSearchRow = new LinearLayout(this);
        libSearchRow.setOrientation(LinearLayout.HORIZONTAL);
        libSearchRow.setPadding(0, 0, 0, dp(4));
        libSearchRow.setVisibility(android.view.View.GONE);

        libSearch = new android.widget.EditText(this);
        libSearch.setHint("搜 ROM 名，跨机种");
        libSearch.setText(libQuery == null ? "" : libQuery);
        libSearch.setTextColor(Color.WHITE);
        libSearch.setHintTextColor(Color.parseColor("#66FFFFFF"));
        libSearch.setTextSize(14f);
        libSearch.setSingleLine(true);
        libSearch.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        libSearch.setBackgroundColor(Color.parseColor("#161616"));
        libSearch.setPadding(dp(10), dp(6), dp(10), dp(6));
        libSearchRow.addView(libSearch, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        libSearch.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) { }
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) { }
            @Override public void afterTextChanged(android.text.Editable s) {
                libQuery = s == null ? "" : s.toString();
                if (pageLibrary != null && pageLibrary.getVisibility() == android.view.View.VISIBLE) {
                    rebuildLibraryView();
                }
            }
        });
        page.addView(libSearchRow);

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        libraryList = new LinearLayout(this);
        libraryList.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(libraryList, new android.widget.ScrollView.LayoutParams(
                android.widget.ScrollView.LayoutParams.MATCH_PARENT,
                android.widget.ScrollView.LayoutParams.WRAP_CONTENT));
        page.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        return page;
    }

    /** 库页头部的迷你按钮：只占一个图标宽，不抢列表高度。 */
    private TextView miniText(String text, float size, Runnable onClick) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(size);
        tv.setTextColor(Color.parseColor("#CFE8DB"));
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(9), dp(3), dp(9), dp(3));
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    /** 游戏库 ⋮：把原来两行工具条 + 两行路径全收进来，日常只留列表。 */
    private void showLibraryMore() {
        if (libMoreAnchor == null) return;
        android.widget.PopupMenu pm = new android.widget.PopupMenu(this, libMoreAnchor);
        // 【F2】10 项砍到 5 项：日常要用的留下，三件整理动作收进「整理…」。
        // 【0.1.315】体检三项（ROM 体检 / 3DS 批量体检 / 3DS 单款深挖）不再挂在这里：
        // 开发者菜单开着的时候它们会混进日常菜单，看着像入口膨胀。统一只从设置页的
        // 开发者菜单进，这个 ⋮ 永远只有下面 5 项。
        pm.getMenu().add(0, 1, 0, "扫描");
        pm.getMenu().add(0, 2, 1, "换 ROM 目录");
        pm.getMenu().add(0, 3, 2, "整理…");
        pm.getMenu().add(0, 4, 3, "副屏地址");
        pm.getMenu().add(0, 5, 4, "库信息");
        pm.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1: refreshLibrary(true); return true;
                case 2: pickRomTree(); return true;
                case 3: showLibraryTidy(); return true;
                case 4: showEmuUrl(); return true;
                case 5: showLibraryInfo(); return true;
                case 7: showRomDiagPicker(); return true;
                case 9: run3dsBatchCheck(); return true;
                case 10: run3dsDeepCheck(); return true;
                default: return false;
            }
        });
        pm.show();
    }

    /** 【F2】库页「整理…」：回收站 / 归位 / 清重复副本三合一，少弹一层菜单。 */
    private void showLibraryTidy() {
        new AlertDialog.Builder(this)
                .setTitle("整理")
                .setItems(new CharSequence[]{
                        "回收站（7 天内可还原）",
                        "归位（按机种归类）",
                        "清理重复副本"}, (d, which) -> {
                    if (which == 0) showTrashDialog();
                    else if (which == 1) showReorganizeDialog();
                    else showDedupeDialog();
                })
                .show();
    }

    // ===== 0.1.172：3DS 批量兼容性体检 =====
    //
    // 背景：3DS 侧的问题不是「某一款 ROM 的兼容性」，而是「换个内核就换一套症状」——
    // 动森停在标题、马里奥 3D 大陆野指针、其余四款正常。靠一款一款手动试、凭截图判断，
    // 既慢又没法比较版本。这里做成「一次跑完库里所有 3DS ROM，每款固定帧数，统一口径记录」，
    // 每版 APK 跑一遍，通过款数和失败形态就是版本回归的硬指标。

    // 【0.1.174】体检的进度状态：给看门狗用。
    // 卡死的是跑帧线程（native 里死锁时 stepFrame 永远不返回），主线程还活着，
    // 所以只能由另一条线程盯着「当前这款已经多久没动了」，超时就中止并落盘已有结果。
    private volatile boolean batchRunning = false;
    private volatile boolean batchFinished = false;
    private volatile boolean batchInRom = false;
    private volatile long batchRomT0 = 0;
    private volatile String batchRomName = "";
    private static final long BATCH_ROM_TIMEOUT_MS = 45000;
    /** 【0.1.177】单款深挖：只要「这一帧跑出来了」就重置计时，所以这里的超时是真正的「卡住」判据 */
    private static final long DEEP_STALL_MS = 30000;
    /** 报告落盘的文件名，批量与深挖各一份，互不覆盖 */
    private String batchOutName = "3ds-health.txt";
    private String batchTitle = "3DS 批量体检";

    /**
     * 【0.1.177】3DS 单款深挖：给一款 ROM 跑长帧（默认 1800 帧 ≈ 30 秒游戏时间），
     * 每 150 帧落一行快照（帧号 / 耗时 / 亮度 / IPC 累计 / tick）。
     *
     * 为什么需要它：批量体检每款只有 300 帧 = 5 秒，动森那种「开机黑屏十几秒」的
     * 和「真的黑屏」在 5 秒里看不出来。深挖能把「什么时候开始有画面」和
     * 「IPC 从哪一步开始堆」这两件事按时间轴摊开。
     */
    private void run3dsDeepCheck() {
        final java.util.List<RomEntry> list = new java.util.ArrayList<>();
        for (RomEntry e : library.all()) {
            if (e.missing || e.path == null) continue;
            if (!SystemDef.MODE_3DS.equals(e.system)) continue;
            if (looksLike3dsExtra(e.name)) continue;
            list.add(e);
        }
        if (list.isEmpty()) {
            Toast.makeText(this, "游戏库里还没有可运行的 3DS ROM", Toast.LENGTH_LONG).show();
            return;
        }
        final CharSequence[] names = new CharSequence[list.size()];
        for (int i = 0; i < list.size(); i++) names[i] = list.get(i).name;
        new AlertDialog.Builder(this)
                .setTitle("3DS 单款深挖")
                .setItems(names, (d, which) -> {
                    final RomEntry e = list.get(which);
                    new AlertDialog.Builder(this)
                            .setTitle("跑多久")
                            .setItems(new CharSequence[]{"1800 帧（约 30 秒）", "3600 帧（约 1 分钟）",
                                            "6000 帧（约 1 分 40 秒）"},
                                    (d2, w2) -> start3dsDeep(e, w2 == 0 ? 1800 : (w2 == 1 ? 3600 : 6000)))
                            .setNegativeButton("取消", null)
                            .show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void start3dsDeep(final RomEntry e, final int frames) {
        final android.app.ProgressDialog pd = new android.app.ProgressDialog(this);
        pd.setTitle("3DS 深挖");
        pd.setCancelable(false);
        pd.setMax(frames);
        pd.setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL);
        pd.show();
        final StringBuilder sb = new StringBuilder();
        sb.append("DualPane 3DS 单款深挖 ")
          .append(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                  .format(new java.util.Date()))
          .append("\n设备 ").append(android.os.Build.MODEL)
          .append(" / API ").append(android.os.Build.VERSION.SDK_INT)
          .append(" / ").append(e.name)
          .append(" / 上限 ").append(frames).append(" 帧\n\n");
        batchOutName = "3ds-deep.txt";
        batchTitle = "3DS 深挖结果";
        batchRunning = true;
        batchFinished = false;
        batchInRom = true;
        batchRomT0 = System.currentTimeMillis();
        batchRomName = e.name;

        Thread wd = new Thread(() -> {
            while (batchRunning) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ex) {
                    return;
                }
                if (!batchRunning) return;
                if (System.currentTimeMillis() - batchRomT0 > DEEP_STALL_MS) {
                    sb.append("\n!! 卡住：超过 ").append(DEEP_STALL_MS / 1000)
                      .append(" 秒没跑出新的一帧。\n");
                    try {
                        sb.append("  卡死现场：").append(Emulator3DS.stallProbe()).append("\n");
                    } catch (Throwable ignored) {
                    }
                    finishBatch(pd, sb, true);
                    return;
                }
            }
        }, "3ds-deep-wd");
        wd.setDaemon(true);
        wd.start();

        new Thread(() -> {
            Emulator3DS emu = null;
            long t0 = System.currentTimeMillis();
            try {
                emu = new Emulator3DS();
                if (!emu.loadRom(e.path)) {
                    sb.append("载入=失败 ").append(nullToEmpty(emu.lastError())).append("\n");
                    finishBatch(pd, sb, false);
                    return;
                }
                String pid = Emulator3DS.programId();
                sb.append("program_id=").append(nullToEmpty(pid)).append("\n");
                int done = 0, miss = 0;
                for (int i = 0; i < frames && batchRunning; i++) {
                    if (emu.stepFrame() < 0) {
                        if (!emu.isReady()) break;
                        if (++miss > 90) break;
                        try {
                            Thread.sleep(16);
                        } catch (InterruptedException ignored) {
                        }
                        continue;
                    }
                    miss = 0;
                    done++;
                    // 每跑出一帧就续命，看门狗只在「真卡住」时才动手
                    batchRomT0 = System.currentTimeMillis();
                    if (i % 150 == 149) {
                        final int d1 = done;
                        sb.append("[").append(String.format(java.util.Locale.US, "%5.1fs",
                                (System.currentTimeMillis() - t0) / 1000f)).append("] 帧=")
                          .append(d1).append(" ").append(Emulator3DS.frameStats()).append("\n");
                        runOnUiThread(() -> pd.setProgress(d1));
                    }
                }
                sb.append("\n合计 ").append(done).append("/").append(frames).append(" 帧，耗时 ")
                  .append(System.currentTimeMillis() - t0).append("ms\n");
                if (!emu.isReady()) sb.append("致命=").append(nullToEmpty(emu.lastError())).append("\n");
            } catch (Throwable t) {
                sb.append("\n异常=").append(t).append("\n");
            } finally {
                if (emu != null) {
                    try {
                        emu.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
            finishBatch(pd, sb, false);
        }, "3ds-deep").start();
    }

    private void run3dsBatchCheck() {
        java.util.List<RomEntry> all = library.all();
        final java.util.List<RomEntry> list = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        int extraCount = 0;
        for (RomEntry e : all) {
            if (e.missing || e.path == null) continue;
            if (!SystemDef.MODE_3DS.equals(e.system)) continue;
            // 库里同一款可能有重复副本，按文件名去重，避免同一颗 ROM 跑三遍
            if (!seen.add(e.name == null ? e.path : e.name)) continue;
            // 补丁 / DLC 没有可执行程序，载入必失败，跑它们只是白等；但要在报告里点出来
            if (looksLike3dsExtra(e.name)) {
                extraCount++;
                continue;
            }
            list.add(e);
        }
        if (list.isEmpty()) {
            Toast.makeText(this, extraCount > 0 ? "库里只有补丁/DLC，没有可运行的 3DS 本体"
                    : "游戏库里还没有 3DS ROM", Toast.LENGTH_LONG).show();
            return;
        }
        // 【0.1.175】上次把体检卡死的那一款排到最后：native 死锁解不开，
        // 但它不该毁掉后面所有款的结论。
        String lastHang = getSharedPreferences("dp_pref", MODE_PRIVATE)
                .getString("batch_hang", "");
        if (!lastHang.isEmpty()) {
            RomEntry hang = null;
            java.util.List<RomEntry> ordered = new java.util.ArrayList<>();
            for (RomEntry e : list) {
                if (lastHang.equals(e.name)) hang = e;
                else ordered.add(e);
            }
            if (hang != null) ordered.add(hang);
            list.clear();
            list.addAll(ordered);
        }
        final int frames = 300;
        final int extras = extraCount;
        new AlertDialog.Builder(this)
                .setTitle("3DS 批量体检")
                .setMessage("依次载入 " + list.size() + " 款 3DS ROM，每款跑 " + frames
                        + " 帧，按统一口径记录载入/画面/致命。\n\n"
                        + (extras > 0 ? "已跳过 " + extras + " 个补丁/DLC（没有可执行程序，跑了也只会载入失败）。\n\n" : "")
                        + "预计 " + Math.max(1, Math.round(list.size() * 12 / 60f))
                        + " 分钟。单款 45 秒没有任何进展会自动中止，已有结果照样保留。")
                .setPositiveButton("开始", (d, w) -> start3dsBatch(list, frames, extras))
                .setNegativeButton("取消", null)
                .show();
    }

    /** 更新包（0004000E）/ DLC（0004008C）的启发式判断，只看文件名，真正的判据是 program_id。 */
    private static boolean looksLike3dsExtra(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.US);
        return n.contains("dlc") || name.contains("补丁") || name.contains("更新")
                || n.contains("update") || n.contains("patch");
    }

    private void start3dsBatch(final java.util.List<RomEntry> list, final int frames,
                               final int skippedExtras) {
        final android.app.ProgressDialog pd = new android.app.ProgressDialog(this);
        pd.setTitle("3DS 批量体检");
        pd.setCancelable(false);
        pd.setMax(list.size());
        pd.setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL);
        pd.show();
        final StringBuilder sb = new StringBuilder();
        sb.append("DualPane 3DS 批量体检 ")
          .append(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                  .format(new java.util.Date()))
          .append("\n设备 ").append(android.os.Build.MODEL)
          .append(" / API ").append(android.os.Build.VERSION.SDK_INT)
          .append(" / 每款 ").append(frames).append(" 帧\n");
        if (skippedExtras > 0) {
            sb.append("已跳过 ").append(skippedExtras).append(" 个补丁/DLC（不可运行）\n");
        }
        sb.append("\n");
        batchOutName = "3ds-health.txt";
        batchTitle = "3DS 批量体检";
        batchRunning = true;
        batchFinished = false;
        batchInRom = false;

        // 看门狗：跑帧线程被 native 死锁卡住时，只有这条线程还能动。
        Thread wd = new Thread(() -> {
            while (batchRunning) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    return;
                }
                if (!batchRunning) return;
                if (batchInRom && System.currentTimeMillis() - batchRomT0 > BATCH_ROM_TIMEOUT_MS) {
                    getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                            .putString("batch_hang", batchRomName).apply();
                    sb.append("\n!! 中止：").append(batchRomName)
                      .append(" 超过 ").append(BATCH_ROM_TIMEOUT_MS / 1000)
                      .append(" 秒没有任何进展（内核卡在跑帧里，不是慢，是死锁）。")
                      .append("\n   这一款需要单独开起来看 dp3ds-stage.txt。\n");
                    // 【0.1.175】顺手把卡死现场打出来：跑帧线程抱着锁，但这个探针故意不取锁，
                    // 正好能看到「它最后在跟哪个服务说话」。报告里直接带上，省一次往返。
                    try {
                        sb.append("  卡死现场：").append(Emulator3DS.stallProbe()).append("\n");
                    } catch (Throwable ignored) {
                    }
                    finishBatch(pd, sb, true);
                    return;
                }
            }
        }, "3ds-batch-wd");
        wd.setDaemon(true);
        wd.start();

        new Thread(() -> {
            int ok = 0, still = 0, bad = 0, skipped = 0;
            for (int i = 0; i < list.size() && batchRunning; i++) {
                final RomEntry e = list.get(i);
                final int idx = i;
                batchInRom = true;
                batchRomT0 = System.currentTimeMillis();
                batchRomName = e.name;
                runOnUiThread(() -> {
                    pd.setProgress(idx);
                    pd.setMessage(e.name);
                });
                String line = check3dsOne(e, frames);
                batchInRom = false;
                sb.append(line).append("\n\n");
                if (line.contains("结论=正常")) ok++;
                else if (line.contains("结论=画面静止")) still++;
                else if (line.contains("结论=补丁/DLC")) skipped++;
                else bad++;
                runOnUiThread(() -> pd.setMessage(e.name + " ✓"));
            }
            sb.append("合计：正常 ").append(ok).append(" 款 / 画面静止 ").append(still)
              .append(" 款 / 其它失败 ").append(bad);
            if (skipped > 0) sb.append(" / 补丁DLC ").append(skipped).append(" 个");
            sb.append("（共 ").append(list.size()).append(" 项）\n");
            finishBatch(pd, sb, false);
        }, "3ds-batch").start();
    }

    /** 收尾：写报告、关进度、弹结果。跑帧线程和看门狗都可能调，只允许第一次生效。 */
    private void finishBatch(android.app.ProgressDialog pd, StringBuilder sb, boolean aborted) {
        synchronized (MainActivity.this) {
            if (batchFinished) return;
            batchFinished = true;
            batchRunning = false;
        }
        final String report;
        synchronized (sb) {
            report = sb.toString();
        }
        batchInRom = false;
        String where = "";
        try {
            java.io.File f = new java.io.File(getFilesDir(), batchOutName);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                out.write(report.getBytes("UTF-8"));
            }
            where = f.getAbsolutePath();
        } catch (Exception ignored) {
        }
        final String w2 = where;
        runOnUiThread(() -> {
            pd.dismiss();
            show3dsBatchReport(report, w2);
        });
    }

    /** 跑一款 ROM：载入 → 固定帧数 → 取末态。返回报告文本（结论=xxx 供统计）。 */
    private String check3dsOne(RomEntry e, int frames) {
        Emulator3DS emu = null;
        StringBuilder sb = new StringBuilder("■ ").append(e.name);
        long t0 = System.currentTimeMillis();
        try {
            emu = new Emulator3DS();
            if (!emu.loadRom(e.path)) {
                sb.append("\n  载入=失败 ").append(nullToEmpty(emu.lastError()));
                sb.append("\n  结论=载入失败");
                return sb.toString();
            }
            // 【0.1.174】补丁 / DLC 的真实判据在 program_id：0004000E = 更新补丁，0004008C = DLC。
            // 这两类没有可执行程序，载入能过但跑不出画面，白占 300 帧，报告里要单独标出来。
            String pid = Emulator3DS.programId();
            if (pid != null && (pid.startsWith("0004000E") || pid.startsWith("0004008C"))) {
                sb.append("\n  载入=通过 program_id=").append(pid).append("（")
                  .append(pid.startsWith("0004000E") ? "更新补丁" : "DLC")
                  .append("，没有可执行程序）");
                sb.append("\n  结论=补丁/DLC（不可运行）");
                return sb.toString();
            }
            String first = "";
            String last = "";
            int done = 0;
            int miss = 0;
            // 【0.1.173】以前 stepFrame 返回 -1 就 break，结果每款都是「帧=0/300」——
            // 因为刚载入的头几帧抓帧还没完成（cap=0 pending=1），frameCopy 拿不到图就返回 -1，
            // 这是正常现象不是故障。现在只有「内核真死了」或「连续 90 帧都没图」才停。
            for (int i = 0; i < frames; i++) {
                if (emu.stepFrame() < 0) {
                    if (!emu.isReady()) break;
                    if (++miss > 90) break;
                    try {
                        Thread.sleep(16);
                    } catch (InterruptedException ignored) {
                    }
                    continue;
                }
                miss = 0;
                done++;
                if (first.isEmpty()) first = Emulator3DS.frameStats();
                if (i % 30 == 29) last = Emulator3DS.frameStats();
            }
            if (last.isEmpty()) last = Emulator3DS.frameStats();
            sb.append("\n  帧=").append(done).append("/").append(frames)
              .append(" 耗时=").append(System.currentTimeMillis() - t0).append("ms");
            sb.append("\n  起始 ").append(first);
            sb.append("\n  末态 ").append(last);
            if (!emu.isReady()) {
                sb.append("\n  致命=").append(nullToEmpty(emu.lastError()));
                sb.append("\n  结论=运行中致命");
            } else {
                sb.append("\n  结论=").append(verdictOf(first, last, done, frames));
            }
        } catch (Throwable t) {
            sb.append("\n  异常=").append(t);
            sb.append("\n  结论=抛异常");
        } finally {
            if (emu != null) {
                try {
                    emu.release();
                } catch (Throwable ignored) {
                }
            }
        }
        return sb.toString();
    }

    /**
     * 判定口径（和探针里的字段一一对应，避免靠感觉）：
     *   截图失败 / 没出帧          → 抓帧未完成
     *   亮度正常且 tick 在走        → 正常
     *   tick 在走但画面全黑         → 画面全黑
     *   tick 不动                  → 画面静止（动森、马里奥3D大陆就是这一档）
     */
    private static String verdictOf(String first, String last, int done, int frames) {
        if (done < frames / 2) return "出帧不足";
        long t1 = tickOf(first), t2 = tickOf(last);
        boolean tickMoving = t1 >= 0 && t2 > t1;
        int bright = brightnessOf(last);
        boolean capOk = last != null && last.contains("cap=1");
        if (!capOk) return "抓帧未完成";
        if (bright >= 100) return "正常";
        if (tickMoving) return "画面全黑";
        return "画面静止";
    }

    private static long tickOf(String stats) {
        if (stats == null) return -1;
        int i = stats.indexOf("tick=");
        if (i < 0) return -1;
        long v = 0;
        int j = i + 5;
        boolean any = false;
        while (j < stats.length() && Character.isDigit(stats.charAt(j))) {
            v = v * 10 + (stats.charAt(j) - '0');
            j++;
            any = true;
        }
        return any ? v : -1;
    }

    private static int brightnessOf(String stats) {
        if (stats == null) return -1;
        int i = stats.indexOf("上屏");
        if (i < 0) return -1;
        int v = 0;
        int j = i + 2;
        boolean any = false;
        while (j < stats.length() && Character.isDigit(stats.charAt(j))) {
            v = v * 10 + (stats.charAt(j) - '0');
            j++;
            any = true;
        }
        return any ? v : -1;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private void show3dsBatchReport(String report, String where) {
        android.widget.TextView tv = new android.widget.TextView(this);
        tv.setText(report);
        tv.setTextSize(11f);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle(batchTitle)
                .setView(sv)
                .setPositiveButton("复制报告", (d, w) -> {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("3dshealth", report));
                    }
                    Toast.makeText(this, where.isEmpty() ? "已复制" : ("已复制，文件：" + where),
                            Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    // ===== 0.1.168：3DS 「装入内部」+ 库内重复副本清理 =====

    /**
     * 3DS ROM 首次载入时装一份到内部存储（files/roms），之后从内部跑。
     *
     * 模仿实机「把 .cia 装进内部存储器」：装好之后外部那份可以删，空间只占一份。
     * 文件名原样保留 —— 即时存档 / 自动档的 romKey 是按文件名算的，改名会让老存档失联。
     */
    private File install3dsIfNeeded(File src) {
        if (src == null) return null;
        File dir = library != null ? library.installedDir() : getExternalFilesDir("roms");
        if (dir == null) return src;
        if (src.getAbsolutePath().startsWith(dir.getAbsolutePath() + "/")) return src;
        if (!dir.exists() && !dir.mkdirs()) return src;
        File dst = new File(dir, src.getName());
        if (dst.exists() && dst.length() == src.length()) {
            BootTrace.stage(this, "load:3ds 已有内部安装 " + dst.getName() + " " + dst.length());
            return dst;
        }
        final long need = src.length();
        long usable = dir.getUsableSpace();
        if (usable > 0 && usable < need + (128L << 20)) {
            final String msg = "内部空间不够：需要 " + formatSize(need) + "，可用 " + formatSize(usable);
            runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
            return null;
        }
        runOnUiThread(() -> Toast.makeText(this,
                "首次载入：安装到内部存储（" + formatSize(need) + "）…", Toast.LENGTH_SHORT).show());
        File tmp = new File(dir, src.getName() + ".part");
        try (java.io.FileInputStream in = new java.io.FileInputStream(src);
             java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
            byte[] buf = new byte[4 << 20];
            int n;
            long written = 0;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                written += n;
            }
            out.getFD().sync();
            if (written != need) throw new java.io.IOException("只写入 " + written + " / " + need);
        } catch (Throwable t) {
            // 半截文件绝不留：下次会被当成「同大小的完整副本」直接用
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            final String msg = "安装到内部存储失败：" + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
            return null;
        }
        if (!tmp.renameTo(dst)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            runOnUiThread(() -> Toast.makeText(this, "安装失败：重命名被拒", Toast.LENGTH_LONG).show());
            return null;
        }
        BootTrace.stage(this, "load:3ds 已安装到内部 " + dst.getAbsolutePath() + " " + dst.length());
        runOnUiThread(() -> Toast.makeText(this,
                "已安装到内部存储，外部源文件可以删除（可释放 " + formatSize(need) + "）",
                Toast.LENGTH_LONG).show());
        return dst;
    }

    /** 每组重复保留哪一份：内部安装优先，其次没丢的，其次最近玩过。 */
    private RomEntry pickKeeper(java.util.List<RomEntry> group) {
        RomEntry best = group.get(0);
        for (RomEntry e : group) {
            // 先保住「找得到」的那份：删了源文件后，内部旧副本只剩「（文件不见了）」
            if (best.missing != e.missing) {
                if (best.missing) best = e;
                continue;
            }
            boolean bi = library != null && library.isInstalled(e);
            boolean ei = library != null && library.isInstalled(best);
            if (bi != ei) {
                if (bi) best = e;
                continue;
            }
            if (e.lastPlayed > best.lastPlayed) best = e;
        }
        return best;
    }

    /**
     * 清理重复副本（需用户点「确定」）。
     *
     * 只删多出来的那份，每组一定留一份；不自动跑、不静默删（沿用「不做自动整理」的约定）。
     * SAF 授权目录里的条目（只有 uri 没有 path）不在这里删，单独报数让用户自己处理。
     */
    private void showDedupeDialog() {
        if (library == null) {
            Toast.makeText(this, "库还没扫完", Toast.LENGTH_SHORT).show();
            return;
        }
        final java.util.List<java.util.List<RomEntry>> groups = library.duplicateGroups();
        if (groups.isEmpty()) {
            Toast.makeText(this, "没有重复副本", Toast.LENGTH_SHORT).show();
            return;
        }
        StringBuilder sb = new StringBuilder();
        long free = 0;
        int extraAll = 0;
        for (java.util.List<RomEntry> g : groups) {
            RomEntry keep = pickKeeper(g);
            long gfree = 0;
            int extra = 0;
            for (RomEntry e : g) {
                if (e == keep) continue;
                extra++;
                if (e.path != null) gfree += e.size;
            }
            extraAll += extra;
            free += gfree;
            String nm = g.get(0).name == null ? "(未知)" : g.get(0).name;
            sb.append("· ").append(nm).append(" ×").append(g.size())
                    .append(" → 多 ").append(extra).append(" 份，可释放 ")
                    .append(formatSize(gfree)).append("\n");
        }
        new AlertDialog.Builder(this)
                .setTitle("清理重复副本")
                .setMessage("同一份文件只保留一份（优先保留内部安装的那份），多余的直接删除。\n\n"
                        + sb + "\n合计多 " + extraAll + " 份，可释放 " + formatSize(free))
                .setPositiveButton("确定", (d, w) -> doDedupe(groups))
                .setNegativeButton("取消", null)
                .show();
    }

    private void doDedupe(java.util.List<java.util.List<RomEntry>> groups) {
        int deleted = 0;
        int failed = 0;
        int skippedUri = 0;
        int stale = 0;
        long freed = 0;
        // 文件已经不在的条目：删无可删，但记录还挂在库里（重复标记也因此一直在），
        // 这里顺手把它们从库里抹掉，否则用户会看到「已删除 0 份」而列表毫无变化。
        java.util.List<RomEntry> staleEntries = new java.util.ArrayList<>();
        // 【0.1.264】删成功了也要把记录从库里摘掉，否则列表里那个「重复」还在，
        // 用户看到计数不变会以为没执行（真机 0.1.263 复现：删了 1 份，库仍是 19 款）。
        java.util.List<RomEntry> removedEntries = new java.util.ArrayList<>();
        for (java.util.List<RomEntry> g : groups) {
            RomEntry keep = pickKeeper(g);
            for (RomEntry e : g) {
                if (e == keep) continue;
                if (e.path == null || e.path.isEmpty()) {
                    // SAF 目录：只有 uri。删得掉就删，删不掉（没授权/只读）再报给用户。
                    if (e.uri != null && deleteByUri(e.uri)) {
                        deleted++;
                        freed += e.size;
                        removedEntries.add(e);
                        BootTrace.stage(this, "dedupe: 删除(SAF) " + e.uri);
                    } else {
                        skippedUri++;
                    }
                    continue;
                }
                File f = new File(e.path);
                if (!f.isFile()) {
                    // 【0.1.263】以前这里直接 continue，一个计数都不加，
                    // 于是列表里全是失效路径时弹「已删除 0 份，释放 大小未知」，看着像没执行。
                    stale++;
                    staleEntries.add(e);
                    BootTrace.stage(this, "dedupe: 文件已不存在 " + e.path);
                    continue;
                }
                long len = f.length();
                // 装成标题的 3DS 副本（virtual SD 上的 title/<hi8>/<lo8>/content/*.app）：
                // 只删 .app 会留下标题记录和空壳目录，库里还会看见它 —— 整份卸载才对。
                if (library != null && library.isTitlePath(e.path)) {
                    long got = deleteTitleCopy(e.path);
                    if (got > 0) {
                        deleted++;
                        freed += got;
                        removedEntries.add(e);
                        BootTrace.stage(this, "dedupe: 卸载标题副本 " + e.path);
                    } else {
                        failed++;
                        BootTrace.stage(this, "dedupe: 标题副本卸载失败 " + e.path);
                    }
                    continue;
                }
                if (f.delete()) {
                    deleted++;
                    freed += len;
                    removedEntries.add(e);
                    BootTrace.stage(this, "dedupe: 删除 " + e.path);
                } else {
                    failed++;
                    BootTrace.stage(this, "dedupe: 删除失败 " + e.path);
                }
            }
        }
        if (library != null) {
            if (!staleEntries.isEmpty()) library.forget(staleEntries);
            if (!removedEntries.isEmpty()) library.forget(removedEntries);
        }
        // 文案按实际情况拼，别再出现「已删除 0 份，释放 大小未知」这种看着像没执行的话。
        StringBuilder sb = new StringBuilder();
        if (deleted > 0) sb.append("已删除 ").append(deleted).append(" 份，释放 ").append(formatSize(freed));
        if (stale > 0) {
            if (sb.length() > 0) sb.append("；");
            sb.append("清理 ").append(stale).append(" 条失效记录（文件已不在）");
        }
        if (failed > 0) {
            if (sb.length() > 0) sb.append("；");
            sb.append(failed).append(" 份删不掉（可能被别的应用占用）");
        }
        if (skippedUri > 0) {
            if (sb.length() > 0) sb.append("；");
            sb.append(skippedUri).append(" 份在授权目录里删不掉，需你自己删");
        }
        if (sb.length() == 0) sb.append("没有可清理的重复副本");
        String msg = sb.toString();
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        refreshLibrary(true);
        refreshRomText();
    }

    /** SAF 文档删除：授权目录里的条目只能走 ContentResolver，File API 看不见也删不掉。 */
    private boolean deleteByUri(String uri) {
        try {
            Uri u = Uri.parse(uri);
            if (DocumentsContract.isDocumentUri(this, u)) {
                return DocumentsContract.deleteDocument(getContentResolver(), u);
            }
            return getContentResolver().delete(u, null, null) > 0;
        } catch (Throwable t) {
            BootTrace.stage(this, "dedupe: SAF 删除异常 " + uri + " " + t);
            return false;
        }
    }

    /** 【0.1.263】按标题目录整份卸载（content 连同 title 记录一起清），返回释放字节数。 */
    private long deleteTitleCopy(String contentPath) {
        try {
            File content = new File(contentPath);
            File parent = content.getParentFile();
            File lowDir = parent == null ? null : parent.getParentFile();
            if (lowDir == null) return 0;
            for (TitleStore.Item it : TitleStore.scan(this)) {
                if (it.dir == null || !it.dir.getAbsolutePath().equals(lowDir.getAbsolutePath())) continue;
                long freed = TitleStore.delete(this, it, false);
                try {
                    RomStore.removeTitleInstallByTitleId(this,
                            Long.parseUnsignedLong(it.titleId, 16));
                } catch (Throwable ignored) {
                }
                return freed;
            }
        } catch (Throwable t) {
            BootTrace.stage(this, "dedupe: 标题卸载异常 " + contentPath + " " + t);
        }
        return 0;
    }

    // ===== 0.1.143：NDS ROM 体检 / 存档类型覆盖 / 强制载入 =====

    private android.content.SharedPreferences ndsPrefs() {
        return getSharedPreferences("dualpane_nds", MODE_PRIVATE);
    }

    /**
     * 【1.0.1】这颗 ROM 的 NDS 渲染方式：auto / soft / hq。
     *
     * 为什么按 ROM 记：渲染器在 loadRom 时定死，而「2x 撑不撑得住」取决于这款 ROM 的
     * 填充率负载，不是一个设备级数字能概括 —— FF3 的片头 CG 与实时 3D 场景差一个档次。
     * 设置页那颗现在是「没单独指定的 ROM 走哪档」。
     * 键沿用 game code（换文件名/换目录都不丢），旧版 soft_&lt;gc&gt; 布尔仍作兼容读。
     */
    private String renderOf(String gc) {
        String v = ndsPrefs().getString("render_" + gc, null);
        if (v != null) return v;
        return ndsPrefs().getBoolean("soft_" + gc, false) ? "soft" : "auto";
    }

    private void setRenderOf(String gc, String v) {
        ndsPrefs().edit().putString("render_" + gc, v).apply();
    }

    private static String renderLabel(String v) {
        if ("soft".equals(v)) return "强制软 1x";
        if ("hq".equals(v)) return "强制画质";
        return "跟随全局";
    }

    /** GameCode（4 字节，非可打印换 '?'）——prefs 的键，换文件名也不丢设置。 */
    private static String gameCodeOf(byte[] hdr) {
        if (hdr == null || hdr.length < 0x10) return "";
        StringBuilder s = new StringBuilder();
        for (int i = 0x0C; i < 0x10; i++) {
            int c = hdr[i] & 0xFF;
            s.append(c >= 0x20 && c < 0x7F ? (char) c : '?');
        }
        return s.toString();
    }

    /** SAF 文档读 0x200 头：另开一条流读完就关，不动载入用的那个 fd。 */
    private byte[] readHeaderFromUri(Uri uri) {
        if (uri == null) return null;
        byte[] hdr = new byte[0x200];
        try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            int n = in.read(hdr);
            return n > 0 ? hdr : null;
        } catch (Exception ex) {
            return null;
        }
    }

    /** 读 0x200 字节头：本地文件走 FileInputStream，SAF 另开一条流。 */
    private byte[] readHeaderBytes(RomStore.Entry e) {
        if (e == null) return null;
        if (e.file != null) {
            byte[] hdr = new byte[0x200];
            try (java.io.FileInputStream in = new java.io.FileInputStream(e.file)) {
                int n = in.read(hdr);
                return n > 0 ? hdr : null;
            } catch (Exception ex) {
                return null;
            }
        }
        return readHeaderFromUri(e.uri);
    }

    private long sizeOfEntry(RomStore.Entry e) {
        if (e == null) return 0;
        if (e.file != null) return e.file.length();
        if (e.uri == null) return 0;
        try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(e.uri, "r")) {
            return pfd == null ? 0 : pfd.getStatSize();
        } catch (Exception ex) {
            return 0;
        }
    }

    /** 载入前把用户给这颗 ROM 设的覆盖项交给内核（每颗 ROM 单独记，换机种不串）。 */
    private void applyNdsOverrides(byte[] hdr) {
        String gc = gameCodeOf(hdr);
        EmulatorCore.setSaveOverride(ndsPrefs().getInt("save_" + gc, -1));
        EmulatorCore.setForceLoad(ndsPrefs().getBoolean("force_" + gc, false));
        // 【0.1.154】默认开 JIT；黑屏排查时可在 ROM 体检页把它关掉试一次（解释器）。
        EmulatorCore.setJit(ndsPrefs().getBoolean("jit_" + gc, ndsPrefs().getBoolean("jit", true)));
        // 【0.1.175】3D 兼容渲染按 ROM 记：上屏几何破碎时开它排雷。
        EmulatorCore.set3DCompat(ndsPrefs().getBoolean("compat3d_" + gc, false));
        // 【0.1.180】强制软渲染按 ROM 记：画面错误归属判定（GL 侧 vs 3D 核心侧）。
        // 【1.0.1】改由 applyNdsRenderChoice 统一读 render_<gc> 三态（跟随全局 / 软 1x / 画质）。
        applyNdsRenderChoice(gc);
        // 【0.1.181】深度相等测试按 ROM 记：塞尔达上屏色块的头号嫌疑。
        EmulatorCore.setDepthEqStrict(ndsPrefs().getBoolean("deq_" + gc, false));
        // 【0.1.182】雾效 / 边缘标记按 ROM 记：两个最后的全屏 3D 处理遍，逐个 A/B。
        EmulatorCore.setNoFog(ndsPrefs().getBoolean("nofog_" + gc, false));
        EmulatorCore.setNoEdge(ndsPrefs().getBoolean("noedge_" + gc, false));
        // 【0.1.185】"雾效"这一项现在三档：0=开 1=关 2=看雾密度（诊断）
        EmulatorCore.setFogDebug(ndsPrefs().getInt("fogdbg_" + gc, 0));
    }

    /**
     * 【0.1.265】这颗 NDS ROM 用哪个渲染器、多少倍率。
     *
     * 为什么必须在这里定：jni_bridge 在 loadRom 里建渲染器（软 / GL 二选一），之后换不了；
     * 而 2x 撑不撑得住只看 GPU 填充率（0.1.264 实测：1x 12~13ms、2x 22~29ms），
     * 所以「自动」档按本机实测档位选：旗舰机（tier=1）用 GL 2x，中低端机（tier=2）走软 1x。
     */
    private void applyNdsRenderChoice(String gc) {
        int mode = NdsAutoTier.mode(this);
        // 【1.0.1】按 ROM 的指定优先于全局档：auto 才轮到下面那套「全局档 + 本机实测」判断
        String ro = renderOf(gc);
        // 【0.1.266】qnds 只有一处写入（cycleNdsQuality 写进 dp_pref），这里原来从
        // dualpane_nds 读，等于永远拿默认 2 —— 「画质优先」下用户选的倍率在重载后丢失。
        // 统一读 dp_pref（启动时的 restore 也是从这里读的）。
        int modeQ = getSharedPreferences("dp_pref", MODE_PRIVATE).getInt("qnds", EmulatorCore.quality());
        boolean soft;
        int quality;
        if ("soft".equals(ro)) {
            // 这颗 ROM 显式指定软渲染（库页长按弹窗 / ROM 体检页「调整」），优先级最高
            soft = true;
            quality = 1;
        } else if ("hq".equals(ro)) {
            // 显式指定画质：GL + 全局倍率，不受全局「帧率优先」影响
            soft = false;
            quality = modeQ;
        } else if (mode == NdsAutoTier.MODE_FPS) {
            soft = true;
            quality = 1;
        } else if (mode == NdsAutoTier.MODE_QUALITY) {
            soft = false;
            quality = modeQ;
        } else {
            int tier = NdsAutoTier.tier(this);
            if (tier == NdsAutoTier.TIER_SOFT1X) {
                soft = true;
                quality = 1;
            } else {
                // tier=1 已知能 2x；tier=0 先按 2x 起跑，由探针在这台机上实测一次
                soft = false;
                quality = 2;
                if (tier == NdsAutoTier.TIER_UNKNOWN) NdsAutoTier.setArmed(this, true);
            }
        }
        EmulatorCore.setNdsSoft(soft);
        EmulatorCore.setQuality(quality);
        BootTrace.stage(this, "nds-render: " + (soft ? "软 1x" : ("GL " + quality + "x"))
                + "（" + ("auto".equals(ro) ? NdsAutoTier.modeLabel(this) : "本 ROM：" + renderLabel(ro)) + "）");
    }

    /**
     * 【0.1.265】切 NDS 渲染档：自动 → 画质优先 → 帧率优先 → 自动。
     * 渲染器载入时定死，所以三档都提示「重载 ROM 生效」。
     */
    private void cycleNdsRenderMode() {
        int m = NdsAutoTier.mode(this);
        m = (m == NdsAutoTier.MODE_AUTO) ? NdsAutoTier.MODE_QUALITY
                : (m == NdsAutoTier.MODE_QUALITY ? NdsAutoTier.MODE_FPS : NdsAutoTier.MODE_AUTO);
        NdsAutoTier.setMode(this, m);
        // 【0.1.266】只有「回到自动 + 本机还没测过」才置探针位。原来切档时无条件置位：
        // 已记档（tier=2）的设备切回自动会再测一遍，而那次是在软 1x 上测的（60fps），
        // 结果把档位翻成 tier=1，下次又掉回 2x 的 38fps。
        if (m == NdsAutoTier.MODE_AUTO) {
            NdsAutoTier.setArmed(this, NdsAutoTier.tier(this) == NdsAutoTier.TIER_UNKNOWN);
        } else {
            NdsAutoTier.setArmed(this, false);
        }
        updateQualityBtn();
        String tail;
        if (m == NdsAutoTier.MODE_FPS) {
            tail = "软渲染 1x，最快最稳（重载 ROM 生效）";
        } else if (m == NdsAutoTier.MODE_QUALITY) {
            tail = "GL 渲染 + 下面那个倍率，画面最细（重载 ROM 生效）";
        } else {
            tail = "按本机实测结果自动选（重载 ROM 生效）";
        }
        Toast.makeText(this, "NDS 渲染：" + NdsAutoTier.modeLabel(this) + " —— " + tail,
                Toast.LENGTH_LONG).show();
    }

    /** 库页 ⋮ → ROM 体检：从「游戏库」的完整清单里选一颗 NDS ROM。 */
    private void showRomDiagPicker() {
        // 【0.1.157】以前这里用 RomStore.listRoms() 只列「选定目录的顶层」，
        // 而游戏库是递归遍历 roms/ 的；用户按机种分文件夹归档后，库里有 3 款、
        // 体检却报「这个目录里没有 NDS ROM」。现在统一走库的清单。
        java.util.List<RomEntry> all = library.all();
        final java.util.List<RomStore.Entry> nds = new java.util.ArrayList<>();
        for (RomEntry e : all) {
            if (e.missing || e.name == null) continue;
            if (!SystemDef.MODE_NDS.equals(e.system)) continue;
            java.io.File file = e.path == null ? null : new java.io.File(e.path);
            Uri uri = e.uri == null ? null : Uri.parse(e.uri);
            if (file == null && uri == null) continue;
            nds.add(new RomStore.Entry(uri, file, e.name, e.size));
        }
        if (nds.isEmpty()) {
            Toast.makeText(this, "游戏库里还没有 NDS ROM（3DS / NES 也可在库页长按查看信息）",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = new String[nds.size()];
        for (int i = 0; i < nds.size(); i++) names[i] = nds.get(i).name;
        new AlertDialog.Builder(this)
                .setTitle("ROM 体检：选一颗 NDS ROM")
                .setItems(names, (d, i) -> showRomDiag(nds.get(i)))
                .setNegativeButton("取消", null)
                .show();
    }

    private void showRomDiag(RomStore.Entry e) {
        byte[] hdr = readHeaderBytes(e);
        RomDiag d = RomDiag.parse(sizeOfEntry(e), hdr);
        if (d == null) {
            Toast.makeText(this, "读不到文件头（授权失效或文件被删）", Toast.LENGTH_LONG).show();
            return;
        }
        final String gc = d.gameCode;
        final int ov = ndsPrefs().getInt("save_" + gc, -1);
        final boolean force = ndsPrefs().getBoolean("force_" + gc, false);
        String report = d.report(ov, force);
        new AlertDialog.Builder(this)
                .setTitle("ROM 体检：" + e.name)
                .setMessage(report)
                .setPositiveButton("复制报告", (dd, w) -> {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(
                            android.content.ClipData.newPlainText("romdiag", report));
                    Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton("调整", (dd, w) -> showNdsTweaks(e, d))
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 调整这颗 ROM 的载入参数：存档类型 + 强制载入。改完立刻回到体检页看新结论。 */
    private void showNdsTweaks(RomStore.Entry e, RomDiag d) {
        final String gc = d.gameCode;
        final int ov = ndsPrefs().getInt("save_" + gc, -1);
        final boolean force = ndsPrefs().getBoolean("force_" + gc, false);
        final boolean jit = ndsPrefs().getBoolean("jit_" + gc, ndsPrefs().getBoolean("jit", true));
        final boolean c3d = ndsPrefs().getBoolean("compat3d_" + gc, false);
        // 【1.0.1】三态：跟随全局 / 强制软 1x / 强制画质（与库页长按弹窗同一份设置）
        final String rvDesc = renderOf(gc);
        final boolean deq = ndsPrefs().getBoolean("deq_" + gc, false);
        final boolean nofog = ndsPrefs().getBoolean("nofog_" + gc, false);
        final boolean noedge = ndsPrefs().getBoolean("noedge_" + gc, false);
        final int fogdbg = ndsPrefs().getInt("fogdbg_" + gc, 0);
        String fogLabel = fogdbg == 1 ? "看密度（诊断：灰度越白=雾越浓）"
                : (fogdbg == 2 ? "看纹理（诊断：只显示贴图采样色）"
                : (nofog ? "关（实验）" : "开（默认）"));
        String saveLabel = ov < 0 ? "自动（按兼容表）" : RomDiag.saveName(ov);
        String[] items = {
                "存档类型：" + saveLabel,
                "强制载入：" + (force ? "开" : "关"),
                "JIT 加速：" + (jit ? "开（默认）" : "关（兼容模式 / 解释器）"),
                "3D 兼容渲染：" + (c3d ? "开（关高分辨率坐标/改进多边形）" : "关（默认）"),
                "渲染方式：" + ("auto".equals(rvDesc) ? "跟随全局（默认）"
                        : ("soft".equals(rvDesc) ? "强制软 1x（判 GL/3D 核心归属）"
                        : "强制画质（GL + 全局倍率）")),
                "深度相等测试：" + (deq ? "开（严格 EQUAL，实验）" : "关（上游 LEQUAL，默认）"),
                "雾效：" + fogLabel,
                "边缘标记：" + (noedge ? "关（实验）" : "开（默认）")
        };
        new AlertDialog.Builder(this)
                .setTitle("调整：" + gc)
                .setItems(items, (dd, which) -> {
                    if (which == 0) showSaveTypePicker(e, d);
                    else if (which == 1) {
                        boolean next = !force;
                        ndsPrefs().edit().putBoolean("force_" + gc, next).apply();
                        Toast.makeText(this, next ? "已开强制载入：重新载入生效" : "已关强制载入",
                                Toast.LENGTH_SHORT).show();
                        showRomDiag(e);
                    } else if (which == 2) {
                        boolean next = !jit;
                        ndsPrefs().edit().putBoolean("jit_" + gc, next).apply();
                        Toast.makeText(this, next
                                        ? "JIT 已开（默认）。重载生效"
                                        : "已关 JIT：改用解释器，画面若从黑屏恢复即可确认是 JIT 问题（会明显变慢）",
                                Toast.LENGTH_LONG).show();
                        showRomDiag(e);
                    } else if (which == 3) {
                        boolean next = !c3d;
                        ndsPrefs().edit().putBoolean("compat3d_" + gc, next).apply();
                        Toast.makeText(this, next
                                        ? "已开 3D 兼容渲染：重载生效。上屏贴图破碎/多边形的游戏用它排雷"
                                        : "已关 3D 兼容渲染：恢复默认（高分辨率坐标 + 改进多边形）",
                                Toast.LENGTH_LONG).show();
                        showRomDiag(e);
                    } else if (which == 4) {
                        // 三态循环：跟随全局 → 强制软 1x → 强制画质 → 跟随全局
                        String next = "auto".equals(rvDesc) ? "soft"
                                : ("soft".equals(rvDesc) ? "hq" : "auto");
                        setRenderOf(gc, next);
                        String tail = "soft".equals(next)
                                ? "重载生效。画面变 1x 粗糙，用来判定画面错误出在 GL 侧还是 3D 核心侧"
                                : ("hq".equals(next)
                                ? "重载生效。固定 GL 渲染 + 全局倍率，不受全局「帧率优先」影响"
                                : "重载生效。回到「全局档 + 本机实测」的自动判断");
                        Toast.makeText(this, "渲染方式：" + renderLabel(next) + " —— " + tail,
                                Toast.LENGTH_LONG).show();
                        showRomDiag(e);
                    } else if (which == 5) {
                        boolean next = !deq;
                        ndsPrefs().edit().putBoolean("deq_" + gc, next).apply();
                        Toast.makeText(this, next
                                        ? "已开深度相等测试（严格 EQUAL）：重载生效。塞尔达上屏色块若消失就锁定病因"
                                        : "已关深度相等测试：回到上游 LEQUAL 行为",
                                Toast.LENGTH_LONG).show();
                        showRomDiag(e);
                    } else if (which == 6) {
                        // 【0.1.185】三档循环：开 → 关 → 看密度（诊断）→ 开
                        if (fogdbg == 1) {
                            // 看密度 → 看纹理（诊断 2）
                            ndsPrefs().edit().putInt("fogdbg_" + gc, 2)
                                    .putBoolean("nofog_" + gc, false).apply();
                            Toast.makeText(this, "已切到「看纹理」：重载生效。整屏只显示贴图采样色（不吃顶点色），用来分辨是不是贴图采不到", Toast.LENGTH_LONG).show();
                        } else if (fogdbg == 2) {
                            ndsPrefs().edit().putInt("fogdbg_" + gc, 0)
                                    .putBoolean("nofog_" + gc, false).apply();
                            Toast.makeText(this, "已退出诊断：恢复开雾", Toast.LENGTH_SHORT).show();
                        } else if (!nofog) {
                            ndsPrefs().edit().putBoolean("nofog_" + gc, true).apply();
                            Toast.makeText(this, "已关雾效：重载生效。塞尔达上屏那片浅蓝若跟着消失，说明色块是雾铺出来的",
                                    Toast.LENGTH_LONG).show();
                        } else {
                            ndsPrefs().edit().putInt("fogdbg_" + gc, 1)
                                    .putBoolean("nofog_" + gc, false).apply();
                            Toast.makeText(this, "已切到「看雾密度」：重载生效。整屏变灰度，越白=这一像素的雾越浓（纯白=雾打满）。"
                                            + "把天空那块的白度和云所在位置对比一下",
                                    Toast.LENGTH_LONG).show();
                        }
                        showRomDiag(e);
                    } else {
                        boolean next = !noedge;
                        ndsPrefs().edit().putBoolean("noedge_" + gc, next).apply();
                        Toast.makeText(this, next
                                        ? "已关边缘标记：重载生效。轮廓线会一起消失，只看色块还在不在"
                                        : "已开边缘标记：恢复默认",
                                Toast.LENGTH_LONG).show();
                        showRomDiag(e);
                    }
                })
                .setNegativeButton("返回", (dd, w) -> showRomDiag(e))
                .show();
    }

    private void showSaveTypePicker(RomStore.Entry e, RomDiag d) {
        final String gc = d.gameCode;
        final int cur = ndsPrefs().getInt("save_" + gc, -1);
        int checked = 0;
        for (int i = 0; i < RomDiag.OVERRIDE_VALUES.length; i++) {
            if (RomDiag.OVERRIDE_VALUES[i] == cur) { checked = i; break; }
        }
        new AlertDialog.Builder(this)
                .setTitle("存档类型（" + gc + "）")
                .setSingleChoiceItems(RomDiag.OVERRIDE_LABELS, checked, (dd, which) -> {
                    int v = RomDiag.OVERRIDE_VALUES[which];
                    ndsPrefs().edit().putInt("save_" + gc, v).apply();
                    dd.dismiss();
                    Toast.makeText(this, "已设为 " + RomDiag.OVERRIDE_LABELS[which] + "，重新载入生效",
                            Toast.LENGTH_SHORT).show();
                    showRomDiag(e);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 库信息：原来挂在列表上方的路径 + 款数，现在按需弹。 */
    private void showLibraryInfo() {        new AlertDialog.Builder(this)
                .setTitle("库信息")
                .setMessage(libraryDir.getText())
                .setPositiveButton("关闭", null)
                .show();
    }

    private void showLibrary() {        if (homePage != null) homePage.setVisibility(android.view.View.GONE);
        if (pageSettings != null) pageSettings.setVisibility(android.view.View.GONE);
        if (pageLibrary != null) {
            pageLibrary.setVisibility(android.view.View.VISIBLE);
            refreshLibrary();
        }
        updateNav(1);
    }

    /**
     * 主页主按钮，三态（0.1.239 起）：
     * 1) 本次进程内核还活着（从游戏画面按 ✕ 回了主页）→ 直接把游戏画面带回前台；
     * 2) 内核没了但有上次 ROM 记录 → 真的去载入它（和开机自动载入同一条路径）；
     * 3) 一条记录都没有 → 去游戏库挑。
     * 旧版只有 (1) 一条路径，冷启动点它只会弹一句「还没载入 ROM」，所以看着像没用。
     */
    private void startGame() {
        if (romLoaded && emulator != null) {
            openEmulator();
            return;
        }
        boolean hasLast = RomStore.rom(this) != null || RomStore.romFile(this) != null;
        if (!hasLast) {
            Toast.makeText(this, "还没选 ROM，先挑一个", Toast.LENGTH_SHORT).show();
            showLibrary();
            return;
        }
        final String label = lastRomLabel();
        // 上次载入把进程搞死过（BootTrace 有未完成记录）→ 先确认一次，别一点就进崩溃循环
        if (BootTrace.crashedWhileLoading(this)) {
            new AlertDialog.Builder(this)
                    .setTitle("上次载入没走完")
                    .setMessage("上次载入「" + label + "」时进程被系统杀掉（不是正常退出）。\n\n"
                            + "再试一次可能会再次崩溃。想先看日志可以取消，去设置页点「导出崩溃记录」。")
                    .setPositiveButton("再试一次", (d, w) -> loadLastRom(label))
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        loadLastRom(label);
    }

    /** 载入上次的 ROM：复用开机自动载入那条路径，不另写一套。 */
    private void loadLastRom(String label) {
        Toast.makeText(this, "正在载入上次的 " + shortName(label, 16) + "…",
                Toast.LENGTH_SHORT).show();
        loadInitialRom();
    }

    /** 上次 ROM 的显示名：RomStore 里存的优先，退到本地文件名。 */
    private String lastRomLabel() {
        if (storedRomIsNonBase()) return "";   // 【0.1.273】补丁/DLC 不该出现在「上次」
        String name = RomStore.romName(this);
        if (name == null || name.trim().isEmpty()) {
            File f = RomStore.romFile(this);
            name = f != null ? f.getName() : "";
        }
        return name == null ? "" : name.trim();
    }

    /**
     * 【0.1.273】本地记录的「上次」如果是个补丁/DLC（或系统标题），直接清掉并返回 true。
     * 起因：从游戏库点补丁卡时老代码会先把它记成「上次」，主页就顶着
     * 「继续：ACC_amiboplus… 点「继续」直接载入」，明明它根本不能单独跑。
     */
    private boolean storedRomIsNonBase() {
        File f = RomStore.romFile(this);
        if (f == null) return false;
        if (!f.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".cia")) return false;
        if (classify3dsTitle(RomStore.titleIdFromCia(f)) == 0) return false;
        BootTrace.stage(this, "上次 ROM 是补丁/DLC，清掉：" + f.getName());
        RomStore.clearRom(this);
        return true;
    }

    private static String shortName(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, Math.max(1, max - 1)) + "…";
    }

    /** 主页主按钮文案跟着状态走（内核活着 / 有上次 ROM / 什么都没有）。 */
    private void updateStartBtn() {
        if (startBtn == null) return;
        if (romLoaded && emulator != null) {
            startBtn.setText("▶ 回到游戏");
            return;
        }
        String last = lastRomLabel();
        startBtn.setText(last.isEmpty() ? "▤ 选择 ROM" : "▶ 继续：" + shortName(last, 12));
    }

    private void refreshLibrary() {
        refreshLibrary(false);
    }

    /**
     * @param force 用户主动点「扫描」时为 true；进库自动触发时 false，
     *              30 秒内扫过就跳过——NDS 是 CPU 软渲染，别为了重画一次库去抢核。
     */
    private void refreshLibrary(boolean force) {
        if (libraryList == null) return;
        ensureLibraryPermission();
        // 【F1】刚从系统页授权回来（或权限被回收），上次索引作废，必须重扫
        if (library.permChangedSinceScan()) force = true;
        // 先用已有索引画一次（快、离线也有东西看），再后台全量扫描，扫完重画
        rebuildLibraryView();
        if (!force && library.lastScanAt() > 0
                && System.currentTimeMillis() - library.lastScanAt() < 30_000L) {
            return;
        }
        // 用户主动点「扫描」= force：即使内核还常驻也照扫（#278），降级成轻扫
        startLibraryScan(force);
    }

    /** 按机种分组重画库（阶段 0 的验证视图；二级菜单在 T5 再拆）。 */
    private void rebuildLibraryView() {
        if (libraryList == null) return;
        libraryList.removeAllViews();

        boolean all = Library.hasAllFiles();
        libraryDir.setText((all ? "受管库 " : "受管库（未授权，暂用应用目录）")
                + library.rootPathText()
                + "\n共 " + library.total() + " 款 · 可运行 " + library.runnableCount()
                + (library.lastScanAt() > 0 ? " · 扫描于 " + timeAgo(library.lastScanAt()) : " · 还没扫过"));

        // 【F1】状态条：只在这两种"会让人误以为库坏了"的情况下露面，平时彻底收起
        StringBuilder sb = new StringBuilder();
        if (!all) {
            sb.append("⚠ 没有「所有文件访问」权限，库暂用应用目录，"
                    + "看不到 /sdcard/DualPane 里的 ROM · 点此去授权");
        }
        if (!library.unreadableDirs().isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append("⚠ ").append(library.unreadableDirs().size())
                    .append(" 个目录读不到（重装后目录归属可能变了）· 点此重扫");
        }
        if (libStatus != null) {
            libStatus.setText(sb.toString());
            libStatus.setVisibility(sb.length() == 0
                    ? android.view.View.GONE : android.view.View.VISIBLE);
        }

        java.util.LinkedHashMap<SystemDef, java.util.List<RomEntry>> groups = library.grouped();

        // T5-1 搜索优先：有关键词就跨机种平铺，忽略二级层级（搜完清空才回到机种卡）
        String q = libQuery == null ? "" : libQuery.trim().toLowerCase(java.util.Locale.ROOT);
        boolean inSub = libSystem != null && q.isEmpty();
        // 单行头状态：顶层给总数，二级给「机种 · 款数」+ 排序；搜索时只报结果数
        libBack.setVisibility(inSub ? android.view.View.VISIBLE : android.view.View.GONE);
        libSortBtn.setVisibility(inSub ? android.view.View.VISIBLE : android.view.View.GONE);
        String[] sortNames = {"名称", "最近", "收藏"};
        libSortBtn.setText("排序·" + sortNames[Math.max(0, Math.min(2, libSort))]);
        if (!q.isEmpty()) {
            libHeadTitle.setText("搜索 · " + groups.size() + " 个机种");
        } else if (inSub) {
            // 具体「机种 · 款数」在下面遍历到该机种时补上（groups 里才拿得到标签）
            libHeadTitle.setText(libSystem);
        } else {
            libHeadTitle.setText("游戏库 · " + library.total() + " 款");
        }

        if (!q.isEmpty()) {
            renderLibrarySearch(q, groups);
            return;
        }

        if (groups.isEmpty()) {
            // 【1.0.2】空态补一张线稿：只有两行说明字太空，给个「卡带 + 加号」的锚点
            LinearLayout emptyBox = new LinearLayout(this);
            emptyBox.setOrientation(LinearLayout.VERTICAL);
            emptyBox.setGravity(Gravity.CENTER);
            android.widget.ImageView pic = new android.widget.ImageView(this);
            pic.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
            pic.setImageDrawable(dpIcon(R.drawable.ic_lib_empty, Color.parseColor("#33FFFFFF"), 72));
            emptyBox.addView(pic, new LinearLayout.LayoutParams(dp(72), dp(72)));
            TextView empty = new TextView(this);
            empty.setText(all
                    ? "库里还没有 ROM。\n把文件放进 " + library.rootPathText() + "/roms/<机种>/，再点 ⋮ →「扫描」"
                    : "库里还没有 ROM。\n授予「所有文件访问」后，把 ROM 放进 " + library.rootPathText() + "/roms/");
            empty.setTextColor(Color.parseColor("#77FFFFFF"));
            empty.setTextSize(13f);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(8), dp(14), dp(8), dp(24));
            emptyBox.addView(empty);
            libraryList.addView(emptyBox);
            return;
        }

        boolean rendered = false;
        if (libSystem == null) {
            // T5-1 最近玩横排：只在顶层出现，进二级或搜索时不占地方
            android.view.View recent = recentPlayedRow(groups);
            if (recent != null) libraryList.addView(recent);
        }
        for (java.util.Map.Entry<SystemDef, java.util.List<RomEntry>> g : groups.entrySet()) {
            // T5 二级导航：先给「机种卡片」，点进去才是 ROM 列表；libSystem 记住停在哪一层
            // 0.1.139：二级页不再单独插一行标题——层级和排序已经在单行头里了
            if (libSystem == null) {
                libraryList.addView(systemCard(g.getKey(), g.getValue().size()));
                rendered = true;
            } else if (g.getKey().id.equals(libSystem)) {
                libHeadTitle.setText(g.getKey().label + " · " + g.getValue().size() + " 款");
                java.util.List<RomEntry> list = new java.util.ArrayList<>(g.getValue());
                sortLibrary(list);
                for (RomEntry e : list) libraryList.addView(libraryRow(e));
                rendered = true;
            }
        }
        // 【1.0.10】3DS 二级页：被折叠掉的补丁 / DLC 有多少，得让用户看得见、点得开。
        // 静默隐藏是误杀——汉化整合包被打成更新包 id 的那种，用户连找都找不到。
        if (rendered && libSystem != null && SystemDef.MODE_3DS.equals(libSystem)
                && library != null && !library.hiddenExtras().isEmpty()) {
            libraryList.addView(hiddenExtrasRow(library.hiddenExtras().size()));
        }
        // 记住的机种在重扫后没了（ROM 被删/搬走）：退回顶层，别给一片空白
        if (!rendered && libSystem != null) {
            libSystem = null;
            rebuildLibraryView();
        }
    }

    /** T6-3 回收站：先清过期（>7 天，留日志），再列可还原项。 */
    private void showTrashDialog() {
        if (library == null) {
            Toast.makeText(this, "游戏库还没就绪", Toast.LENGTH_SHORT).show();
            return;
        }
        int[] purge = library.purgeTrash();
        final java.util.List<Library.TrashItem> items = library.trashItems();
        String head = "回收站保留 7 天，到期自动清掉并留日志（files/trash-purge.log）。"
                + (purge[0] > 0 ? "\n本次已清理过期的 " + purge[0] + " 个。" : "")
                + "\n当前 " + items.size() + " 个可还原。";
        if (items.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("回收站")
                    .setMessage(head)
                    .setPositiveButton("知道了", null)
                    .show();
            return;
        }
        final String[] labels = new String[items.size()];
        for (int i = 0; i < items.size(); i++) {
            Library.TrashItem it = items.get(i);
            labels[i] = it.name + " · " + formatSize(it.size) + " · " + timeAgo(it.at);
        }
        new AlertDialog.Builder(this)
                .setTitle("回收站")
                .setMessage(head)
                .setItems(labels, (d, which) -> confirmRestore(items.get(which)))
                .setPositiveButton("关", null)
                .show();
    }

    private void confirmRestore(Library.TrashItem it) {
        new AlertDialog.Builder(this)
                .setTitle("还原 " + it.name)
                .setMessage("会搬回原位置：\n" + it.from
                        + "\n\n如果那里已经有同名文件，会拒绝还原，不覆盖。")
                .setPositiveButton("还原", (d, w) -> {
                    boolean ok = library.restore(it);
                    Toast.makeText(this, ok ? "已还原" : "还原失败：原位置已有同名文件，或文件已不在",
                            Toast.LENGTH_LONG).show();
                    if (ok) refreshLibrary(true);
                    showTrashDialog();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** T6-2 归位：先给计划（哪些能动、哪些跳过），用户点了才搬。 */
    private void showReorganizeDialog() {
        if (library == null) {
            Toast.makeText(this, "游戏库还没就绪", Toast.LENGTH_SHORT).show();
            return;
        }
        final java.util.List<Library.MoveOp> plan = library.movePlan();
        int movable = 0, skipped = 0;
        StringBuilder sample = new StringBuilder();
        for (Library.MoveOp op : plan) {
            if (op.skip == null) {
                movable++;
                if (movable <= 6) {
                    sample.append("· ").append(op.name).append(" → roms/")
                            .append(op.system).append("/\n");
                }
            } else {
                skipped++;
            }
        }
        if (movable == 0) {
            String msg = skipped == 0 ? "所有 ROM 都已经在 roms/<机种>/ 里了，不用归位。"
                    : skipped + " 个文件没法动（跨卷/同名/不在受管根内），没有可归位的。";
            new AlertDialog.Builder(this)
                    .setTitle("归位")
                    .setMessage(msg)
                    .setPositiveButton("知道了", null)
                    .show();
            return;
        }
        String msg = "可归位 " + movable + " 个文件（同卷 rename，O(1)，不复制不占额外空间）"
                + (skipped > 0 ? "；跳过 " + skipped + " 个（跨卷/同名/不在受管根内）" : "")
                + "\n\n" + sample + (movable > 6 ? "…\n" : "")
                + "\n目标：" + library.rootPathText() + "/roms/<机种>/\n"
                + "搬完会留一份日志，可用「撤销上次」完整还原。";
        new AlertDialog.Builder(this)
                .setTitle("归位散落的 ROM")
                .setMessage(msg)
                .setPositiveButton("开始归位", (d, w) -> runReorganize(plan))
                .setNeutralButton("撤销上次", (d, w) -> runUndoReorganize())
                .setNegativeButton("取消", null)
                .show();
    }

    private void runReorganize(java.util.List<Library.MoveOp> plan) {
        Toast.makeText(this, "正在归位…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            int[] r;
            try {
                r = library.applyMoves(plan);
            } catch (Throwable t) {
                r = new int[]{0, 1, 0};
            }
            final int[] res = r;
            runOnUiThread(() -> {
                Toast.makeText(this, "归位完成：搬了 " + res[0] + " 个，失败 " + res[1]
                        + "，跳过 " + res[2], Toast.LENGTH_LONG).show();
                refreshLibrary(true);
            });
        }, "lib-reorganize").start();
    }

    private void runUndoReorganize() {
        new Thread(() -> {
            int[] r;
            try {
                r = library.undoLastMove();
            } catch (Throwable t) {
                r = new int[]{0, 1};
            }
            final int[] res = r;
            runOnUiThread(() -> {
                Toast.makeText(this, (res[0] == 0 && res[1] == 0)
                        ? "没有可撤销的归位记录"
                        : "撤销完成：还原 " + res[0] + " 个，失败 " + res[1], Toast.LENGTH_LONG).show();
                refreshLibrary(true);
            });
        }, "lib-undo-move").start();
    }

    /** T5-1：搜索结果的平铺列表（跨机种）。 */
    private void renderLibrarySearch(String q,
            java.util.LinkedHashMap<SystemDef, java.util.List<RomEntry>> groups) {
        java.util.List<RomEntry> hits = new java.util.ArrayList<>();
        for (java.util.List<RomEntry> list : groups.values()) {
            for (RomEntry e : list) {
                if (e.name != null && e.name.toLowerCase(java.util.Locale.ROOT).contains(q)) hits.add(e);
            }
        }
        TextView head = new TextView(this);
        head.setTextColor(Color.parseColor("#99FFFFFF"));
        head.setTextSize(12f);
        head.setPadding(dp(4), dp(6), dp(4), dp(6));
        head.setText(hits.isEmpty() ? "没找到含「" + libQuery.trim() + "」的 ROM"
                : "搜索「" + libQuery.trim() + "」· " + hits.size() + " 款");
        libraryList.addView(head);
        sortLibrary(hits);
        for (RomEntry e : hits) libraryList.addView(libraryRow(e));
    }

    /** T5-1：顶层「最近玩」横排，最多 10 款，点一下直接开。 */
    private android.view.View recentPlayedRow(
            java.util.LinkedHashMap<SystemDef, java.util.List<RomEntry>> groups) {
        java.util.List<RomEntry> all = new java.util.ArrayList<>();
        for (java.util.List<RomEntry> list : groups.values()) {
            for (RomEntry e : list) {
                if (e.lastPlayed > 0 && !e.missing) all.add(e);
            }
        }
        if (all.isEmpty()) return null;
        all.sort((a, b) -> Long.compare(b.lastPlayed, a.lastPlayed));
        int n = Math.min(10, all.size());

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(8), 0, dp(2));

        TextView head = new TextView(this);
        head.setText("最近玩");
        head.setTextColor(Color.parseColor("#B3FFFFFF"));
        head.setTextSize(13f);
        head.setPadding(dp(4), 0, dp(4), dp(6));
        box.addView(head);

        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout strip = new LinearLayout(this);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < n; i++) strip.addView(recentChip(all.get(i)));
        hs.addView(strip);
        box.addView(hs);
        return box;
    }

    private android.view.View recentChip(RomEntry e) {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.VERTICAL);
        chip.setPadding(dp(10), dp(8), dp(10), dp(8));
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.parseColor("#1B1B1B"));
        bg.setStroke(dp(1), Color.parseColor("#333333"));
        bg.setCornerRadius(dp(8));
        chip.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(132),
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(8), 0);
        chip.setLayoutParams(lp);

        TextView name = new TextView(this);
        name.setText(e.name);
        name.setTextColor(Color.WHITE);
        name.setTextSize(13f);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        chip.addView(name);

        SystemDef d = e.def();
        TextView tag = new TextView(this);
        tag.setText(d == null ? "未分类" : d.tag);
        tag.setTextColor(Color.parseColor("#88FFFFFF"));
        tag.setTextSize(11f);
        tag.setPadding(0, dp(3), 0, 0);
        chip.addView(tag);

        chip.setOnClickListener(v -> openEntry(e));
        chip.setOnLongClickListener(v -> {
            showRomDetail(e);
            return true;
        });
        return chip;
    }

    /** 顶层机种卡：机种名 + 款数 + 运行方式，点进去看二级列表。 */
    private android.view.View systemCard(SystemDef d, int count) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        // 0.1.139：压到 ~46dp 一张，4:3 下屏一屏能看 4 张机种卡
        card.setPadding(dp(12), dp(9), dp(12), dp(9));
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.parseColor("#161616"));
        bg.setStroke(dp(1), Color.parseColor("#2A2A2A"));
        bg.setCornerRadius(dp(10));
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        card.setLayoutParams(lp);

        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(this);
        name.setText(d.label);
        name.setTextColor(Color.WHITE);
        name.setTextSize(14.5f);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        text.addView(name);
        TextView sub = new TextView(this);
        sub.setText(count + " 款 · " + d.modeText());
        sub.setTextColor(Color.parseColor("#8AFFFFFF"));
        sub.setTextSize(11.5f);
        sub.setPadding(0, dp(1), 0, 0);
        text.addView(sub);
        card.addView(text, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextColor(Color.parseColor("#66FFFFFF"));
        arrow.setTextSize(18f);
        card.addView(arrow);

        card.setOnClickListener(v -> {
            libSystem = d.id;
            rebuildLibraryView();
        });
        return card;
    }

    /** 排序：名称 / 最近玩 / 收藏（收藏在最前，其余按名称）。 */
    private void sortLibrary(java.util.List<RomEntry> list) {
        if (libSort == 1) {
            list.sort((a, b) -> {
                if (a.lastPlayed != b.lastPlayed) return Long.compare(b.lastPlayed, a.lastPlayed);
                return String.CASE_INSENSITIVE_ORDER.compare(a.name == null ? "" : a.name,
                        b.name == null ? "" : b.name);
            });
        } else if (libSort == 2) {
            list.sort((a, b) -> {
                if (a.favorite != b.favorite) return a.favorite ? -1 : 1;
                return String.CASE_INSENSITIVE_ORDER.compare(a.name == null ? "" : a.name,
                        b.name == null ? "" : b.name);
            });
        } else {
            list.sort((a, b) -> String.CASE_INSENSITIVE_ORDER.compare(
                    a.name == null ? "" : a.name, b.name == null ? "" : b.name));
        }
    }

    /** 二级列表 → 顶层；在其它页面就是正常退出。 */
    @Override
    public void onBackPressed() {
        if (pageLibrary != null && pageLibrary.getVisibility() == android.view.View.VISIBLE
                && libSystem != null) {
            libSystem = null;
            rebuildLibraryView();
            return;
        }
        super.onBackPressed();
    }

    private android.view.View systemHeader(SystemDef d, int count) {
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(4), dp(14), dp(4), dp(4));

        TextView name = new TextView(this);
        name.setText(d.label);
        name.setTextColor(Color.WHITE);
        name.setTextSize(15f);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(name, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView tag = new TextView(this);
        tag.setText(count + " 款 · " + d.modeText());
        tag.setTextColor(Color.parseColor(d.playable() ? "#7FCF7F" : "#8AFFFFFF"));
        tag.setTextSize(11f);
        head.addView(tag);
        return head;
    }

    private static String timeAgo(long ts) {
        long s = Math.max(0, (System.currentTimeMillis() - ts) / 1000);
        if (s < 60) return s + " 秒前";
        if (s < 3600) return (s / 60) + " 分钟前";
        if (s < 86400) return (s / 3600) + " 小时前";
        return (s / 86400) + " 天前";
    }

    private boolean scanning;

    /**
     * 库扫描的闸门。
     *
     * 【0.1.326 / #278】以前这里只有一句「内核 ready 就直接 return」。可只要存在
     * 「上次进度」会话，App 一启动内核就被预载好了（所以主页能显示那帧预览画面），
     * 于是自动扫描、连同用户手点「⋮ → 扫描」全被这句静默挡掉——新放进 roms/ 的 ROM
     * 永远收不进库，还一点提示都没有（真机实测：塞了一份 2.17MB 的 cia，扫描三次
     * 数目一直是 4 款，连改名副本都试过）。
     *
     * 现在的口径分两档：
     *   - 自动扫描（进库 / 回前台）：内核 ready 仍然让步，不抢帧；
     *   - 用户主动点「扫描」：一定执行，内核 ready 时降级成轻扫（不算 CRC，只按名+大小入账），
     *     并且如实告诉用户这次没校验，不再出现「点了没反应」。
     */
    private void startLibraryScan(boolean userForced) {
        if (scanning) {
            if (userForced) Toast.makeText(this, "正在扫描，稍等…", Toast.LENGTH_SHORT).show();
            return;
        }
        boolean coreBusy = emulator != null && emulator.isReady();
        if (coreBusy && !userForced) return;
        library.setLightScan(coreBusy);
        if (coreBusy) {
            Toast.makeText(this, "内核还在内存里，这次只按文件名 + 大小入账（不校验）",
                    Toast.LENGTH_LONG).show();
        }
        scanning = true;
        Thread t = new Thread(() -> {
            int found = 0;
            try {
                library.ensureDirs();
                found = library.scan(MainActivity.this);
                library.save();
            } catch (Throwable e) {
                CrashLog.note("library-scan", e);
            }
            final int n = found;
            runOnUiThread(() -> {
                scanning = false;
                library.setLightScan(false);
                rebuildLibraryView();
                // 【F1】读不到的目录要明说，别再让用户对着"文件不见了"猜
                if (!library.unreadableDirs().isEmpty() && Library.hasAllFiles()) {
                    Toast.makeText(this, library.unreadableDirs().size()
                            + " 个目录读不到（通常是重装后目录归属变了），已写在库页提示条",
                            Toast.LENGTH_LONG).show();
                }
                if (n == 0 && library.total() > 0) {
                    Toast.makeText(this, "扫描完成，没发现新文件", Toast.LENGTH_SHORT).show();
                }
            });
        }, "library-scan");
        t.setDaemon(true);
        t.start();
    }

    private boolean permAsked;

    /** 有全盘权限，扫描/归位才走 java.io.File；没有就退回应用目录 + SAF。 */
    private void ensureLibraryPermission() {
        if (android.os.Build.VERSION.SDK_INT < 30) return;
        if (Library.hasAllFiles()) return;
        if (permAsked) return;
        permAsked = true;
        new AlertDialog.Builder(this)
                .setTitle("授予文件访问权限")
                .setMessage("库要扫描 /内部存储/DualPane/ 里的 ROM。\n"
                        + "授予「所有文件访问」后，扫描、整理、去重都走普通文件接口；\n"
                        + "不授权也能用：退回应用专属目录 + SAF 选目录，但整理功能不可用。")
                .setPositiveButton("去授权", (d, w) -> askAllFilesPermission())
                .setNegativeButton("以后再说", null)
                .show();
    }

    /** 【F1】直接跳系统「所有文件访问」页：首次弹窗和库页状态条共用这一个入口。 */
    private void askAllFilesPermission() {
        try {
            startActivity(new Intent(
                    android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (Throwable t) {
            try {
                startActivity(new Intent(
                        android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Throwable t2) {
                Toast.makeText(this, "这台设备没有这个设置页", Toast.LENGTH_LONG).show();
            }
        }
    }

    /** 【0.1.229】带机种筛选的副屏本地地址；没连 WiFi 返回 null。 */
    private String emuUrl(String sys) {
        String ip = localIp();
        if ("设备IP".equals(ip) || ip == null || ip.isEmpty()) return null;
        String ver = "0";
        try {
            ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }
        String u = "http://" + ip + ":" + MjpegServer.PORT + "/emu/?v=" + ver;
        return sys == null || sys.isEmpty() ? u : u + "&sys=" + sys;
    }

    /**
     * 【0.1.229】副屏本地跑（B 通道）的入口：GBA/GB/GBC/SFC 这类单屏复古机种，
     * 内核和画面都在副屏，主机只做 ROM 索引与供给 —— 这条路线不占主机 CPU，也不走投屏。
     */
    private void showWebPlayEntry(RomEntry e, SystemDef d) {
        String url = emuUrl(d.id);
        new AlertDialog.Builder(this)
                .setTitle(d.label + " · 副屏本地运行")
                .setMessage(url == null
                        ? "（未连 WiFi，先连上局域网）\n\n" + d.note
                        : url + "\n\n副屏用浏览器打开这个地址，ROM 直接在副屏本地跑（" + d.note + "）：\n"
                        + "· 内核 " + ("snes".equals(d.id) ? "Snes9x" : "mGBA") + " 跑在副屏，主机不渲染、不投屏\n"
                        + "· 清单来自主机库（/api/emu/roms），首次会把 ROM 拉进副屏本地缓存\n"
                        + "· 文件：" + e.name + "\n\n"
                        + "想走投屏（主机跑、副屏显示）要等主机 native 内核，这是另一条路线。")
                .setPositiveButton("复制地址", (dlg, w) -> {
                    if (url != null) {
                        android.content.ClipboardManager cm =
                                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("emu-url", url));
                        }
                        Toast.makeText(this, "已复制，去副屏浏览器打开", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("关", null)
                .show();
    }

    /** B 通道入口：副屏浏览器打开 /emu/ 就能拿到 ROM 清单（内核接入在 T1-3）。 */
    private void showEmuUrl() {
        String ip = localIp();
        String ver = "0";
        try {
            ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }
        String url = "设备IP".equals(ip) || ip == null || ip.isEmpty()
                ? "（未连 WiFi，先连上局域网）"
                : "http://" + ip + ":" + MjpegServer.PORT + "/emu/?v=" + ver;
        new AlertDialog.Builder(this)
                .setTitle("浏览器通道（B 通道）")
                .setMessage(url + "\n\n副屏用浏览器打开这个地址，复古单屏游戏直接在副屏本地跑：\n"
                        + "· ROM 清单来自主机库（/api/emu/roms）\n"
                        + "· FC/NES → jsnes；GBA/GB/GBC → EmulatorJS mGBA；SFC/SNES → EmulatorJS Snes9x\n"
                        + "· 内核与画面都在副屏，主机不渲染、不投屏\n"
                        + "· 「Range 自检」应为 206；SAF 条目会显示不支持分段\n\n"
                        + "街机（.zip）还没接，按钮是灰的。\n"
                        + "能力行里 crossOriginIsolated 是 ✗ 属正常——那是 HTTPS 才解决的。")
                .setPositiveButton("复制地址", (d, w) -> {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("emu-url", url));
                    }
                    Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("关", null)
                .show();
    }

    private android.view.View libraryRow(RomEntry e) {
        SystemDef d = e.def();
        String lastName = RomStore.romName(this);
        boolean isLast = e.name != null && e.name.equals(lastName) && !e.missing;

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.parseColor(e.missing ? "#1A1414" : (isLast ? "#1E2A1E" : "#161616")));
        bg.setStroke(dp(1), Color.parseColor(e.missing ? "#5A2A2A"
                : (isLast ? "#4C7C4C" : "#2A2A2A")));
        bg.setCornerRadius(dp(8));
        row.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        row.setLayoutParams(lp);

        TextView name = new TextView(this);
        // T6-1：同内容多副本只打标不删，用户自己决定留哪个
        int dup = library == null ? 1 : library.sameContent(e.romId);
        name.setText((isLast ? "▶ " : "") + e.name + (e.missing ? "（文件不见了）" : "")
                + (dup > 1 ? "　重复 ×" + dup : ""));
        name.setTextColor(e.missing ? Color.parseColor("#99FF9999") : Color.WHITE);
        name.setTextSize(15f);
        row.addView(name);

        TextView info = new TextView(this);
        // 【1.0.6】已装成标题的行标出来；源包还留着的话，直接把「可删多少」写在行上
        String instTag = "";
        if (library != null && library.isInstalled(e)) {
            RomStore.SourceRec sr = RomStore.sourceFor(this, titleIdOfPath(e.path));
            instTag = sr != null
                    ? " · 已装 · 源包 " + formatSize(sr.size) + " 可删（存储管理）"
                    : " · 已装";
        }
        // 【1.0.10】开关打开时补丁/DLC 也会列出来，必须在行上标明类型，
        // 否则用户看到「某补丁.cia」和游戏并排，以为它也能直接启动。
        String kindTag = e.titleKind == 1 ? "更新包（汉化/补丁） · "
                : e.titleKind == 2 ? "DLC · "
                : e.titleKind == 3 ? "系统标题 · " : "";
        info.setText(kindTag + (d == null ? "未分类" : d.tag) + " · " + formatSize(displayBytes(e))
                + " · " + (d == null ? "认不出机种" : d.modeText()) + instTag);
        info.setTextColor(Color.parseColor("#8AFFFFFF"));
        info.setTextSize(12f);
        info.setPadding(0, dp(3), 0, 0);
        row.addView(info);

        row.setOnClickListener(v -> openEntry(e));
        row.setOnLongClickListener(v -> {
            showRomDetail(e);
            return true;
        });
        return row;
    }

    /**
     * 【1.0.10】折叠行：库里被滤掉的补丁 / DLC 有多少。
     *
     * 点开的是**同一批条目**（Library.hiddenExtras），不是另一套数据——
     * 条目本身还在，只是不进主列表，所以「文件不见了」那种假象不会出现。
     */
    private android.view.View hiddenExtrasRow(final int n) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.parseColor("#141618"));
        bg.setStroke(dp(1), Color.parseColor("#3A4652"));
        bg.setCornerRadius(dp(8));
        row.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(10), 0, dp(4));
        row.setLayoutParams(lp);

        TextView name = new TextView(this);
        name.setText("已隐藏 " + n + " 个补丁 / DLC · 点开看");
        name.setTextColor(Color.parseColor("#CCD9E6"));
        name.setTextSize(15f);
        row.addView(name);

        TextView info = new TextView(this);
        info.setText("不是游戏本体，装好后从本体启动生效");
        info.setTextColor(Color.parseColor("#7F8A94"));
        info.setTextSize(12f);
        info.setPadding(0, dp(3), 0, 0);
        row.addView(info);

        row.setOnClickListener(v -> showHiddenExtrasDialog());
        return row;
    }

    /** 【1.0.10】折叠区：每条都能点，点进去仍走原来的提示（里面还有「直接运行试试」）。 */
    private void showHiddenExtrasDialog() {
        if (library == null) return;
        final java.util.List<RomEntry> list = new java.util.ArrayList<>(library.hiddenExtras());
        if (list.isEmpty()) return;
        final String[] labels = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            RomEntry e = list.get(i);
            String kind = e.titleKind == 1 ? "更新包（汉化/补丁）"
                    : e.titleKind == 2 ? "DLC" : "系统标题";
            labels[i] = e.name + "\n" + kind + " · " + formatSize(displayBytes(e));
        }
        new AlertDialog.Builder(this)
                .setTitle("补丁 / DLC（" + list.size() + "）· 点一条可安装或直跑")
                .setItems(labels, (d, w) -> openEntry(list.get(w)))
                .setPositiveButton("关", null)
                .show();
    }

    /** 开一条库条目：能跑的按原路径载入，没接入的给明确提示，不静默失败。 */
    private void openEntry(RomEntry e) {
        SystemDef d = e.def();
        if (e.missing) {
            Toast.makeText(this, "文件不在了，可能被移动或删除。点「扫描」重新索引", Toast.LENGTH_LONG).show();
            return;
        }
        if (d == null) {
            Toast.makeText(this, "认不出这个文件的机种", Toast.LENGTH_SHORT).show();
            return;
        }
        // 【0.1.230】GBA / GB / GBC / SFC 有两条路线，先让用户选，不替他决定
        // 【0.1.303】只有主机那条的机种（PS1）直接进，不弹「副屏本地」这种点了会失败的选项
        if (d.nativeRetro()) {
            if (d.webPlayable()) {
                showRouteChoice(e, d);
            } else {
                proceedNative(e, d);
            }
            return;
        }
        if (!d.runnable()) {
            if (d.webPlayable()) {
                showWebPlayEntry(e, d);
                return;
            }
            Toast.makeText(this, d.label + "：走浏览器通道，" + d.note, Toast.LENGTH_LONG).show();
            return;
        }
        proceedNative(e, d);
    }

    /**
     * 【0.1.230】双路线选择：主机 native 投屏（帧率最好、按键走主机）或副屏本地（主机不出画面）。
     * 选完各自走自己的路径，别做成「先试 native 失败再降级」——降级会让人以为是 bug。
     */
    private void showRouteChoice(RomEntry e, SystemDef d) {
        String[] items = new String[]{
                "投屏运行（主机 " + (SystemDef.MODE_RETRO.equals(d.mode) ? coreNameFor(d) : "内核") + "）",
                "副屏本地运行（浏览器内核）"
        };
        new AlertDialog.Builder(this)
                .setTitle(d.label + " · 选运行路线")
                .setItems(items, (dlg, w) -> {
                    if (w == 0) proceedNative(e, d);
                    else showWebPlayEntry(e, d);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private String coreNameFor(SystemDef d) {
        if ("snes".equals(d.id)) return "Snes9x";
        // 【0.1.303】PS1 走 PCSX-ReARMed
        if ("ps1".equals(d.id)) return "PCSX-ReARMed";
        if ("md".equals(d.id) || "gg".equals(d.id) || "sms".equals(d.id)) return "Genesis Plus GX";
        return "mGBA";
    }

    /** 主机 native 路径（0.1.230 起 NES / GBA / GB / GBC / SFC 共用）。 */
    private void proceedNative(RomEntry e, SystemDef d) {
        // 【1.0.10】先判 3DS 补丁 / DLC：点开它只会弹「不能单独运行」，
        // 不能顺手记成「上次玩」——记了主页就顶着「继续：XX补丁」，一点只弹拦截。
        // （折叠区让补丁变得容易点到，这个顺序问题必须提前解决）
        boolean nonBaseCia = false;
        if (e.path != null) {
            File probe = new File(e.path);
            String pn = probe.getName().toLowerCase(java.util.Locale.ROOT);
            nonBaseCia = pn.endsWith(".cia") && classify3dsTitle(RomStore.titleIdFromCia(probe)) != 0;
        }
        if (!nonBaseCia) library.markPlayed(e);
        // 记住身份：存档槽按 (机种, romId) 分目录，和副屏走的是同一套
        curSys = d.id;
        curRomId = e.romId == null ? "" : e.romId;
        curRomName = e.name == null ? "" : e.name;
        refreshSlotLabel();
        if (e.path != null) {
            File f = new File(e.path);
            if (!f.isFile()) {
                Toast.makeText(this, "文件不在了", Toast.LENGTH_SHORT).show();
                return;
            }
            // 【e11】装成标题的条目：文件是 content/00000000.app，名字得用游戏名，
            // 否则主页「上次」会变成「00000000.app」。
            // 【0.1.273】补丁/DLC 不记「上次」（判据见上面 nonBaseCia）
            if (!nonBaseCia) RomStore.saveLocalRom(this, f, is3dsTitlePath(f) ? e.name : null);
            loadRomFile(f);
        } else if (e.uri != null) {
            RomStore.saveRom(this, Uri.parse(e.uri), e.name);
            loadRomUri(Uri.parse(e.uri), e.name);
        }
        library.save();
        showHome();
    }

    private void showRomDetail(RomEntry e) {
        SystemDef d = e.def();
        String where = e.path != null ? e.path : (e.uri != null ? e.uri : "（没有位置信息）");
        // 【1.0.1】详情压到 4 行：长按弹窗首要目标是「能做什么」，长路径 + 散文会把
        // 操作项顶到屏幕外（真机实测要滚动才看到第一个操作）。完整路径去「库信息」看。
        String text = (d == null ? "未分类" : d.label) + " · " + formatSize(displayBytes(e))
                + " · " + tailPath(where, 2);

        // 【1.0.1】从三按钮弹窗改成列表：渲染方式是「这款 ROM 自己的事」，放在这里比塞进
        // 设置页一层层翻要直观；体检项只在开发者菜单打开时出现。
        final boolean nds = d != null && SystemDef.MODE_NDS.equals(d.mode);
        final String gc = nds ? gameCodeOfEntry(e) : "";
        final java.util.List<String> items = new java.util.ArrayList<>();
        final java.util.List<Integer> ids = new java.util.ArrayList<>();
        items.add("立即载入"); ids.add(1);
        if (!gc.isEmpty()) {
            items.add("渲染方式：" + renderLabel(renderOf(gc))); ids.add(2);
        }
        if (!gc.isEmpty() && debugItemsOn()) {
            items.add("ROM 体检"); ids.add(3);
        }
        items.add("移进回收站"); ids.add(4);
        // 不给「关闭」项：点弹窗外或返回键都能关，省一行给操作项腾位置

        // 【1.0.1】setMessage 和 setItems 同时用，深色主题下列表项会继承系统浅色底，
        // 整块糊成白块（真机实测）。这里自己搭：详情在上、操作项在下，配色跟全局一致。
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(8), dp(22), dp(6));

        TextView msg = new TextView(this);
        msg.setText(text);
        msg.setTextSize(12f);
        msg.setTextColor(UI_MUTED);
        // 单行 + 中间省略：路径太长就掐中间，保证 4 个操作项不被迫滚动
        msg.setSingleLine(true);
        msg.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        msg.setLineSpacing(dp(2), 1f);
        // 详情放最后（见下面的 addView 顺序）：先给「能做什么」，往下才是参考信息

        final AlertDialog[] dlgRef = new AlertDialog[1];
        for (int i = 0; i < items.size(); i++) {
            final int id = ids.get(i);
            TextView row = new TextView(this);
            row.setText(items.get(i));
            row.setTextSize(16f);
            row.setTextColor(id == 5 ? UI_MUTED : UI_ACCENT);
            row.setPadding(0, dp(12), 0, dp(12));
            row.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                if (id == 1) {
                    openEntry(e);
                } else if (id == 2) {
                    showRomRenderPicker(e, gc);
                } else if (id == 3) {
                    RomStore.Entry se = toStoreEntry(e);
                    if (se == null) {
                        Toast.makeText(this, "读不到文件位置（授权失效或文件被删）",
                                Toast.LENGTH_LONG).show();
                    } else {
                        showRomDiag(se);
                    }
                } else if (id == 4) {
                    confirmTrash(e);
                }
            });
            box.addView(row);
        }
        box.addView(msg);

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(box);
        dlgRef[0] = new AlertDialog.Builder(this)
                .setTitle("ROM 详情")
                .setView(sv)
                .create();
        dlgRef[0].show();
    }

    /** 库条目 → RomStore.Entry（体检 / 读头那几个老方法要这个类型）。 */
    private RomStore.Entry toStoreEntry(RomEntry e) {
        java.io.File f = e.path == null ? null : new java.io.File(e.path);
        Uri u = e.uri == null ? null : Uri.parse(e.uri);
        if (f == null && u == null) return null;
        return new RomStore.Entry(u, f, e.name, e.size);
    }

    /** 只读 0x200 头拿 game code；读不到返回空串（调用方就只给通用项）。 */
    private String gameCodeOfEntry(RomEntry e) {
        RomStore.Entry se = toStoreEntry(e);
        if (se == null) return "";
        byte[] hdr = readHeaderBytes(se);
        return hdr == null ? "" : gameCodeOf(hdr);
    }

    /** 深色主题下的选项列表回调。 */
    private interface OnPick {
        void onPick(int index);
    }

    /**
     * 【1.0.1】深色底的可点列表弹窗。
     *
     * 为什么不用 setItems：AlertDialog 的 list 项继承系统浅色底和深色字，深色主题下会
     * 出现一整块白底（真机实测，`_vh.png`），跟全 app 的配色割裂。这里自己搭行，
     * 文字用主色，当前值用正文色，风格跟主页/设置页一致。
     */
    private void showDarkList(String title, String[] options, int highlight, OnPick onPick) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(6), dp(22), dp(6));
        final AlertDialog[] ref = new AlertDialog[1];
        for (int i = 0; i < options.length; i++) {
            final int idx = i;
            TextView row = new TextView(this);
            // 当前值用「●」+ 正文色，其余用等宽空格对齐，一眼看出现在生效的是哪档
            row.setText((i == highlight ? "● " : "\u00A0\u00A0 ") + options[i]);
            row.setTextSize(16f);
            row.setTextColor(i == highlight ? UI_TEXT : UI_ACCENT);
            row.setPadding(0, dp(13), 0, dp(13));
            row.setOnClickListener(v -> {
                if (ref[0] != null) ref[0].dismiss();
                onPick.onPick(idx);
            });
            box.addView(row);
        }
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(box);
        ref[0] = new AlertDialog.Builder(this).setTitle(title).setView(sv).create();
        ref[0].show();
    }

    /** 这颗 ROM 的渲染方式：跟随全局 / 强制软 1x / 强制画质。 */
    private void showRomRenderPicker(RomEntry e, String gc) {
        final String cur = renderOf(gc);
        String[] opts = {
                "跟随全局（默认） —— 全局档 + 本机实测",
                "强制软 1x —— CPU 软渲染，最稳最糙",
                "强制画质 —— GL + 全局倍率"
        };
        int hl = "soft".equals(cur) ? 1 : ("hq".equals(cur) ? 2 : 0);
        showDarkList("渲染方式：" + e.name, opts, hl, w -> {
            String v = w == 0 ? "auto" : (w == 1 ? "soft" : "hq");
            setRenderOf(gc, v);
            Toast.makeText(this, "已设为「" + renderLabel(v) + "」，重新载入这颗 ROM 生效",
                    Toast.LENGTH_LONG).show();
            showRomDetail(e);
        });
    }

    /** 删除走回收站（保留 7 天，可还原），真删由过期清理负责。 */
    private void confirmTrash(RomEntry e) {
        new AlertDialog.Builder(this)
                .setTitle("删除 " + e.name)
                .setMessage("会移进回收站（DualPane/trash/），保留 7 天，期间可还原。\n"
                        + "不是立即永久删除。")
                .setPositiveButton("移进回收站", (d2, w2) -> {
                    boolean ok = library != null && library.trash(e);
                    Toast.makeText(this, ok ? "已移进回收站" : "移动失败（文件不在或没有权限）",
                            Toast.LENGTH_LONG).show();
                    if (ok) refreshLibrary(true);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 只留路径最后 keep 段，前面用「…/」代替（长按弹窗里放不下完整 SAF 路径）。 */
    private static String tailPath(String p, int keep) {
        if (p == null || p.isEmpty()) return "";
        if (p.startsWith("content://")) {
            // SAF 的 content:// 是长串 id，没有可读性，只留尾巴
            return p.length() > 40 ? "…" + p.substring(p.length() - 40) : p;
        }
        String[] seg = p.split("/");
        if (seg.length <= keep + 1) return p;
        StringBuilder s = new StringBuilder("…");
        for (int i = Math.max(0, seg.length - keep); i < seg.length; i++) {
            s.append("/").append(seg[i]);
        }
        return s.toString();
    }

    private static String formatSize(long bytes) {
        if (bytes <= 0) return "大小未知";
        if (bytes < 1024L * 1024L) return (bytes / 1024) + " KB";
        if (bytes < 1024L * 1024L * 1024L) return String.format(java.util.Locale.US,
                "%.1f MB", bytes / 1024.0 / 1024.0);
        return String.format(java.util.Locale.US, "%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0);
    }

    /**
     * 【0.1.315】PS1 的库条目是 .cue（几十字节的索引），镜像 .bin 走 cue 指路、不入库。
     * 直接拿 .size 显示就变成「0 KB」，看着像文件坏了。这里按 cue 里的 FILE "xxx.bin"
     * 把镜像体积补算出来，只影响显示，不动 RomEntry.size（那是 romId 与去重的依据）。
     */
    private static long displayBytes(RomEntry e) {
        if (e == null) return 0;
        if (e.path == null || !e.path.toLowerCase(java.util.Locale.ROOT).endsWith(".cue")) return e.size;
        long img = cueImageBytes(new java.io.File(e.path));
        return img > 0 ? img : e.size;
    }

    /** 累加 cue 里所有 FILE 行的镜像体积；坏行/找不到就当 0，让调用方退回原值。 */
    private static long cueImageBytes(java.io.File cue) {
        long total = 0;
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.io.FileInputStream(cue), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String t = line.trim();
                if (!t.regionMatches(true, 0, "FILE", 0, 4)) continue;
                int a = t.indexOf('"'), b = a < 0 ? -1 : t.indexOf('"', a + 1);
                if (a < 0 || b <= a) continue;
                // cue 里可能是 Windows 绝对路径，只取 basename 再拼 cue 所在目录
                String name = new java.io.File(t.substring(a + 1, b)).getName();
                java.io.File img = new java.io.File(cue.getParentFile(), name);
                if (img.isFile()) total += img.length();
            }
        } catch (Throwable ignored) {
        }
        return total;
    }

    // ---------- 【0.1.267】金手指投放目录说明 ----------

    /**
     * 告诉用户两个目录在哪、放什么文件、怎么命名。不放上传和删除按钮 —— 这里只是「说明书」，
     * 真要放文件用系统文件管理器更顺手，所以给了「复制路径」省得一层层点。
     */
    private void showCheatDirs() {
        java.io.File d3 = CheatImporter.dropDir(true);
        java.io.File dn = CheatImporter.dropDir(false);
        String p3 = d3 == null ? "（库目录不可用）" : d3.getAbsolutePath();
        String pn = dn == null ? "（库目录不可用）" : dn.getAbsolutePath();
        String[] l3 = d3 == null ? null : d3.list();
        String[] ln = dn == null ? null : dn.list();
        int n3 = l3 == null ? 0 : l3.length;
        int nn = ln == null ? 0 : ln.length;

        String msg = "放进去就能用，不用点「导入」。\n\n"
                + "【3DS】  " + p3 + "\n"
                + "  · 文件名 = 游戏 ID（16 位），如 00040000000AFD00.txt\n"
                + "  · 内容 = Gateway 格式：[名字] 一行标题，下面每行 8+8\n"
                + "  · 现有 " + n3 + " 个文件\n\n"
                + "【NDS】  " + pn + "\n"
                + "  · 文件名 = ROM 名（塞尔达传说 灵魂轨迹.nds.txt）或 4 位游戏码（BKIJ.txt）\n"
                + "  · 也可以直接丢 usrcheat.dat 整库，只会取当前这款游戏的条目\n"
                + "  · 现有 " + nn + " 个文件\n\n"
                + "导入的条目一律默认不勾：进游戏 → 工具 → 金手指，逐条勾上即生效，勾选记在本机。\n"
                + "想换新版金手指就覆盖原文件，重扫目录只更新代码，不会清掉你已经勾好的。";

        new AlertDialog.Builder(this)
                .setTitle("金手指目录")
                .setMessage(msg)
                .setPositiveButton("复制路径", (d, w) -> {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(
                                    android.content.Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText(
                                "DualPane cheats", p3 + "\n" + pn));
                        Toast.makeText(MainActivity.this, "路径已复制",
                                Toast.LENGTH_SHORT).show();                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    // ---------- 【0.1.250-e11】存储管理：已装标题的占用与删除 ----------

    private android.widget.TextView storageHead;
    private LinearLayout storageList;
    private android.view.ViewGroup storageOverlay;

    /** 页面：页头（总量/可用）+ 按游戏分组的卡片。删除后就地刷新，不关对话框。 */
    private void showStorageManager() {
        android.view.ViewGroup content = findViewById(android.R.id.content);
        if (content == null || (storageOverlay != null && storageOverlay.getParent() != null)) return;

        android.widget.FrameLayout frame = new android.widget.FrameLayout(this);
        frame.setBackgroundColor(0xFF0B100D);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView title = new TextView(this);
        title.setText("存储管理");
        title.setTextSize(20f);
        title.setTextColor(0xFFF2F4F2);
        root.addView(title);

        TextView tip = new TextView(this);
        tip.setText("点一项可以删掉它的更新包 / DLC，或者整款删掉腾空间。删更新保留本体，删本体默认保留存档。");
        tip.setTextSize(12f);
        tip.setTextColor(0xFF93ACA0);
        tip.setPadding(0, dp(4), 0, dp(8));
        root.addView(tip);

        storageHead = new TextView(this);
        storageHead.setTextColor(UI_ACCENT);
        storageHead.setTextSize(13f);
        storageHead.setPadding(0, 0, 0, dp(6));
        root.addView(storageHead);

        storageList = new LinearLayout(this);
        storageList.setOrientation(LinearLayout.VERTICAL);

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(storageList);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        slp.topMargin = dp(4);
        root.addView(sv, slp);

        Button close = button("关闭", v -> dismissStorageManager());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(10);
        root.addView(close, clp);

        frame.addView(root, new android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(frame, new android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        storageOverlay = frame;
        refreshStorage();
    }

    /** 叠在存储页上的一层暗底 + 面板；返回面板本身，按钮往里加。 */
    private LinearLayout storagePrompt(String title, String body) {
        if (storageOverlay == null) return null;
        dismissStoragePanel();

        android.widget.FrameLayout scrim = new android.widget.FrameLayout(this);
        scrim.setBackgroundColor(0xB3000000);
        scrim.setClickable(true);
        scrim.setOnClickListener(v -> dismissStoragePanel());
        storageOverlay.addView(scrim, new android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setClickable(true);
        panel.setPadding(dp(14), dp(12), dp(14), dp(12));
        panel.setBackground(cardBg("#1A2A20", "#15211A"));

        if (title != null) {
            TextView t = new TextView(this);
            t.setText(title);
            t.setTextSize(16f);
            t.setTextColor(0xFFF2F4F2);
            panel.addView(t);
        }
        if (body != null) {
            TextView b = new TextView(this);
            b.setText(body);
            b.setTextSize(13f);
            b.setTextColor(0xFFD9E3DC);
            b.setLineSpacing(dp(2), 1f);
            b.setPadding(0, dp(6), 0, dp(4));
            panel.addView(b);
        }

        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(24), dp(16), dp(24), dp(16));
        lp.gravity = Gravity.CENTER;
        scrim.addView(panel, lp);
        return panel;
    }

    private void dismissStoragePanel() {
        if (storageOverlay == null) return;
        while (storageOverlay.getChildCount() > 1) {
            storageOverlay.removeViewAt(storageOverlay.getChildCount() - 1);
        }
    }

    private void dismissStorageManager() {
        dismissStoragePanel();
        if (storageOverlay != null) {
            android.view.ViewGroup p = (android.view.ViewGroup) storageOverlay.getParent();
            if (p != null) p.removeView(storageOverlay);
        }
        storageOverlay = null;
        storageHead = null;
        storageList = null;
    }

    private void refreshStorage() {
        if (storageList == null) return;
        storageList.removeAllViews();
        java.util.List<TitleStore.Group> groups = TitleStore.groups(this);
        long used = 0;
        for (TitleStore.Group g : groups) used += g.total();
        int count = 0;
        for (TitleStore.Group g : groups) if (g.base() != null) count++;
        if (storageHead != null) {
            String extra = groups.size() > count
                    ? "（另有 " + (groups.size() - count) + " 组只有补丁 / DLC）" : "";
            storageHead.setText("已装 " + count + " 款 · 标题占用 " + formatSize(used) + extra
                    + "\n可用空间 " + formatSize(TitleStore.freeBytes(this)));
        }
        if (groups.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("虚拟 SD 卡上还没有装好的标题。\n从游戏库点 .cia 安装后会出现在这里。");
            empty.setTextSize(13f);
            empty.setTextColor(0xFF93ACA0);
            empty.setPadding(0, dp(12), 0, dp(8));
            storageList.addView(empty);
        } else {
            for (TitleStore.Group g : groups) storageList.addView(storageCard(g));
        }
        storageList.addView(residueCard());
    }

    /**
     * 【e11】残留副本区：同一款 ROM 在库根目录和私有 files/roms 里各一份时，
     * 私有那份是历史拷贝，清掉只留根目录的原件。没有副本时也要说一句，别让人以为漏了。
     */
    private android.view.View residueCard() {
        java.util.List<ResidueStore.Item> items;
        try {
            items = ResidueStore.scan(this);
        } catch (Throwable t) {
            items = new java.util.ArrayList<>();
        }
        boolean empty = items.isEmpty();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        box.setBackground(cardBg("#16241C", "#121D17"));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        box.setLayoutParams(lp);

        TextView tv = new TextView(this);
        if (empty) {
            tv.setText("残留副本：没有。\n（同一款 ROM 只占一份空间）");
        } else {
            tv.setText("残留副本：" + items.size() + " 个重复文件 · 可释放 "
                    + formatSize(ResidueStore.total(items)) + "\n"
                    + "只删应用私有目录那份，库根目录原件保留");
        }
        tv.setTextSize(13f);
        tv.setLineSpacing(dp(2), 1f);
        tv.setTextColor(empty ? 0xFF93ACA0 : 0xFFFFE0A0);
        box.addView(tv);

        if (!empty) {
            Button b = button("清理这 " + items.size() + " 个副本", v -> showResidueActions());
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            blp.topMargin = dp(6);
            box.addView(b, blp);
        }
        return box;
    }

    private void showResidueActions() {
        java.util.List<ResidueStore.Item> items;
        try {
            items = ResidueStore.scan(this);
        } catch (Throwable t) {
            items = new java.util.ArrayList<>();
        }
        if (items.isEmpty()) {
            Toast.makeText(this, "没有残留副本了", Toast.LENGTH_SHORT).show();
            refreshStorage();
            return;
        }
        StringBuilder body = new StringBuilder("将删掉应用私有目录里的重复副本：\n");
        int show = Math.min(items.size(), 6);
        for (int i = 0; i < show; i++) {
            body.append("· ").append(items.get(i).name)
                    .append("（").append(formatSize(items.get(i).bytes)).append("）\n");
        }
        if (items.size() > show) body.append("· 还有 ").append(items.size() - show).append(" 个…\n");
        body.append("\n释放约 ").append(formatSize(ResidueStore.total(items)));

        LinearLayout panel = storagePrompt("清理残留副本", body.toString());
        if (panel == null) return;
        final java.util.List<ResidueStore.Item> targets = items;
        Button del = button("清理", v -> {
            dismissStoragePanel();
            long freed = ResidueStore.deleteAll(targets);
            Toast.makeText(this, "已清理 " + targets.size() + " 个副本，释放 "
                    + formatSize(freed), Toast.LENGTH_LONG).show();
            refreshStorage();
            refreshLibrary(true);
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(4);
        panel.addView(del, blp);
        panel.addView(button("取消", v -> dismissStoragePanel()));
    }

    private android.view.View storageCard(TitleStore.Group g) {
        TextView tv = new TextView(this);
        StringBuilder sb = new StringBuilder(g.name).append('\n');
        TitleStore.Item base = g.base(), upd = g.update(), dlc = g.dlc();
        if (base != null) sb.append("本体 ").append(formatSize(base.contentBytes));
        else sb.append("本体 无");
        if (upd != null) sb.append(" · 更新 ").append(formatSize(upd.contentBytes));
        else sb.append(" · 更新 无");
        if (dlc != null) sb.append(" · DLC ").append(formatSize(dlc.contentBytes));
        else sb.append(" · DLC 无");
        sb.append(" · 合计 ").append(formatSize(g.total()));
        if (base != null) {
            long save = base.saveBytes + base.extBytes;
            if (save > 0) sb.append("\n存档 ").append(formatSize(save));
            sb.append("  ").append(base.titleId);
        } else {
            sb.append("\n没有本体，只有补丁 / DLC（可能是给 .3ds 文件直载用的）");
        }
        // 【1.0.6】源安装包：装完没删的那份 .cia，单独列出来，能一键删
        RomStore.SourceRec srcRec = groupSource(g);
        if (srcRec != null) {
            sb.append("\n源包 ").append(srcRec.name).append("  ").append(formatSize(srcRec.size)).append("（可删）");
        }
        tv.setText(sb.toString());
        tv.setTextSize(13f);
        tv.setLineSpacing(dp(2), 1f);
        tv.setPadding(dp(12), dp(10), dp(12), dp(10));
        tv.setBackground(cardBg("#16241C", "#121D17"));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(v -> showStorageActions(g));
        return tv;
    }

    /** 单项可删的内容：更新、DLC、整款（保留存档）、彻底删（含存档）。 */
    private void showStorageActions(TitleStore.Group g) {
        java.util.ArrayList<String> labels = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> what = new java.util.ArrayList<>();
        TitleStore.Item base = g.base(), upd = g.update(), dlc = g.dlc();
        if (upd != null) {
            labels.add("删除更新包 · 释放 " + formatSize(upd.contentBytes));
            what.add(1);
        }
        if (dlc != null) {
            labels.add("删除 DLC · 释放 " + formatSize(dlc.contentBytes));
            what.add(2);
        }
        if (base != null) {
            labels.add("删除这款游戏（保留存档）· 释放 " + formatSize(storageRelease(g, false)));
            what.add(3);
            labels.add("彻底删除（连存档一起）· 释放 " + formatSize(storageRelease(g, true)));
            what.add(4);
        }
        // 【1.0.6】源安装包单独一项：删了不影响游戏，只是把那份 .cia 还给你
        RomStore.SourceRec srcRec = groupSource(g);
        if (srcRec != null) {
            labels.add("删除源安装包 · 释放 " + formatSize(srcRec.size));
            what.add(5);
        }
        if (labels.isEmpty()) {
            Toast.makeText(this, "这一项没有可删的内容", Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout panel = storagePrompt(g.name, "选一项删掉：");
        if (panel == null) return;
        for (int i = 0; i < labels.size(); i++) {
            final int w = what.get(i);
            Button b = button(labels.get(i), v -> confirmStorageDelete(g, w));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            blp.topMargin = dp(4);
            panel.addView(b, blp);
        }
        panel.addView(button("取消", v -> dismissStoragePanel()));
    }

    private void confirmStorageDelete(TitleStore.Group g, int what) {
        boolean withSave = what == 4;
        long release;
        String body;
        switch (what) {
            case 1:
                release = g.update().contentBytes;
                body = "将删除更新包（" + g.update().titleId + "）。\n游戏本体和存档保留，但依赖补丁的游戏可能退回旧版本。";
                break;
            case 2:
                release = g.dlc().contentBytes;
                body = "将删除 DLC（" + g.dlc().titleId + "）。\n游戏本体和存档保留。";
                break;
            case 3:
                release = storageRelease(g, false);
                body = "将删除这款游戏的本体、更新和 DLC；存档保留，以后重装可以接着玩。";
                break;
            case 5: {
                RomStore.SourceRec r = groupSource(g);
                release = r != null ? r.size : 0;
                body = "将删除源安装包" + (r != null ? " " + r.name : "")
                        + "。\n游戏已经装好，删掉不影响运行；以后要重装，把它放回来再装一次即可。";
                break;
            }
            default:
                release = storageRelease(g, true);
                body = "将删除这款游戏的全部内容，连存档一起。删掉后存档无法恢复。";
                break;
        }
        LinearLayout panel = storagePrompt("删除确认", body + "\n\n释放约 " + formatSize(release));
        if (panel == null) return;
        Button del = button("删除", v -> {
            dismissStoragePanel();
            doStorageDelete(g, what);
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(4);
        panel.addView(del, blp);
        panel.addView(button("取消", v -> dismissStoragePanel()));
    }

    private void doStorageDelete(TitleStore.Group g, int what) {
        boolean withSave = what == 4;
        long freed = 0;
        // 【1.0.6】删源安装包：不动 title 目录，只删那份 .cia 并清记录
        if (what == 5) {
            for (TitleStore.Item it : g.items) {
                long tid = parseTid(it.titleId);
                RomStore.SourceRec r = RomStore.sourceFor(this, tid);
                if (r == null) continue;
                File f = new File(r.path);
                if (f.delete()) freed += r.size;
                RomStore.removeSource(this, tid);
            }
            Toast.makeText(this, freed > 0
                            ? "源安装包已删除，释放 " + formatSize(freed)
                            : "源包删不掉（可能被别的应用占用），请到文件管理器手动删",
                    Toast.LENGTH_LONG).show();
            refreshStorage();
            return;
        }
        java.util.List<TitleStore.Item> targets = new java.util.ArrayList<>();
        if (what == 3 || what == 4) targets.addAll(g.items);
        else if (what == 1) targets.add(g.update());
        else if (what == 2) targets.add(g.dlc());

        for (TitleStore.Item it : targets) {
            if (it == null) continue;
            long before = TitleStore.dirBytes(it.dir);
            long got = TitleStore.delete(this, it, withSave && it.kind == TitleStore.KIND_BASE);
            if (got <= 0) got = before;
            freed += got;
            try {
                RomStore.removeTitleInstallByTitleId(this,
                        Long.parseLong(it.titleId, 16));
            } catch (Throwable ignored) {
            }
        }
        // 目录还在说明没删干净：把原因说清楚，别只弹一句失败
        boolean stuck = false;
        for (TitleStore.Item it : targets) {
            if (it != null && new File(it.dir, "content").exists()) stuck = true;
        }
        if (stuck) {
            Toast.makeText(this, "部分内容删不掉（可能正在运行这款游戏，先退出再试）"
                    + "\n已释放 " + formatSize(freed), Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, "已删除，释放 " + formatSize(freed), Toast.LENGTH_LONG).show();
        }
        refreshStorage();
        refreshLibrary(true);
    }

    /** 删这一款能释放多少：withSave=false 只算 content，true 再加存档。 */
    private long storageRelease(TitleStore.Group g, boolean withSave) {
        long n = 0;
        for (TitleStore.Item i : g.items) {
            n += i.contentBytes;
            if (withSave) n += i.saveBytes + i.extBytes;
        }
        return n;
    }

    /** 【1.0.6】这一组里任一项的源安装包记录（本体优先，其次更新 / DLC）。 */
    private RomStore.SourceRec groupSource(TitleStore.Group g) {
        for (TitleStore.Item it : g.items) {
            RomStore.SourceRec r = RomStore.sourceFor(this, parseTid(it.titleId));
            if (r != null) return r;
        }
        return null;
    }

    /** title id 是 16 位无符号十六进制，超过 Long.MAX 必须按无符号解析。 */
    private static long parseTid(String hex16) {
        try {
            return Long.parseUnsignedLong(hex16, 16);
        } catch (Throwable t) {
            return 0L;
        }
    }

    /** 【1.0.6】从 content 路径反推 title id（.../title/&lt;hi8&gt;/&lt;lo8&gt;/content/x.app）；不是返回 0。 */
    private static long titleIdOfPath(String path) {
        if (path == null) return 0;
        int i = path.indexOf("/title/");
        if (i < 0) return 0;
        String[] seg = path.substring(i + 7).split("/");
        if (seg.length < 2) return 0;
        try {
            return Long.parseUnsignedLong(seg[0] + seg[1], 16);
        } catch (Throwable t) {
            return 0L;
        }
    }

    private void showSettings() {        if (homePage != null) homePage.setVisibility(android.view.View.GONE);
        if (pageLibrary != null) pageLibrary.setVisibility(android.view.View.GONE);
        if (pageSettings != null) {
            pageSettings.setVisibility(android.view.View.VISIBLE);
            refreshStreamInfo();
        }
        // 0.1.239：设置页每次打开都重算渲染后端文案（偏好 / 本进程实装库）
        updateVkBtn();
        // 0.1.305：PS1 BIOS 状态也每次重算（用户可能在别处放进了新 BIOS）
        refreshPs1BiosText();
        updateNav(2);
    }

    /** 【0.1.261】主页「串流副屏」：直接跳到配对页（设置页 → 副屏与推流），二维码和地址就在那 */
    private void openPairingPage() {
        showSettings();
        android.view.View[] p = sectionParts.get("stream");
        if (p == null) return;
        p[1].setVisibility(android.view.View.VISIBLE);
        ((TextView) p[0]).setText("▾  副屏与推流");
        getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                .putBoolean("sec_stream", true).apply();
        final android.view.View head = p[0];
        head.post(() -> {
            if (settingsScroll != null) {
                settingsScroll.smoothScrollTo(0, Math.max(0, head.getTop() - dp(8)));
            }
            p[1].requestFocus();
        });
    }

    private void showHome() {
        if (pageSettings != null) pageSettings.setVisibility(android.view.View.GONE);
        if (pageLibrary != null) pageLibrary.setVisibility(android.view.View.GONE);
        if (homePage != null) homePage.setVisibility(android.view.View.VISIBLE);
        // 0.1.239：回主页时主按钮文案要跟着内核/上次 ROM 状态重算
        updateStartBtn();
        if (romText != null) refreshRomText();
        updateNav(0);
    }

    /** 本机可被局域网访问的 IPv4：优先 Wi-Fi（wlan0），拿不到再看其它网卡 */

    /**
     * 推流信息：网址 + 二维码 + 在线设备。
     * 网址必须用真实网卡地址——电视手输时敲不进 0.0.0.0。
     */
    private void refreshStreamInfo() {
        if (urlText == null) return;
        String ip = localIp();
        String url = remoteUrl(ip);
        // 有线（USB 网络共享）和无线各给一条：前者画质自动抬到 q92、2 倍放大不吃带宽
        String usb = usbIp();
        String wifi = "";
        if (!usb.isEmpty()) {
            try {
                for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    boolean wifiLike = nif.getName().toLowerCase().startsWith("wlan");
                    if (!wifiLike) continue;
                    for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                        if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                            wifi = a.getHostAddress();
                            break;
                        }
                    }
                    if (!wifi.isEmpty()) break;
                }
            } catch (Exception ignored) {
            }
        }
        StringBuilder info = new StringBuilder(url);
        if (!usb.isEmpty()) info.append("\nUSB 直连（有线，画质优先 q92）");
        if (!usb.isEmpty() && !wifi.isEmpty()) info.append("\nWiFi：").append(remoteUrl(wifi));
        urlText.setText(info.toString());

        if (deviceText != null) {
            // 设备数 / 推流条数统一由 refreshDeviceLabel 写，避免两处文案在 500ms 轮询里互相覆盖
            refreshDeviceLabel();
        }

        // 二维码生成统一交给现有的 500ms 轮询（makeQr），这里不重复画
        if (qrView != null && !ip.isEmpty() && !url.equals(qrFor)) {
            qrFor = url;
            Bitmap qr = makeQr(url);
            if (qr != null) qrView.setImageBitmap(qr);
        }
    }

    /**
     * 副屏入口地址（0.1.136）：默认 WebRTC 页（/rtc-page），
     * 切到兼容模式时回 MJPEG 页（/）。地址、二维码都跟着这个走。
     */
    private String remoteUrl(String ip) {
        if (ip == null || ip.isEmpty()) return "（未连 WiFi，先连上局域网）";
        boolean rtc = getSharedPreferences("dp_pref", MODE_PRIVATE)
                .getBoolean("streamRtc", true);
        return "http://" + ip + ":" + MjpegServer.PORT + (rtc ? "/rtc-page" : "/");
    }

    /** C-2：协议自测页地址（浏览器里验证 caps → ws 帧 → 整数倍上屏） */
    private void showCapsUrl() {
        String ip = localIp();
        if (ip == null || ip.isEmpty() || "设备IP".equals(ip)) ip = usbIp();
        final String url = (ip == null || ip.isEmpty())
                ? "（未连网络，先连 WiFi 或 USB 共享）"
                : "http://" + ip + ":" + MjpegServer.PORT + "/caps-page";
        new AlertDialog.Builder(this)
                .setTitle("协议自测页（DP-Stream v1）")
                .setMessage(url + "\n\n副屏浏览器打开这个地址：\n"
                        + "· 报视口/帧率/锐化能力 → 调 /api/caps 拿主机建议（send/scale/mode）\n"
                        + "· 「开始收帧」走 /ws?sid=bottom，按整数倍最近邻上屏\n"
                        + "· 底部 HUD 看倍率与 KB/s，用来判断这台设备吃不吃得住")
                .setPositiveButton("复制地址", (d, w) -> {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(
                            android.content.ClipData.newPlainText("caps", url));
                    Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /**
     * 【0.1.300】副屏页面列表里的一行：标题（当前默认高亮）+ 地址 + 一句说明，点一下复制整条地址。
     * 抽出来是为了「常用 / 高级折叠」两组共用同一套渲染，恢复折叠不改行逻辑。
     */
    private void addPageRow(LinearLayout list, String name, String url, String note,
                            boolean isCur, boolean first) {
        final String clip = url;
        if (!first) {
            android.view.View line = new android.view.View(this);
            line.setBackgroundColor(0x22FFFFFF);
            list.addView(line, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(10), dp(9), dp(10), dp(9));
        TextView t1 = new TextView(this);
        t1.setText(name + (isCur ? "　· 当前默认" : ""));
        t1.setTextColor(isCur ? UI_ACCENT : UI_TEXT);
        t1.setTextSize(15f);
        row.addView(t1);
        TextView t2 = new TextView(this);
        t2.setText(url);
        t2.setTextColor(0xFF8FD3FF);
        t2.setTextSize(13f);
        t2.setPadding(0, dp(3), 0, dp(3));
        t2.setTextIsSelectable(true);
        row.addView(t2);
        TextView t3 = new TextView(this);
        t3.setText(note);
        t3.setTextColor(UI_MUTED);
        t3.setTextSize(12f);
        row.addView(t3);
        row.setOnClickListener(v -> {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(android.content.ClipData.newPlainText("dualpane-url", clip));
                Toast.makeText(this, "已复制：" + clip, Toast.LENGTH_SHORT).show();
            }
        });
        list.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    /**
     * 【0.1.295】副屏页面一览：把主机端所有副屏页面按「IP:端口 + 路径」列全，点一行复制整条地址。
     * 自动分流（`/` 按 UA 给页）只在 UA 认得出的时候管用——老设备被误判成新内核就是白屏、
     * 电视浏览器也可能不认 WebRTC；出了这种情况，用户在这里手动挑页面比猜路径快。
     */
    private void showPagePicker() {
        String ip = localIp();
        if (ip == null || ip.isEmpty() || "设备IP".equals(ip)) ip = usbIp();
        if (ip == null || ip.isEmpty()) {
            Toast.makeText(this, "还没连上局域网：先连 WiFi 或插 USB 共享", Toast.LENGTH_LONG).show();
            return;
        }
        final String base = "http://" + ip + ":" + MjpegServer.PORT;
        // 当前默认走哪条（0.1.136 的协议开关决定），列表里标出来，免得用户挑重
        final String cur = getSharedPreferences("dp_pref", MODE_PRIVATE)
                .getBoolean("streamRtc", true) ? "/rtc-page" : "/";
        final String[] names = {
                "页面导航（让副屏自己选）",
                "自动分流（默认）",
                "完整页 · WebRTC / MJPEG",
                "兼容版 · 双屏 MJPEG",
                "纯手柄（不显示画面）",
                "传 ROM 到主机"
        };
        final String[] paths = {
                "/pick", "/", "/rtc-page", "/pad-legacy",
                "/pad-page", "/rom-send"
        };
        final String[] notes = {
                "纯 HTML 菜单页（零 JS）：副屏在自己那端点一下选页，选过会记住；主机认不出的设备会自动落这页",
                "按 UA 自己分：认得出的直接给页，认不出的落到导航页",
                "rtc.html 一套页面，☰ 里切 WebRTC / MJPEG，新设备首选，60fps 低延迟",
                "老浏览器专用（IE / 旧 Edge / WP / 老安卓 / 老 Safari / Wii U）；卡顿时点右上角那颗球 →「慢速」",
                "整屏当手柄、不拉画面：新内核给 pad.html，老内核自动给兼容版的纯手柄档，不用自己判断",
                "把手机/电脑里的 ROM 推进主机库，传完主机菜单里直接能看到"
        };
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(14), dp(4), dp(14), dp(4));
        // 对话框自己是半透明的，内容区必须给不透明底色，否则后面的设置页文字会透上来
        list.setBackgroundColor(0xFF14181E);
        TextView hintRow = new TextView(this);
        hintRow.setText("4 条常用 + 2 条高级（折叠在下面）· 上下滑动 · 点一行就把整条地址拷到剪贴板");
        hintRow.setTextColor(UI_MUTED);
        hintRow.setTextSize(12f);
        hintRow.setPadding(dp(10), dp(6), dp(10), dp(6));
        list.addView(hintRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 【0.1.300】只折叠不删除：常用 4 条直接列，冷门的 2 条收进「高级」折叠区。
        // 顺序按实际会用到的主次排：自动分流 → 完整页 → 兼容版 → 导航页。
        // 【0.1.314】keypad / peek 下线；【0.1.315】纯手柄只剩一条（/pad-page 按 UA 分流），这里共 6 行。
        final int[] mainOrder = {1, 2, 3, 0};
        final int[] advOrder = {4, 5};
        for (int k = 0; k < mainOrder.length; k++) {
            int i = mainOrder[k];
            addPageRow(list, names[i], base + paths[i], notes[i], paths[i].equals(cur), k == 0);
        }

        final String advLabel = "高级 · 另外 2 条（纯手柄 / 传 ROM）";
        final LinearLayout advBox = new LinearLayout(this);
        advBox.setOrientation(LinearLayout.VERTICAL);
        advBox.setVisibility(android.view.View.GONE);
        for (int k = 0; k < advOrder.length; k++) {
            int i = advOrder[k];
            addPageRow(advBox, names[i], base + paths[i], notes[i], paths[i].equals(cur), k == 0);
        }
        final TextView advBtn = new TextView(this);
        advBtn.setText("▸ " + advLabel);
        advBtn.setTextColor(UI_ACCENT);
        advBtn.setTextSize(14f);
        advBtn.setPadding(dp(10), dp(12), dp(10), dp(12));
        advBtn.setOnClickListener(av -> {
            boolean open = advBox.getVisibility() == android.view.View.VISIBLE;
            advBox.setVisibility(open ? android.view.View.GONE : android.view.View.VISIBLE);
            advBtn.setText((open ? "▸ " : "▾ ") + advLabel);
        });
        list.addView(advBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        list.addView(advBox, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        android.widget.ScrollView sc = new android.widget.ScrollView(this);
        sc.addView(list);
        new AlertDialog.Builder(this)
                .setTitle("副屏页面地址（点一行复制）")
                .setView(sc)
                .setPositiveButton("关闭", null)
                .show();
    }

    private void refreshSendScaleLabel() {        if (sendScaleBtn == null) return;
        boolean native1 = server != null && server.sendScale() == 1;
        sendScaleBtn.setText(native1
                ? "副屏发帧：原生 1×（副屏自己放大/锐化）"
                : "副屏发帧：主机 2× 放大（老行为）");
    }

    private void toggleSendScale() {
        if (server == null) return;
        int next = server.sendScale() == 1 ? 2 : 1;
        server.setSendScale(next);
        getSharedPreferences("dp_pref", MODE_PRIVATE).edit().putInt("sendScale", next).apply();
        refreshSendScaleLabel();
        Toast.makeText(this, next == 1
                ? "改发原生帧：带宽约降到 1/4，副屏请切「像素」或「锐化」档看效果"
                : "恢复主机 2× 放大", Toast.LENGTH_LONG).show();
    }

    private void refreshSlotLabel() {
        if (slotBtn == null) return;
        slotBtn.setText(curRomId.isEmpty()
                ? "存档槽：（先载入一款 ROM）"
                : "存档槽：" + (curRomName.length() > 12
                        ? curRomName.substring(0, 12) + "…" : curRomName));
    }

    /** 存档槽界面：8 个槽，显示大小/时间；点槽再选「存到槽 / 用槽覆盖当前档」。 */
    private void showSlotDialog() {
        SaveStore store = MjpegServer.saveStore();
        if (store == null) {
            Toast.makeText(this, "存档目录还没就绪（进一次游戏库再回来）", Toast.LENGTH_LONG).show();
            return;
        }
        if (curRomId.isEmpty()) {
            Toast.makeText(this, "先载入一款 ROM，存档槽才有归属", Toast.LENGTH_LONG).show();
            return;
        }
        final String[] labels = new String[SaveStore.MAX_SLOTS];
        for (int i = 1; i <= SaveStore.MAX_SLOTS; i++) {
            long size = store.slotSize(curSys, curRomId, i);
            long at = store.slotAt(curSys, curRomId, i);
            labels[i - 1] = size <= 0
                    ? "槽 " + i + " · 空"
                    : "槽 " + i + " · " + formatSize(size) + " · " + timeAgo(at);
        }
        new AlertDialog.Builder(this)
                .setTitle("存档槽 · " + curRomName)
                .setItems(labels, (d, which) -> showSlotActions(store, which + 1))
                .setPositiveButton("关", null)
                .setNeutralButton("说明", (d, w) -> new AlertDialog.Builder(this)
                        .setTitle("存档槽说明")
                        .setMessage("「存到槽」= 当前存档复制进槽（旧槽先备份为 prev-*.srm）。\n"
                                + "「用槽」= 用槽里的内容覆盖当前存档（先落 auto 备份，seq +1）。\n\n"
                                + "存档身份：" + curSys + " / " + curRomId + "\n"
                                + "目录：saves/" + curSys + "/" + curRomId + "/slots/")
                        .setPositiveButton("知道了", null)
                        .show())
                .show();
    }

    private void showSlotActions(SaveStore store, int n) {
        boolean has = store.slotSize(curSys, curRomId, n) > 0;
        final String[] ops = has
                ? new String[]{"把当前存档存到槽 " + n, "用槽 " + n + " 覆盖当前存档"}
                : new String[]{"把当前存档存到槽 " + n};
        new AlertDialog.Builder(this)
                .setTitle("槽 " + n)
                .setItems(ops, (d, which) -> {
                    boolean ok;
                    if (which == 0) {
                        ok = store.saveCurrentToSlot(curSys, curRomId, n);
                    } else {
                        ok = store.useSlot(curSys, curRomId, n);
                    }
                    if (!ok) {
                        Toast.makeText(this, which == 0
                                ? "没有可存的当前存档（先在游戏里存一次）"
                                : "这个槽是空的，或用它写回失败", Toast.LENGTH_LONG).show();
                        return;
                    }
                    Toast.makeText(this, which == 0
                            ? "已存到槽 " + n
                            : "已用槽 " + n + " 覆盖当前存档，重进游戏后生效", Toast.LENGTH_LONG).show();
                    showSlotDialog();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void refreshPortLabel() {
        if (portBtn == null) return;
        portBtn.setText("端口：" + MjpegServer.PORT + "（点改）");
    }


    /** 改监听端口：落盘 + 当场重开监听（不重启 App、不断老连接）。 */
    private void editPort() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        input.setText(String.valueOf(MjpegServer.PORT));
        input.setSelection(input.getText().length());
        new AlertDialog.Builder(this)
                .setTitle("副屏端口")
                .setMessage("范围 1024~65535，默认 8080。\n"
                        + "改完会在新端口重开监听，副屏地址和二维码跟着变；"
                        + "已经连着的老连接不受影响，重新打开副屏页即可。")
                .setView(input)
                .setPositiveButton("改", (d, w) -> {
                    int p;
                    try {
                        p = Integer.parseInt(input.getText().toString().trim());
                    } catch (Throwable t) {
                        Toast.makeText(this, "端口要填数字", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (p < MjpegServer.PORT_MIN || p > MjpegServer.PORT_MAX) {
                        Toast.makeText(this, "端口要在 " + MjpegServer.PORT_MIN + "~"
                                + MjpegServer.PORT_MAX + " 之间", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    getSharedPreferences("dp_pref", MODE_PRIVATE).edit().putInt("port", p).apply();
                    boolean ok = server != null && server.setPort(p);
                    if (!ok && p != MjpegServer.PORT) MjpegServer.PORT = p;
                    refreshPortLabel();
                    refreshStreamInfo();
                    Toast.makeText(this, "端口改为 " + MjpegServer.PORT + "，副屏请用新地址",
                            Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void refreshProtoLabel() {
        if (protoBtn == null) return;
        boolean rtc = getSharedPreferences("dp_pref", MODE_PRIVATE)
                .getBoolean("streamRtc", true);
        protoBtn.setText(rtc ? "副屏协议：WebRTC（低延迟 60fps）"
                : "副屏协议：MJPEG（兼容老设备）");
    }

    private void refreshAudioLabel() {
        if (audioBtn == null) return;
        audioBtn.setText("声音输出：" + AudioOut.routeName(AudioOut.route()));
    }

    /** 仅主机 → 仅副屏 → 两端 → 仅主机，循环。改完立刻作用于正在播的那一路。 */
    private void cycleAudioRoute() {
        int next = (AudioOut.route() + 1) % 3;
        AudioOut.setRoute(next);
        refreshAudioLabel();
        Toast.makeText(this, "声音输出：" + AudioOut.routeName(next), Toast.LENGTH_SHORT).show();
    }

    private void refreshDeviceLabel() {
        java.util.List<Devices.Dev> list = Devices.snapshot();
        int online = 0;
        for (Devices.Dev d : list) if (Devices.online(d)) online++;
        // 【0.1.192】把 MJPEG 推流连接数也报出来：它和「设备台数」不是一回事。
        // 顶满上限时新副屏会被拒（页面一直「正在重连」），这里能一眼看出是不是排满了，
        // 排满就去踢掉闲置设备（踢出会连它的流一起释放）。
        int streams = server == null ? 0 : server.clientCount();
        int cap = MjpegServer.maxStreamClients();
        String tail = " · 推流 " + streams + "/" + cap + " 条"
                + " · 画面 " + WebRtcBridge.sessionCount() + " 路";
        if (devBtn != null) {
            if (list.isEmpty()) {
                devBtn.setText("已连接设备：无（副屏打开网页后自动登记）" + tail);
            } else {
                devBtn.setText("已连接设备：" + online + " 台在线 / 共 " + list.size()
                        + " 台" + tail + "（点此分配角色）");
            }
        }
        if (deviceText != null) {
            deviceText.setText(streams == 0 ? "在线设备：无（电视/手机打开上面的地址即可）"
                    : "在线设备：" + streams + " 条推流在线");
        }
    }

    /** 角色分配：显示设备 / 手柄 P1~P4。点一下轮换，改完立刻回到列表。 */
    private void showDeviceRoles() {
        java.util.List<Devices.Dev> list = Devices.snapshot();
        if (list.isEmpty()) {
            Toast.makeText(this, "还没有设备接入：副屏用浏览器打开地址就会自动登记",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            Devices.Dev d = list.get(i);
            String role;
            if (d.role >= 1) role = "虚拟手柄 P" + d.role;
            else role = "显示设备";
            items[i] = (Devices.online(d) ? "● " : "○ ") + d.name + "  ·  " + role
                    + (Devices.online(d) ? "" : "（离线）") + "\n点一下切换角色";
        }
        new AlertDialog.Builder(this)
                .setTitle("设备与角色（点一下切换）")
                .setItems(items, (dlg, which) -> {
                    Devices.Dev d = list.get(which);
                    int next = (d.role + 1) % 5;   // 显示 → P1 → P2 → P3 → P4 → 显示
                    Devices.handleRole("id=" + d.id + "&role=" + next);
                    refreshDeviceLabel();
                    Toast.makeText(this, d.name + " → "
                                    + (next == 0 ? "显示设备" : "虚拟手柄 P" + next),
                            Toast.LENGTH_SHORT).show();
                    showDeviceRoles();
                })
                .setNeutralButton("踢出设备…", (dlg, w) -> showKickDialog())
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 踢出：主机主动断开某台设备（摘记录 + 关画面通道 + 90 秒内拒绝重连）。 */
    private void showKickDialog() {
        java.util.List<Devices.Dev> list = Devices.snapshot();
        if (list.isEmpty()) return;
        String[] items = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            Devices.Dev d = list.get(i);
            items[i] = d.name + (Devices.online(d) ? "（在线）" : "（离线）");
        }
        new AlertDialog.Builder(this)
                .setTitle("踢出一台设备")
                .setItems(items, (dlg, which) -> {
                    Devices.Dev d = list.get(which);
                    Devices.kick(d.id);
                    refreshDeviceLabel();
                    Toast.makeText(this, "已断开 " + d.name
                                    + "（90 秒内不会自动连回，它占的推流连接已释放）",
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void toggleStreamProto() {
        boolean rtc = getSharedPreferences("dp_pref", MODE_PRIVATE)
                .getBoolean("streamRtc", true);
        getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                .putBoolean("streamRtc", !rtc).apply();
        refreshProtoLabel();
        refreshStreamInfo();
        Toast.makeText(this, rtc ? "副屏已切到 MJPEG 兼容模式（地址/二维码已更新）"
                : "副屏已切到 WebRTC（地址/二维码已更新）", Toast.LENGTH_SHORT).show();
    }

    // ---- ROM 选择 ----

    private void pickRomFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQ_ROM_FILE);
    }

    private void pickRomTree() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        startActivityForResult(intent, REQ_ROM_TREE);
    }

    // ---- 3DS 密钥 / 种子库 ----

    private void pickKeysFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        Toast.makeText(this, "选 aes_keys.txt（由你自己主机的 boot9.bin 生成）", Toast.LENGTH_SHORT).show();
        startActivityForResult(intent, REQ_KEY_FILE);
    }

    private void pickSeedFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        Toast.makeText(this, "选 seeddb.bin（只有带 seed 标志的标题才用得上）", Toast.LENGTH_SHORT).show();
        startActivityForResult(intent, REQ_SEED_FILE);
    }

    /** 导入走后台线程：校验 + 原子替换只碰文件，不动正在跑的内核。 */
    private void importKeyFile(Uri uri, boolean keys) {
        new Thread(() -> {
            KeyStore.Result r = keys ? KeyStore.importKeys(this, uri) : KeyStore.importSeedDb(this, uri);
            runOnUiThread(() -> {
                refreshKeyInfo();
                String text = (r.ok ? r.text : "失败：" + r.text);
                if (r.ok && romLoaded) text += "；点「重载 ROM」后生效";
                Toast.makeText(this, text, Toast.LENGTH_LONG).show();
            });
        }, keys ? "import-keys" : "import-seeds").start();
    }

    private String keyBrief = "3DS 密钥：未导入";

    /**
     * 内置共用字库：把 assets/font/shared_font.bin 铺到 <saves>/sysdata/shared_font.bin。
     *
     * 3DS 的汉字不是字模贴图，是游戏问系统要「共用字库」（APT:GetSharedFont）来画。
     * 实机上装了 ACG 字库才有中文，我们这边同理：核心先从 NAND 的 0x0004009B00014002
     * 取 cbf_zh-Hans-CN.bcfnt.lz，取不到就退化到 sysdata/shared_font.bin。
     * 这里走的就是退化路径，内容 = 0x80 字节 APT 头 + 解压后的 CFNU 字体。
     * 用 .fontver 记版本，字库换了会自动重铺。
     */
    private void installSharedFont(java.io.File saveDir) {
        final String VER = "acg-cn-1";
        try {
            java.io.File dir = new java.io.File(saveDir, "sysdata");
            java.io.File dst = new java.io.File(dir, "shared_font.bin");
            java.io.File stamp = new java.io.File(dir, ".fontver");
            if (stamp.exists() && VER.equals(readTextFile(stamp).trim())
                    && dst.exists() && dst.length() > 1024) {
                BootTrace.stage(this, "font: 内置字库已在（" + dst.length() + " 字节）");
                return;
            }
            if (!dir.exists() && !dir.mkdirs()) {
                BootTrace.stage(this, "font: sysdata 目录建不出来，字库放弃");
                return;
            }
            java.io.InputStream in = getAssets().open("font/shared_font.bin");
            java.io.File tmp = new java.io.File(dir, "shared_font.bin.tmp");
            long total = 0;
            try (java.io.OutputStream out = new java.io.FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    total += n;
                }
            }
            in.close();
            if (!tmp.renameTo(dst)) {
                // 个别机型 rename 会失败，退回复制
                java.nio.file.Files.copy(tmp.toPath(), dst.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                tmp.delete();
            }
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(stamp)) {
                out.write(VER.getBytes("UTF-8"));
            }
            BootTrace.stage(this, "font: 内置字库已铺 " + total + " 字节 → " + dst.getAbsolutePath());
        } catch (Throwable e) {
            CrashLog.note("install-font", e);
            BootTrace.stage(this, "font: 铺字库失败 " + e);
        }
    }

    /** 密钥状态变了就同步给界面与 /api/state（只同步槽位有无，不碰密钥内容）。 */
    private void refreshKeyInfo() {
        keyBrief = KeyStore.brief(this);
        if (server != null) server.setKeyInfo(KeyStore.json(this));
    }

    // ---- 崩溃记录导出 ----

    /** 取最新一份崩溃记录；没有文件但启动阶段有异常时，就用内存里的那份。 */
    /** 原样读一个小文本文件，读不到就给空串（导出日志用，不能因为读失败反而崩）。 */
    private String readTextFile(File f) {
        if (f == null || !f.exists() || f.length() <= 0) return "";
        try {
            byte[] bytes = new byte[(int) Math.min(f.length(), 512 * 1024)];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int n = in.read(bytes);
                return n <= 0 ? "" : new String(bytes, 0, n, StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            return "";
        }
    }

    /** 读文件尾部（内核日志可能很大，只取最后 maxBytes 字节），读不到给空串。 */
    private String readTailFile(File f, int maxBytes) {
        if (f == null || !f.exists() || f.length() <= 0) return "";
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            long start = Math.max(0, len - maxBytes);
            raf.seek(start);
            byte[] bytes = new byte[(int) (len - start)];
            raf.readFully(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private String collectCrashText() {
        // 【0.1.285】0.1.285 起真崩溃写 crash-*、主动现场写 note-*，
        // 导出优先真崩溃，没有才退到最新一份 note，免得再导出「音频拉伸 → 关」这种例行记录。
        File newest = CrashLog.newestForExport(this);
        if (newest != null) {
            try {
                return new String(Files.readAllBytes(newest.toPath()), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
            }
        }
        if (bootError != null) {
            StringWriter sw = new StringWriter();
            sw.write("启动阶段异常（未落盘）\n\n");
            bootError.printStackTrace(new PrintWriter(sw));
            return sw.toString();
        }
        return null;
    }

    /**
     * 设备诊断：SoC、系统里的 QNN/TFLite delegate、NNAPI 声明、GMS。
     * 后台线程采集（要跑 getprop 和列目录），结果落盘 diag-device.txt，界面可导出。
     */
    private volatile String diagText;

    private void showDiag() {
        if (diagText != null) {
            showDiagDialog(diagText);
            return;
        }
        Toast.makeText(this, "正在采集设备信息…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final String t;
            try {
                t = DeviceProbe.collectAndSave(this);
            } catch (Throwable e) {
                runOnUiThread(() -> Toast.makeText(this, "采集失败：" + e, Toast.LENGTH_LONG).show());
                return;
            }
            diagText = t;
            runOnUiThread(() -> showDiagDialog(t));
        }, "device-probe").start();
    }

    private void showDiagDialog(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(11f);
        tv.setTextColor(Color.WHITE);
        tv.setPadding(24, 24, 24, 24);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("设备诊断（可导出）")
                .setView(sv)
                .setPositiveButton("导出到下载", (d, w) -> exportText("dualpane-device.txt", text))
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 【0.1.191】导出按载入分块：保留最近几次载入、每块尾部多少行、附属段各留多少行。 */
    private static final int EXPORT_BLOCKS = 3;
    private static final int EXPORT_BLOCK_LINES = 500;
    private static final int EXPORT_AUX_LINES = 400;

    /** 统一走 ACTION_CREATE_DOCUMENT：Android 11 之后 Android/data 用文件管理器进不去。 */
    private void exportText(String fileName, String text) {
        pendingExportText = text;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TITLE, fileName);
        startActivityForResult(intent, REQ_CRASH_EXPORT);
    }

    private void exportCrashLog() {
        String text = collectCrashText();
        // 【0.1.134+lib5 精简导出】每一段都限长，整包控制在 ~450KB 以内。
        // 以前 3DS 阶段日志取 1.2MB、内核日志取 400KB，一次导出接近 1.8MB 字符 ——
        // 读起来要分段翻，真正有用的只有「最近那次卡顿的几十行」。现在统一改成
        // 「顶部自动摘要 + 各段尾部最近 N KB」，需要全量时另有「导出完整日志」入口。
        // 【0.1.191】主日志多取一些：这里的用途从「尾部 N 行」改成「按 LOAD-START 分块，
        // 覆盖最近几次载入」，所以窗口要足够装下 3 次载入，而不是 400 行。
        String trace = BootTrace.tail(this, 2500);
        // 内核侧的两个文件：阶段日志 + 段错误快照（原生代码崩了才拿得到，比什么都值钱）
        String nativeStage = readTailFile(new File(getExternalFilesDir(null), "native-stage.txt"),
                128 * 1024);
        String nativeCrash = readTailFile(new File(getExternalFilesDir(null), "native-crash.txt"),
                64 * 1024);
        // 阶段日志跨运行追加、会越写越大。导出只取尾部（最近二三十分钟），
        // 完整文件仍留在设备上，需要时可以用 adb 拉全量。
        String stage3ds = readTailFile(new File(getExternalFilesDir(null), "dp3ds-stage.txt"),
                256 * 1024);
        // 3DS 内核（上游 Common::Log）的日志：Warning 以上。未知服务/未实现函数/同步出错都在这里，
        // 黑屏和卡死时这是唯一能看出「内核自己报了什么」的来源。只取尾部，避免文件很大时导出卡住。
        // 日志目录跟存档目录不一定同一层（LogDir 是相对 user path 的 log/），两个候选都试，取更长的。
        String citraLog = readTailFile(new File(getExternalFilesDir(null),
                "saves/log/dualpane3ds_log.txt"), 96 * 1024);
        String citraLog2 = readTailFile(new File(getExternalFilesDir(null),
                "log/dualpane3ds_log.txt"), 96 * 1024);
        if (citraLog2.length() > citraLog.length()) citraLog = citraLog2;
        // 【0.1.154】NDS 内核自己的日志（melonDS 的 Platform::Log 落盘在 files/melon-log.txt）。
        // 「EXCEPTION REGION NOT EXECUTABLE」「PC in non executable region」「data abort」
        // 这类最关键的判定只走这里，之前导出包完全没带 —— 黑屏排查等于闭着眼睛。
        String melonLog = readTailFile(new File(getExternalFilesDir(null), "melon-log.txt"),
                96 * 1024);
        if (text == null && trace.isEmpty() && nativeStage.isEmpty() && nativeCrash.isEmpty()
                && stage3ds.isEmpty() && melonLog.isEmpty()) {
            Toast.makeText(this, "没有崩溃记录。若启动即闪退，说明崩在进程极早期（内核库加载前），只能靠 adb logcat",
                    Toast.LENGTH_LONG).show();
            return;
        }
        StringBuilder loadHead = new StringBuilder();
        String traceBlocks = blockByLoad(trace, EXPORT_BLOCKS, EXPORT_BLOCK_LINES, loadHead);
        pendingExportText = (text == null ? "（没有 Java 崩溃记录，可能死在原生代码）\n" : text)
                + "\n\n" + summarizeForDump(trace, stage3ds)
                + "\n\n---- 本份覆盖的载入（0.1.191 按 LOAD-START 分块） ----\n" + loadHead
                + "同一款要完整体检时，建议测完一个游戏就导一次；每块只留该次载入的尾部 "
                + EXPORT_BLOCK_LINES + " 行。\n"
                + "\n\n---- 启动/载入阶段追踪（按载入分块，最近 " + EXPORT_BLOCKS + " 次） ----\n"
                + traceBlocks
                + "\n\n---- 内核阶段日志（native-stage.txt，尾部 128KB / "
                + EXPORT_AUX_LINES + " 行） ----\n"
                + (nativeStage.isEmpty() ? "（空）\n" : tailLines(nativeStage, EXPORT_AUX_LINES))
                + "\n\n---- 内核崩溃快照（native-crash.txt） ----\n"
                + (nativeCrash.isEmpty() ? "（空：这次不是信号崩溃，或者崩溃前没加载到库）\n" : nativeCrash)
                + "\n\n---- 3DS 阶段（dp3ds-stage.txt，尾部 256KB / "
                + EXPORT_AUX_LINES + " 行） ----\n"
                + (stage3ds.isEmpty() ? "（空：这次没走 3DS 内核）\n"
                                      : tailLines(stage3ds, EXPORT_AUX_LINES))
                + "\n\n---- 3DS 内核日志尾部（dualpane3ds_log.txt，Warning 以上，"
                + EXPORT_AUX_LINES + " 行） ----\n"
                + (citraLog.isEmpty() ? "（空）\n" : tailLines(citraLog, EXPORT_AUX_LINES))
                + "\n\n---- NDS 内核日志尾部（melon-log.txt，" + EXPORT_AUX_LINES + " 行） ----\n"
                + (melonLog.isEmpty() ? "（空：这次没走 NDS 内核）\n"
                                     : tailLines(melonLog, EXPORT_AUX_LINES));
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TITLE, "dualpane-crash.txt");
        startActivityForResult(intent, REQ_CRASH_EXPORT);
    }

    /**
     * 【0.1.191】按 LOAD-START 把主日志切块：只留最近 maxBlocks 次载入、每块尾部 maxLines 行。
     * head 里会列出全部载入时刻（已经省略的也列出来、标「已省略」），这样一眼能看到
     * 「这次一共跑了几款、哪款被挤掉了」。
     *
     * 起因：导出一直是按字节取尾部，各日志段刷新速度差几倍，谁刷得快谁把窗口吃掉。
     * 0.1.190 那份回执里，动森第二次载入只剩 10 行正文，全被马里奥的帧日志挤没了。
     */
    private static String blockByLoad(String trace, int maxBlocks, int maxLines,
                                      StringBuilder head) {
        String[] lines = trace.split("\n", -1);
        java.util.List<Integer> starts = new java.util.ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains("LOAD-START")) starts.add(i);
        }
        if (starts.isEmpty()) {
            head.append("（没找到 LOAD-START：只保留尾部日志，无法按载入划分）\n");
            return tailLines(trace, Math.max(1, maxBlocks * maxLines));
        }
        int keep = Math.min(maxBlocks, starts.size());
        int from = starts.size() - keep;
        head.append("共 ").append(starts.size()).append(" 次载入，保留最近 ").append(keep)
                .append(" 次（每块最多尾部 ").append(maxLines).append(" 行）：\n");
        for (int k = 0; k < starts.size(); k++) {
            head.append("  [").append(k + 1).append("] ")
                    .append(lines[starts.get(k)].trim());
            if (k < from) head.append("   ← 已省略");
            head.append('\n');
        }
        StringBuilder sb = new StringBuilder();
        for (int k = from; k < starts.size(); k++) {
            int s = starts.get(k);
            int e = (k + 1 < starts.size()) ? starts.get(k + 1) : lines.length;
            int s2 = Math.max(s, e - maxLines);
            sb.append("\n<<<< 第 ").append(k + 1).append(" 次载入 >>>\n");
            if (s2 > s) sb.append("…（本块前 ").append(s2 - s).append(" 行省略）\n");
            for (int i = s2; i < e; i++) {
                sb.append(lines[i]).append('\n');
            }
        }
        return sb.toString();
    }

    /** 保留文本最后 maxLines 行（超出时在开头标出省略了多少行）。 */
    private static String tailLines(String text, int maxLines) {
        if (text == null || text.isEmpty()) return "";
        String[] lines = text.split("\n", -1);
        if (lines.length <= maxLines) return text;
        StringBuilder sb = new StringBuilder();
        sb.append("…（前 ").append(lines.length - maxLines).append(" 行省略）\n");
        for (int i = lines.length - maxLines; i < lines.length; i++) {
            sb.append(lines[i]).append('\n');
        }
        return sb.toString();
    }

    /**
     * 【0.1.134+lib5】导出包顶部自动摘要。
     *
     * 为什么要有：完整阶段日志动辄上千行，而「越玩越卡」这种问题真正需要的只是
     * 倍速曲线、最慢的那几次内核调用、RSS 峰值、最后的现场。把这些抽成二十几行放在最前面，
     * 排查时先看摘要，不够再往下翻细节 —— 也让上传的日志能小一个数量级。
     */
    private String summarizeForDump(String trace, String stage3ds) {
        java.util.List<String> perf = new java.util.ArrayList<>();
        java.util.List<String> thr = new java.util.ArrayList<>();
        long rssMax = 0;
        double peakMax = 0;
        String peakLine = "";
        String first = "", last = "";
        java.util.regex.Pattern tRx = java.util.regex.Pattern.compile("^\\[(\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d)\\]");
        java.util.regex.Matcher m = tRx.matcher("");
        for (String line : stage3ds.split("\n")) {
            if (first.isEmpty()) first = line;
            if (!line.trim().isEmpty()) last = line;
            if (line.contains("吞吐：")) {
                thr.add(line);
                int i = line.indexOf("RSS=");
                if (i > 0) {
                    int j = i + 4;
                    int k = j;
                    while (k < line.length() && Character.isDigit(line.charAt(k))) k++;
                    if (k > j) {
                        try {
                            rssMax = Math.max(rssMax, Long.parseLong(line.substring(j, k)));
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
                int p = line.indexOf("单次峰值=");
                if (p > 0) {
                    int j = p + 5;
                    int k = j;
                    while (k < line.length() && (Character.isDigit(line.charAt(k)) || line.charAt(k) == '.')) k++;
                    if (k > j) {
                        try {
                            double v = Double.parseDouble(line.substring(j, k));
                            if (v > peakMax) {
                                peakMax = v;
                                peakLine = line.trim();
                            }
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            } else if (line.contains("perf ") || line.contains("emu-slow")
                    || line.contains("emu-stall")) {
                perf.add(line);
            }
        }
        StringBuilder sb = new StringBuilder(1800);
        sb.append("---- 摘要（自动生成，先看这段；细节在下面各段） ----\n");
        sb.append("3DS 阶段日志行数=").append(stage3ds.isEmpty() ? 0 : stage3ds.split("\n").length)
                .append("  RSS 峰值=").append(rssMax > 0 ? rssMax + "MB" : "?").append('\n');
        if (peakMax > 0) {
            sb.append("最慢的内核调用：").append(peakLine).append('\n');
        }
        // 倍速曲线：每 10 条取一条，最多 12 个点，看得出「什么时候开始掉」
        if (!thr.isEmpty()) {
            sb.append("吞吐抽样（倍速 / 迭代 / 峰值ms）：");
            int step = Math.max(1, thr.size() / 12);
            for (int i = 0; i < thr.size(); i += step) {
                String l = thr.get(i);
                String r = between(l, "倍速=", " ");
                String it = between(l, "迭代=", " ");
                String pk = between(l, "单次峰值=", "ms");
                m.reset(l);
                String t = m.find() ? m.group(1) : "";
                sb.append("\n  ").append(t).append("  ").append(r).append(" / ").append(it)
                        .append(" / ").append(pk);
            }
            sb.append('\n');
        }
        if (!perf.isEmpty()) {
            sb.append("Java 侧 perf / 卡顿现场（最多 12 条）：\n");
            int step = Math.max(1, perf.size() / 12);
            for (int i = 0; i < perf.size(); i += step) {
                sb.append("  ").append(perf.get(i).trim()).append('\n');
            }
        }
        if (!last.isEmpty()) {
            sb.append("日志最后一行：").append(last.trim()).append('\n');
        }
        return sb.toString();
    }

    /** 取 a 与 b 之间的子串，找不到给空串（摘要解析用，不讲究）。 */
    private static String between(String s, String a, String b) {
        int i = s.indexOf(a);
        if (i < 0) return "";
        i += a.length();
        int j = s.indexOf(b, i);
        if (j < 0) j = s.length();
        return s.substring(i, Math.min(j, s.length())).trim();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();

        if (requestCode == REQ_CRASH_EXPORT) {
            if (pendingExportText == null) return;
            try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                out.write(pendingExportText.getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                Toast.makeText(this, "保存失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                return;
            }
            pendingExportText = null;
            Toast.makeText(this, "已保存到刚才选择的位置", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception e) {
            android.util.Log.w("DPRom", "takePersistableUriPermission 失败 uri=" + uri, e);
        }
        try {
            java.util.List<android.content.UriPermission> ps =
                    getContentResolver().getPersistedUriPermissions();
            StringBuilder sb = new StringBuilder();
            for (android.content.UriPermission p : ps) {
                sb.append("\n  ").append(p.getUri()).append(" r=").append(p.isReadPermission());
            }
            android.util.Log.d("DPRom", "持久授权 " + ps.size() + " 条:" + sb);
        } catch (Throwable ignored) {
        }
        if (requestCode == REQ_ROM_FILE) {
            RomStore.saveRom(this, uri, displayName(uri));
            loadRomUri(uri, displayName(uri));
        } else if (requestCode == REQ_ROM_TREE) {
            RomStore.saveTree(this, uri);
            Toast.makeText(this, "目录已记住", Toast.LENGTH_SHORT).show();
            showLibrary();
        } else if (requestCode == REQ_KEY_FILE) {
            importKeyFile(uri, true);
        } else if (requestCode == REQ_SEED_FILE) {
            importKeyFile(uri, false);
        } else if (requestCode == REQ_CIA_INSTALL) {
            // 【1.0.6】原来这里走的是 installCiaFromUri（拷进 cache 再装，装完不复核、
            // 不清旧 content、不记源包）。统一到 prepare3dsCia → start3dsInstall 这条成熟链路，
            // 才有装后复核、旧 content 清理和「源包可删」。
            prepare3dsCia(uri, labelOfUri(uri), sizeOfUri(uri));
        } else if (requestCode == REQ_PS1_BIOS) {
            final String err = Ps1Bios.importFrom(getContentResolver(), uri);
            refreshPs1BiosText();
            Toast.makeText(this, err == null
                            ? "BIOS 已放入 files/ps1，重进 PS1 游戏生效"
                            : "没导入成功：" + err,
                    Toast.LENGTH_LONG).show();
        }
    }

    /**
     * 【0.1.305】导入 PS1 BIOS：随便从哪选一个 scph*.bin，拷进 files/ps1 就生效。
     * 不限制 MIME —— 网盘/文件管理器给 .bin 报的类型五花八门，真伪交给内核按内容判定。
     */
    private void pickPs1Bios() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQ_PS1_BIOS);
        } catch (Exception e) {
            Toast.makeText(this, "打不开文件选择器：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /**
     * 安装 CIA：直接拉起系统文件选择器，让用户自己去找 DLC / 更新补丁。
     *
     * 【0.1.169】以前只在「游戏库授权过的那个 ROM 目录」里列 .cia 让人挑，可 DLC 和补丁
     * 通常跟本体不在一处（网盘下载目录、别的文件夹），等于必须先手动挪过来。改成走
     * ACTION_OPEN_DOCUMENT 后，任何能访问的位置都能选；选中的 uri 由 onActivityResult
     * 的 REQ_CIA_INSTALL 分支接着交给 installCiaFromUri()。
     */
    private void pickCia() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        // 侧载 CIA 的 MIME 各家报得乱七八糟（application/octet-stream / 空 / 甚至 text/plain），
        // 这里不限制类型，选完由 installCiaFromUri 自己判是不是真 CIA。
        //
        // 【0.1.191】起点落在上次安装时选中的那个文件所在目录：补丁/DLC 通常在网盘下载目录里，
        // 每次都回系统默认位置就等于每次重新翻一遍。传 document uri（不是目录 uri）是因为
        // SAF 没有稳定接口从文件反推父目录，而选择器拿到文件 uri 会落在它所在的文件夹。
        Uri last = RomStore.ciaLast(this);
        if (last != null) {
            // 常量名直接用字面值：Intent.EXTRA_INITIAL_URI（=android.provider.extra.INITIAL_URI）
            // 在部分 android.jar（compileSdk 的 stub）里没暴露，编译期会「找不到符号」。
            intent.putExtra("android.provider.extra.INITIAL_URI", last);
            BootTrace.stage(this, "安装：起点=" + last + " source=last");
        } else {
            BootTrace.stage(this, "安装：起点=系统默认 source=default");
        }
        startActivityForResult(intent, REQ_CIA_INSTALL);
    }

    /**
     * 把选中的 CIA 拷进应用缓存，再交给内核安装。
     * SAF 给的是 content:// 流，而 InstallCIA 要真实路径，必须先落地一份。
     */
    /** SAF uri 的文件大小；查不到返回 0，调用方当「未知」处理。 */
    private long sizeOfUri(Uri uri) {
        try (android.database.Cursor c = getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Throwable ignored) { }
        return 0;
    }

    /**
     * SAF uri 的「干净文件名」。某些 provider 的 display name 返回的是 docId
     * （`primary:DualPane/roms/3ds/superland3d`），直接拿去当库内名字，
     * 存储管理和库行里就会显示一长串内部路径。这里取末段并补扩展名。
     */
    private String labelOfUri(Uri uri) {
        String n = displayName(uri);
        if (n == null || n.trim().isEmpty()) return "game.cia";
        int i = n.lastIndexOf('/');
        if (i >= 0) n = n.substring(i + 1);
        int j = n.lastIndexOf(':');
        if (j >= 0) n = n.substring(j + 1);
        n = n.trim();
        if (n.isEmpty()) return "game.cia";
        String low = n.toLowerCase();
        if (!low.endsWith(".cia") && !low.endsWith(".cci") && !low.endsWith(".cxi")) n += ".cia";
        return n;
    }

    /** 【1.0.6 起已不再从安装入口调用】保留仅为兼容旧调用点，实际统一走 prepare3dsCia。 */
    private void installCiaFromUri(Uri uri) {
        prepare3dsCia(uri, labelOfUri(uri), sizeOfUri(uri));
    }

    /** 旧的「拷进 cache 再装」实现，暂留作参考，确认无引用后可整段删除。 */
    private void installCiaFromUriLegacy(Uri uri) {
        final String name = displayName(uri);

        final android.widget.TextView msg = new android.widget.TextView(this);
        msg.setText("正在准备…");
        msg.setTextSize(13f);
        msg.setPadding(dp(16), dp(12), dp(16), dp(6));
        final android.widget.ProgressBar bar = new android.widget.ProgressBar(
                this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(dp(8), 0, dp(8), 0);
        box.addView(msg);
        box.addView(bar, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(6)));

        final android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle("安装 " + name)
                .setView(box)
                .setCancelable(false)
                .create();
        dialog.show();

        new Thread(() -> {
            java.io.File dst = new java.io.File(getCacheDir(),
                    "install_" + System.currentTimeMillis() + ".cia");
            String copyError = null;
            try (java.io.InputStream in = getContentResolver().openInputStream(uri);
                 java.io.OutputStream out = new java.io.FileOutputStream(dst)) {
                if (in == null) throw new java.io.IOException("打不开所选文件");
                byte[] buf = new byte[1 << 16];
                int n;
                long total = 0;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    total += n;
                    // 每跨过 1MB 刷一次提示（不要每个 64KB 都往 UI 线程丢任务）
                    if ((total >> 20) != ((total - n) >> 20)) {
                        final long mb = total >> 20;
                        runOnUiThread(() -> msg.setText("正在拷贝… " + mb + " MB"));
                    }
                }
            } catch (Exception e) {
                copyError = (e.getMessage() == null) ? e.toString() : e.getMessage();
            }

            final int result;
            final String errorText;
            if (copyError != null) {
                result = -2;
                errorText = "拷贝文件失败：" + copyError;
            } else {
                runOnUiThread(() -> msg.setText("正在写入内核存储…"));
                final long t0 = System.currentTimeMillis();
                result = Emulator3DS.installCia(dst.getAbsolutePath(), (done, totalBytes) -> {
                    if (totalBytes <= 0) return;
                    final int p = (int) (done * 1000 / totalBytes);
                    runOnUiThread(() -> bar.setProgress(p));
                });
                BootTrace.stage(this, "3ds-install(uri) 返回 " + result + " 耗时 "
                        + (System.currentTimeMillis() - t0) + "ms · " + Emulator3DS.installStatusText(result));
                errorText = null;
            }
            try {
                dst.delete();
            } catch (Exception ignored) {
            }

            final int r = result;
            runOnUiThread(() -> {
                try {
                    dialog.dismiss();
                } catch (Exception ignored) {
                }
                String text = (errorText != null) ? errorText : Emulator3DS.installStatusText(r);
                if (r != 0) {
                    String why = ciaInstallFailHint();
                    // 缺密钥是「解不开」不是「写不进」，首行那句「写入失败」不能留，否则自相矛盾
                    if (!why.isEmpty()) text = why.startsWith("安装中断") ? why : text + "\n\n" + why;
                }
                if (r == 0) {
                    // 【0.1.191】装成功后把这次选中的位置记下来，下次选择器直接停在这儿。
                    // 同时释放上一条持久权限：SAF 的持久 uri 有配额（每 provider 约 128 条），
                    // 每装一个新 CIA 就多一条，攒久了会让后续授权直接失败。
                    Uri prev = RomStore.ciaLast(this);
                    if (prev != null && !prev.equals(uri)) {
                        try {
                            getContentResolver().releasePersistableUriPermission(prev,
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (Exception ignored) {
                        }
                    }
                    RomStore.saveCiaLast(this, uri);
                    BootTrace.stage(this, "安装：记住起点=" + uri);
                    text += "\n\n重新载入游戏后生效。"
                            + "\n· 更新包：载入时会自动用新版本的程序与资源"
                            + "\n· DLC：需要游戏本身支持读取（部分游戏无效果）";
                }
                new android.app.AlertDialog.Builder(this)
                        .setTitle(r == 0 ? "安装完成" : "安装失败")
                        .setMessage(text)
                        .setPositiveButton("知道了", null)
                        .show();
            });
        }).start();
    }

    private void showRomList() {
        Uri tree = RomStore.tree(this);
        List<RomStore.Entry> entries = RomStore.listRoms(this, tree);
        if (entries.isEmpty()) {
            Toast.makeText(this, tree == null ? "还没选目录" : "该目录下没有 .nds/.dsi/.3ds/.cci/.cxi/.cia 文件", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = new String[entries.size()];
        for (int i = 0; i < entries.size(); i++) names[i] = entries.get(i).name;
        new AlertDialog.Builder(this)
                .setTitle("选择 ROM")
                .setItems(names, (dialog, which) -> {
                    RomStore.Entry e = entries.get(which);
                    if (e.file != null) {
                        RomStore.saveLocalRom(this, e.file);
                        loadRomFile(e.file);
                    } else {
                        RomStore.saveRom(this, e.uri, e.name);
                        loadRomUri(e.uri, e.name);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void loadInitialRom() {
        Uri saved = RomStore.rom(this);
        if (saved != null) {
            loadRomUri(saved, RomStore.romName(this));
            return;
        }
        File local = RomStore.romFile(this);
        if (local != null && loadRomFile(local)) return;
        File fallback = new File(getExternalFilesDir(null), "rom.nds");
        if (fallback.exists() && loadRomFile(fallback)) return;
        refreshRomText();
    }

    /** 自动载入开关：默认关，避免某个 ROM 一载入就崩、导致每次开 App 都在 1.5 秒后重演。 */
    private void toggleAutoLoad() {
        autoLoadEnabled = !autoLoadEnabled;
        getSharedPreferences("dp_pref", MODE_PRIVATE).edit().putBoolean("autoLoad", autoLoadEnabled).apply();
        updateAutoLoadBtn();
        Toast.makeText(this, autoLoadEnabled ? "下次启动会自动载入上次的 ROM" : "下次启动停在主界面，需要手动载入",
                Toast.LENGTH_SHORT).show();
    }

    /** 【0.1.319】局域网可见：开了才起前台服务常驻，通知栏留一条「副屏待命」。 */
    private void togglePeerVisible() {
        boolean on = !PeerService.enabled(this);
        android.util.Log.i(PeerService.TAG, "togglePeerVisible 点击 → on=" + on);
        PeerService.setEnabled(this, on);
        if (peerVisibleBtn != null) {
            peerVisibleBtn.setText(on ? "局域网可见：开" : "局域网可见：关");
        }
        if (peerStatTv != null) peerStatTv.setText(peerStat());
        Toast.makeText(this, on
                        ? "已开：通知栏会留一条「副屏待命」，对方随时能发现这台"
                        : "已关：只有 App 活着时才能被扫到",
                Toast.LENGTH_LONG).show();
    }

    /** 状态行：本机叫什么、哪个地址、端口、已配对几台。 */
    private String peerStat() {
        return "本机：" + PeerId.name() + " · " + localIp() + ":" + MjpegServer.PORT
                + " · 配对码 " + PeerAuth.code(this)
                + " · 已配对 " + PeerAuth.count(this) + " 台"
                + (PeerService.enabled(this) ? "" : "（未开可见）");
    }

    /** 【0.1.319】对等双机：扫一遍同网段，挑一台看它的库。 */
    private void openPeerLib() {
        Toast.makeText(this, "正在扫同网段…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final java.util.List<ClientActivity.Peer> hits = ClientActivity.scanHosts();
            handler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (hits.isEmpty()) {
                    Toast.makeText(this,
                            "没扫到设备：确认对方装着 DualPane、两台设备连同一个 Wi-Fi",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle("找到 " + hits.size() + " 台设备")
                        .setItems(ClientActivity.labels(hits), (d, which) -> {
                            ClientActivity.Peer p = hits.get(which);
                            Intent it = new Intent(this, RemoteLibActivity.class);
                            it.putExtra(RemoteLibActivity.EXTRA_IP, p.ip);
                            it.putExtra(RemoteLibActivity.EXTRA_PORT, p.port);
                            it.putExtra(RemoteLibActivity.EXTRA_NAME, p.name);
                            startActivity(it);
                        })
                        .setNegativeButton("取消", null)
                        .show();
            });
        }, "dp-peer-scan").start();
    }

    /**
     * 【0.1.319】远端请求「用这台跑某个 ROM」：先在界面上问一句再动手。
     * 白名单只说明设备可信，不代表可以不经确认就把正在玩的东西换掉。
     */
    private void installRemoteHostHook() {
        HostCommand.setHook(romId -> {
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            final String[] res = new String[1];
            handler.post(() -> {
                try {
                    if (isFinishing() || isDestroyed()) {
                        res[0] = "{\"ok\":false,\"err\":\"主机界面已关闭\"}";
                        return;
                    }
                    final RomEntry target = findRomById(romId);
                    if (target == null) {
                        res[0] = "{\"ok\":false,\"err\":\"本机库里没有这个 ROM\"}";
                        return;
                    }
                    new AlertDialog.Builder(this)
                            .setTitle("另一台想用这台跑游戏")
                            .setMessage("请求载入：" + target.name + "\n\n允许后这台开始跑，对方切到副屏看下屏。")
                            .setPositiveButton("允许", (d, w) -> {
                                try {
                                    if (target.uri != null && !target.uri.isEmpty()) {
                                        loadRomUri(Uri.parse(target.uri), target.name);
                                    } else if (target.path != null) {
                                        loadRomFile(new File(target.path));
                                    }
                                    res[0] = "{\"ok\":true,\"padUrl\":\"http://" + localIp() + ":"
                                            + MjpegServer.PORT + "/\"}";
                                } catch (Throwable e) {
                                    res[0] = "{\"ok\":false,\"err\":\"" + String.valueOf(e).replace('"', '\'')
                                            + "\"}";
                                }
                                // 一定要在这里放行：上面 finally 早跑完了，点了按钮才是真结果
                                latch.countDown();
                            })
                            .setNegativeButton("拒绝", (d, w) -> {
                                res[0] = "{\"ok\":false,\"err\":\"对方被拒绝\"}";
                                latch.countDown();
                            })
                            .setOnCancelListener(d2 -> {
                                res[0] = "{\"ok\":false,\"err\":\"对方被拒绝\"}";
                                latch.countDown();
                            })
                            .show();
                } catch (Throwable e) {
                    res[0] = "{\"ok\":false,\"err\":\"" + String.valueOf(e).replace('"', '\'') + "\"}";
                } finally {
                    if (res[0] != null) latch.countDown();
                }
            });
            // 等用户点按钮；超时就当拒绝，别让远端干等
            try {
                if (!latch.await(25, java.util.concurrent.TimeUnit.SECONDS)) {
                    return "{\"ok\":false,\"err\":\"主机端没响应（25 秒）\"}";
                }
            } catch (InterruptedException ignored) {
            }
            return res[0] == null ? "{\"ok\":false,\"err\":\"主机端没响应\"}" : res[0];
        });
    }

    private RomEntry findRomById(String romId) {
        if (romId == null || romId.isEmpty() || library == null) return null;
        for (RomEntry e : library.all()) {
            if (romId.equals(e.romId)) return e;
        }
        return null;
    }

    /**
     * 3DS 画质：1=原生 400×240（最近邻，最锐、最省电）；2=2x 超采样，抓帧 800×480。
     * 0.1.236：档位收敛为 1x/2x —— 3x/4x 只是更多超采样，肉眼相对 2x 几乎无差别，
     * 在副屏大屏上还因为「放大再缩回」显糊，已去掉。
     */
    private void cycle3dsQuality() {
        int q = Emulator3DS.quality() >= 2 ? 1 : 2;
        Emulator3DS.setQuality(q);
        getSharedPreferences("dp_pref", MODE_PRIVATE).edit().putInt("q3ds", q).apply();
        updateQualityBtn();
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int capW = 400 * q;
        String ratio = capW >= screenW ? "≈1:1 或更高" : String.format("%.2fx 放大", screenW / (float) capW);
        Toast.makeText(this, "3DS 画质：" + q + "x（抓帧 " + capW + "×" + (240 * q)
                        + "，屏宽 " + screenW + "，" + ratio + "）· 重进游戏生效",
                Toast.LENGTH_LONG).show();
    }

    /**
     * 【0.1.239】设置页「渲染后端」文案：偏好值 + 本进程实际装的是哪版库。
     * 两版 so 的 JNI 符号同名，同一进程只能装一份，所以「偏好」和「实际」可能不一致 ——
     * 不一致就说明还没重启，正好用文案点出来。
     */
    private void updateVkBtn() {
        if (vkBtn == null) return;
        boolean vk = getSharedPreferences("dp_pref", MODE_PRIVATE).getBoolean("vk3ds", true);
        String loaded = Emulator3DS.loadedLibrary();
        String actual = "";
        if (loaded != null && !loaded.isEmpty()) {
            boolean realVk = "dualpane3ds_vk".equals(loaded);
            actual = realVk == vk ? "（已生效）" : "（重启后生效）";
        }
        vkBtn.setText("渲染后端：" + (vk ? "Vulkan" : "GL") + actual);
    }

    /** 【0.1.272】按钮带文件数：让用户一眼看到「现在还有没有缓存」，也能当冷/热对照的判断依据。 */
    private void refreshShaderClearBtn() {
        if (shaderClearBtn == null) return;
        long files = 0;
        java.io.File base = new java.io.File(getExternalFilesDir(null), "saves/shaders");
        for (String sub : new String[]{"vulkan/pipeline", "vulkan/transferable"}) {
            java.io.File d = new java.io.File(base, sub);
            String[] names = d.list();
            if (names != null) files += names.length;
        }
        shaderClearBtn.setText("清 3DS 着色器缓存（现有 " + files + " 个）");
    }

    /** 【0.1.239】切渲染后端：写偏好 → 确认 → 重启 App（换 so 必须新进程）。 */
    private void cycleRendererBackend() {
        final boolean next = !getSharedPreferences("dp_pref", MODE_PRIVATE)
                .getBoolean("vk3ds", true);
        new AlertDialog.Builder(this)
                .setTitle(next ? "切到 Vulkan" : "切回 GL")
                .setMessage(next
                        ? "切到 Vulkan 版内核后 App 会自动重启。\n\n"
                          + "· 当前正在跑的游戏会被中断，先回游戏里存好档；\n"
                          + "· Vulkan 是默认后端，设备不支持会自动退回 GL（原因见日志）；\n"
                          + "· 首次载入要现场编着色器，可能慢几十秒。\n\n"
                          + "确认后会闪一下「正在重启」的黑屏，随即自动回到主页。"
                        : "切回 GL 版内核后 App 会自动重启。\n\n"
                          + "· 当前正在跑的游戏会被中断，先回游戏里存好档；\n"
                          + "· GL 是备选后端，兼容性最好（花屏/黑屏先切回来）。\n\n"
                          + "确认后会闪一下「正在重启」的黑屏，随即自动回到主页。")
                .setPositiveButton("切换并重启", (d, w) -> {
                    getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                            .putBoolean("vk3ds", next).apply();
                    updateVkBtn();
                    Toast.makeText(this, "正在重启 App（" + (next ? "Vulkan" : "GL") + "）…",
                            Toast.LENGTH_SHORT).show();
                    restartSelf();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 【0.1.239】重启自己：让独立进程的 RestartProxyActivity 当垫片，再杀本进程。
     *
     * 为什么不是闹钟：ColorOS 上「自启动」没开的应用，进程一死系统就把它的 alarm 一并删掉
     * （logcat 里 `OplusHansManager: onUidGone() ... do not remove its alarm` 就是这策略），
     * 所以 set / setExact / setAlarmClock 三种写法全都不会响 —— 0.1.239 逐一实测过。
     * 垫片是**前台可见窗口**，由它开 MainActivity 属于「前台应用启动 Activity」，不受 BAL 限制；
     * 万一垫片没起来（异常），再退回闹钟兜底。
     */
    private void restartSelf() {
        boolean proxyOk = false;
        try {
            Intent p = new Intent(this, RestartProxyActivity.class);
            p.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            p.putExtra("mainPid", android.os.Process.myPid());
            startActivity(p);
            proxyOk = true;
        } catch (Throwable e) {
            CrashLog.note("restart-self proxy", e);
        }
        marker("proxy=" + proxyOk);
        if (!proxyOk) armAlarmFallback();
        // 只杀本进程，不 finish：垫片在另一个进程里，不受影响
        handler.postDelayed(() -> android.os.Process.killProcess(android.os.Process.myPid()), 150);
    }

    /** 垫片起不来时的最后兜底：闹钟 + BAL 放行（在原生 Android 上有效，国产 ROM 常被删）。 */
    private void armAlarmFallback() {
        long at = System.currentTimeMillis() + 400L;
        try {
            Intent it = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (it == null) return;
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            PendingIntent pi = makeRelaunchIntent(it);
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            if (am == null) return;
            try {
                am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, pi), pi);
            } catch (Throwable e) {
                CrashLog.note("restart-self clock", e);
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC, at, pi);
                } catch (Throwable e2) {
                    CrashLog.note("restart-self exact", e2);
                    try {
                        am.set(AlarmManager.RTC, at, pi);
                    } catch (Throwable e3) {
                        CrashLog.note("restart-self set", e3);
                    }
                }
            }
        } catch (Throwable e) {
            CrashLog.note("restart-self alarm", e);
        }
    }

    /** 重启流程的落盘留痕：进程会被自己杀掉，日志来不及走常规通道。 */
    private void marker(String what) {
        try {
            File f = new File(getExternalFilesDir(null), "restart-self.log");
            String line = String.format("%tF %tT %s\n", System.currentTimeMillis(),
                    System.currentTimeMillis(), what);
            FileOutputStream out = new FileOutputStream(f, true);
            out.write(line.getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 【0.1.239】把「重开 App」做成 PendingIntent。
     * Android 14（API 34）起默认禁止后台启动 Activity，必须显式声明
     * MODE_BACKGROUND_ACTIVITY_START_ALLOWED，否则闹钟到了也只会被系统静默丢掉，
     * App 就再也不回来了（0.1.239 在 OPPO/ColorOS 上实测踩到）。
     */
    private PendingIntent makeRelaunchIntent(Intent it) {
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
                opts.setPendingIntentBackgroundActivityStartMode(
                        android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
                return PendingIntent.getActivity(this, 0x239, it,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE,
                        opts.toBundle());
            } catch (Throwable e) {
                CrashLog.note("restart-self bal-mode", e);
            }
        }
        return PendingIntent.getActivity(this, 0x239, it,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * 【0.1.227】副屏探针落盘。每台副屏上报一行，带时间戳 —— 换电视/车机时
     * 翻 files/probe.log 就能横向对比，不用记状态栏那行数字。
     * 超过 60KB 轮转成 probe.1.log（只留一代，够看最近两台机器的对比）。
     */
    private void appendProbeLog(String sum) {
        if (sum == null || sum.isEmpty()) return;
        try {
            java.io.File dir = getFilesDir();
            java.io.File f = new java.io.File(dir, "probe.log");
            if (f.length() > 60L * 1024) {
                java.io.File old = new java.io.File(dir, "probe.1.log");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            String stamp = new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
                    .format(new java.util.Date());
            java.io.FileOutputStream out = new java.io.FileOutputStream(f, true);
            try {
                out.write((stamp + "  " + sum + "\n").getBytes("UTF-8"));
            } finally {
                out.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 0.1.90：3DS 纹理采样 —— 双三次（柔和）/ 最近邻（菜单文字更锐）。重载 ROM 生效。 */
    private void toggle3dsTexture() {
        // 0.1.93：六档循环。常用档排前面，最近邻放最后（只给"像素完美"党）
        final int[] cyc = {2, 5, 4, 3, 1, 0};
        int cur = Emulator3DS.textureFilter();
        int idx = 0;
        for (int i = 0; i < cyc.length; i++) if (cyc[i] == cur) idx = i;
        int v = cyc[(idx + 1) % cyc.length];
        Emulator3DS.setTextureFilter(v);
        getSharedPreferences("dp_pref", MODE_PRIVATE).edit().putInt("tex3dsf", v).apply();
        updateQualityBtn();
        Toast.makeText(this, "3DS 纹理：" + texFilterName(v)
                + "（重载 ROM 生效）\n" + texFilterNote(v), Toast.LENGTH_SHORT).show();
    }

    /** 0.1.93：纹理滤镜名，对应内核 Settings::TextureFilter 枚举 */
    static String texFilterName(int v) {
        switch (v) {
            case 0: return "最近邻";
            case 1: return "Anime4K";
            case 2: return "双三次";
            case 3: return "ScaleForce";
            case 4: return "xBRZ";
            case 5: return "MMPX";
            default: return "默认";
        }
    }

    private static String texFilterNote(int v) {
        switch (v) {
            case 0: return "硬边像素风，文字最锐，3D 贴图有锯齿";
            case 1: return "边缘增强最激进，偶尔出光晕";
            case 2: return "最柔和，3D 贴图干净（默认）";
            case 3: return "UI/文字锐利，适合 2D 界面多的游戏";
            case 4: return "边缘圆润、卡通化，适合手绘风";
            case 5: return "像素画/卡通最强的一档，不糊不造白边";
            default: return "";
        }
    }

    /**
     * 0.1.92：NDS 画质 = melonDS GL 渲染器的内部倍率。
     * 软渲染下这个开关不改变任何东西（写死 256×192），日志里会显示「渲染：软 256×192」。
     */
    private void cycleNdsQuality() {
        // 【0.1.265】自动/帧率档下点倍率 = 明确要画质：先切「画质优先」，再按老规矩循环
        if (NdsAutoTier.mode(this) != NdsAutoTier.MODE_QUALITY) {
            NdsAutoTier.setMode(this, NdsAutoTier.MODE_QUALITY);
            EmulatorCore.setNdsSoft(false);
            Toast.makeText(this, "已切到「画质优先」（GL 渲染）：再点一下换倍率，重载 ROM 生效",
                    Toast.LENGTH_SHORT).show();
            updateQualityBtn();
            return;
        }
        int q = EmulatorCore.quality() + 1;
        if (q > 4) q = 1;
        EmulatorCore.setQuality(q);
        getSharedPreferences("dp_pref", MODE_PRIVATE).edit().putInt("qnds", q).apply();
        updateQualityBtn();
        int screenW = getResources().getDisplayMetrics().widthPixels;
        Toast.makeText(this, "NDS 画质：" + q + "x（抓帧 " + (256 * q) + "×" + (192 * q)
                        + "，屏宽 " + screenW + "，重载 ROM 生效）",
                Toast.LENGTH_SHORT).show();
    }

    private void updateQualityBtn() {
        if (qualityBtn == null) return;
        int q = Emulator3DS.quality();
        qualityBtn.setText(q == 1 ? "3DS 画质：1x 原生" : "3DS 画质：2x 超采样（抓帧 800×480）");
        if (texBtn != null) {
            texBtn.setText("纹理：" + texFilterName(Emulator3DS.textureFilter()));
        }
        if (ndsQBtn != null) {
            // 【0.1.265】显示「此刻真的会生效的」组合，而不是干巴巴一个倍率：
            // 软渲染时倍率无意义（内核写死 256×192），标出来免得用户以为 2x 生效了
            int m = NdsAutoTier.mode(this);
            String qLabel;
            if (m == NdsAutoTier.MODE_FPS) {
                qLabel = "1x（软）";
            } else if (m == NdsAutoTier.MODE_QUALITY) {
                qLabel = EmulatorCore.quality() + "x";
            } else {
                int tier = NdsAutoTier.tier(this);
                qLabel = (tier == NdsAutoTier.TIER_SOFT1X) ? "1x（软）"
                        : (tier == NdsAutoTier.TIER_GL2X ? "2x" : "2x（首局实测）");
            }
            ndsQBtn.setText("NDS 画质：" + qLabel);
        }
        if (ndsRenderBtn != null) {
            ndsRenderBtn.setText("NDS 渲染（全局默认）：" + NdsAutoTier.modeLabel(this));
        }
        if (aaBtn != null) {
            int a = Emulator3DS.aa();
            // 【0.1.301】「关」这一档标出满帧，别再让用户以为 2x 才是推荐值
            aaBtn.setText(a == 0 ? "抗锯齿：关·满帧" : (a == 1 ? "抗锯齿：2x" : "抗锯齿：4x"));
        }
        if (rotBtn != null) {
            int r = Emulator3DS.screenRotate();
            rotBtn.setText(r == 3 ? "旋转：自动" : (r == 1 ? "旋转：顺时针" : (r == 2 ? "旋转：逆时针" : "旋转：不转")));
        }
        if (flipBtn != null) {
            flipBtn.setText(Emulator3DS.screenFlip() ? "镜像：开" : "镜像：关");
        }
    }

    /**
     * 左右镜像。旋转只能把画面转正，转不正「字是反着读的」——那是行列式 -1，
     * 必须单独把 u 轴反过来。两个开关独立，8 种组合里总有一个是对的。
     */
    private void toggle3dsFlip() {
        Emulator3DS.setScreenFlip(!Emulator3DS.screenFlip());
        getSharedPreferences("dp_pref", MODE_PRIVATE).edit()
                .putBoolean("flip3ds", Emulator3DS.screenFlip()).apply();
        updateQualityBtn();
        Toast.makeText(this, Emulator3DS.screenFlip()
                ? "镜像：开（左右反一下，字正了就是这一步）"
                : "镜像：关", Toast.LENGTH_SHORT).show();
    }

    /**
     * 屏幕旋转方向：纵向 framebuffer（240x400）的游戏，画面上屏是「躺倒」的，
     * 得转 90° 才能正过来。哪一边对取决于游戏的 framebuffer 旋转约定，
     * 所以做成可实时切换——点了立刻生效，不用重载 ROM。
     */
    private void cycle3dsRotate() {
        int r = Emulator3DS.screenRotate() + 1;
        if (r > 3) r = 0;
        Emulator3DS.setScreenRotate(r);
        getSharedPreferences("dp_pref", MODE_PRIVATE).edit().putInt("rot3ds", r).apply();
        updateQualityBtn();
        Toast.makeText(this, r == 0 ? "屏幕旋转：不转（原始方向）"
                        : (r == 1 ? "屏幕旋转：顺时针 90°" : (r == 2 ? "屏幕旋转：逆时针 90°"
                                                                 : "屏幕旋转：自动（纵向源走逆时针）")),
                Toast.LENGTH_SHORT).show();
    }

    /**
     * 3DS 抗锯齿：只削多边形边缘的锯齿，2D 文字和 UI 不受影响。
     *
     * 【0.1.301】推荐档从 2x 改为「关」。真机 A/B（0.1.300，OPPO K12s）：
     *   动森标题   2x = 40.6fps / 内核 22.8ms，关 = 60.1fps / 10.4ms
     *   马里奥3D大陆 1-1  2x = 50.8~52.5fps / 内核 19.9~20.1ms，关 = 60.0fps / 11.4ms
     *   （另测：关 AA + 内部倍率 2x，动森 47.2fps / 17.7ms —— 倍率 2x 也补不回满帧）
     * PICA 的 MSAA 只有 关/2x/4x 三档，是硬件规格，没有中间档；
     * 想满帧就得关，想要边缘干净就得接受掉帧。属"载入前设"，要重进游戏才生效。
     */
    private void cycle3dsAA() {
        int a = Emulator3DS.aa() + 1;
        if (a > 2) a = 0;
        Emulator3DS.setAA(a);
        getSharedPreferences("dp_pref", MODE_PRIVATE).edit().putInt("aa3ds", a).apply();
        updateQualityBtn();
        Toast.makeText(this, a == 0 ? "3DS 抗锯齿：关（重 3D 满帧，推荐）· 重进游戏生效"
                        : (a == 1 ? "3DS 抗锯齿：MSAA 2x（边缘更顺，动森/马里奥3D 掉到 40~52fps）· 重进游戏生效"
                        : "3DS 抗锯齿：MSAA 4x（最吃带宽）· 重进游戏生效"), Toast.LENGTH_LONG).show();
    }

    private void reloadCurrent() {
        Uri saved = RomStore.rom(this);
        if (saved != null) {
            loadRomUri(saved, RomStore.romName(this));
            return;
        }
        File local = RomStore.romFile(this);
        if (local != null) {
            loadRomFile(local);
            return;
        }
        File fallback = new File(getExternalFilesDir(null), "rom.nds");
        if (!fallback.exists()) {
            Toast.makeText(this, "没有可重载的 ROM", Toast.LENGTH_SHORT).show();
            return;
        }
        loadRomFile(fallback);
    }

    private void loadRomUri(Uri uri, String name) {
        releaseEmulatorSaving();
        String label = name == null || name.isEmpty() ? "rom" : name;
        // 机种守卫：认得出来但还没接入的（GBA/街机等），直接给明确提示，
        // 别让它掉进 NDS 分支报一个「NDS 载入失败」。
        SystemDef sd = SystemDef.detect(label);
        if (sd != null && !sd.runnable() && !sd.nativeRetro()) {
            Toast.makeText(this, sd.label + "：" + (sd.webPlayable()
                    ? "只能在副屏本地跑，请到游戏库里点它（会给你副屏地址）"
                    : "走浏览器通道，" + sd.note), Toast.LENGTH_LONG).show();
            return;
        }
        // 立刻掐掉库扫描：NDS 软渲染对 CPU 抢占极敏感，哈希线程必须让路
        if (library != null) library.requestCancel();
        // 载入期间留 in-flight 标记：万一内核段错误把进程杀掉，下次启动能识别出来
        BootTrace.markLoadStart(this, label);
        try {
            if (isNesName(label)) {
                prepareNes(uri, label);
                return;
            }
            // 【0.1.230】GBA / GB / GBC / SFC：拷进内部目录后走 libretro 内核
            if (sd != null && sd.nativeRetro() && !"nes".equals(sd.id)) {
                prepareRetro(uri, label, sd.id);
                return;
            }
            if (RomStore.is3dsName(label)) {
                prepare3ds(uri, label);
                return;
            }
            EmulatorCore core = new EmulatorCore();
            boolean ok = false;
            try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
                if (pfd != null) {
                    long size = pfd.getStatSize();
                    // 0.1.143：先读 0x200 头拿到 GameCode，把这颗 ROM 的存档类型/强制载入交给内核
                    applyNdsOverrides(readHeaderFromUri(uri));
                    if (size <= 0) {
                        try (android.content.res.AssetFileDescriptor afd = getContentResolver().openAssetFileDescriptor(uri, "r")) {
                            size = afd == null ? 0 : afd.getLength();
                        } catch (Exception ignored) {
                        }
                    }
                    BootTrace.stage(this, "load:nds fd ok size=" + size);
                    BootTrace.stage(this, "load:nds native-init 进入");
                    ok = core.loadRomFd(pfd.getFd(), size, name == null ? "rom.nds" : name);
                    BootTrace.stage(this, "load:nds native-init 返回 " + ok);
                }
            } catch (Throwable e) {
                CrashLog.note("load-nds-fd", e);
                ok = false;
            }
            if (ok) {
                attach(core, name);
                BootTrace.stage(this, "load:nds attach 完成");
            } else {
                core.release();
                String why = core.lastError();
                Toast.makeText(this, why.isEmpty()
                                ? "载入失败，确认选的是 NDS ROM 且可读" : "NDS 载入失败：" + why,
                        Toast.LENGTH_LONG).show();
            }
            refreshRomText();
        } finally {
            BootTrace.clearInflight(this);
        }
    }

    /** NES/FC 家族：FCEUmm 认这三种扩展名（合集/单卡都在这）。 */
    private static boolean isNesName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.endsWith(".nes") || n.endsWith(".unf") || n.endsWith(".unif") || n.endsWith(".fds");
    }

    /**
     * NES/FC 走 libretro，内核要的是真实路径（need_fullpath），SAF 的 fd 用不了，
     * 所以先整份拷进应用目录再载入。ROM 小（通常几十 KB~几 MB），一次拷贝几乎没有等待感。
     */
    private void prepareNes(Uri uri, String name) {
        final String label = name == null || name.isEmpty() ? "game.nes" : name;
        final String safe = label.replaceAll("[\\\\/:*?\"<>|]", "_");
        new Thread(() -> {
            File dir = new File(getFilesDir(), "nes-roms");
            if (!dir.exists() && !dir.mkdirs()) {
                runOnUiThread(() -> Toast.makeText(this, "建不了 nes-roms 目录", Toast.LENGTH_LONG).show());
                return;
            }
            File target = new File(dir, safe);
            boolean ok = copyUriToFile(uri, target, percent -> { });
            runOnUiThread(() -> {
                if (ok && target.length() > 0) loadRomFile(target);
                else Toast.makeText(this, "NES ROM 拷贝失败，检查文件是否可读", Toast.LENGTH_LONG).show();
            });
        }, "nes-copy").start();
    }

    /** 【0.1.230】GBA / GB / GBC / SFC 同样要真实路径，先拷进 <sys>-roms 再载入。 */
    private void prepareRetro(Uri uri, String name, String sysId) {
        final String label = name == null || name.isEmpty() ? ("game." + sysId) : name;
        final String safe = label.replaceAll("[\\\\/:*?\"<>|]", "_");
        new Thread(() -> {
            File dir = new File(getFilesDir(), sysId + "-roms");
            if (!dir.exists() && !dir.mkdirs()) {
                runOnUiThread(() -> Toast.makeText(this, "建不了 " + sysId + "-roms 目录",
                        Toast.LENGTH_LONG).show());
                return;
            }
            File target = new File(dir, safe);
            boolean ok = copyUriToFile(uri, target, percent -> { });
            runOnUiThread(() -> {
                if (ok && target.length() > 0) loadRomFile(target);
                else Toast.makeText(this, "ROM 拷贝失败，检查文件是否可读", Toast.LENGTH_LONG).show();
            });
        }, sysId + "-copy").start();
    }

    /**
     * 【0.1.315】PS1 记忆卡目录 = files/ps1/saves/&lt;游戏基名&gt;。
     * 内核的 memcard1 用 "shared" 模式，会在这目录里建 pcsx-card1.mcd，
     * 每个游戏一份卡，互不覆盖。基名留空或过长时兜一下，别把路径撑爆内核的 Config.Mcd1。
     */
    private File ps1CardDir(File sysDir, File rom) {
        String stem = rom.getName();
        int dot = stem.lastIndexOf('.');
        if (dot > 0) stem = stem.substring(0, dot);
        stem = stem.trim();
        if (stem.isEmpty()) stem = "default";
        if (stem.length() > 60) stem = stem.substring(0, 60);
        File d = new File(new File(sysDir, "saves"), stem);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private boolean loadRomFile(File file) {
        // 【0.1.156】上一个游戏的内核卡死时，native 的 gNdsLock 被跑帧线程占着，
        // 这里再载入新 ROM 只会一起卡死在 nativeInit，UI 直接冻住 → 必须先请用户结束应用。
        if (kernelStalled()) {
            warnNeedRestart();
            return false;
        }
        // 【0.1.153】切 ROM 前先把上一款游戏的进度存下来再彻底中断：
        // 「旧内核还活着就载入新内核」是我们之前所有上下文/线程互踩问题的来源。
        releaseEmulatorSaving();
        SystemDef sd = SystemDef.detect(file.getName());
        if (sd != null && !sd.runnable()) {
            Toast.makeText(this, sd.label + "：走浏览器通道，" + sd.note, Toast.LENGTH_LONG).show();
            return false;
        }
        if (library != null) library.requestCancel();
        BootTrace.markLoadStart(this, file.getName());
        try {
            BootTrace.stage(this, "load:file " + file.getName() + " size=" + file.length());
            if (isNesName(file.getName())) {
                // 0.1.138：NES/FC 走 libretro（FCEUmm），单屏 + 双手柄端口
                File saveDir = new File(getFilesDir(), "nes");
                if (!saveDir.exists()) saveDir.mkdirs();
                final NesCore nes = new NesCore(file.getAbsolutePath(), saveDir.getAbsolutePath());
                BootTrace.stage(this, "load:nes native-load 返回 " + nes.isReady());
                if (nes.isReady()) {
                    attach(nes, file.getName());
                } else {
                    Toast.makeText(this, "NES 载入失败：看看是不是 .nes/.unf/.fds 文件",
                            Toast.LENGTH_LONG).show();
                    nes.release();
                }
                refreshRomText();
                return nes.isReady();
            }
            if (sd != null && sd.nativeRetro() && !"nes".equals(sd.id)) {
                // 【0.1.230】GBA / GB / GBC / SFC：libretro 前端，单屏 4:3，声音走整机音频
                // 【0.1.302】再加 MD / GG / SMS：同为 libretro 前端，内核换成 Genesis Plus GX
                File saveDir = new File(getFilesDir(), sd.id);
                if (!saveDir.exists()) saveDir.mkdirs();
                CoreSource rc;
                String dpTag;
                if ("snes".equals(sd.id)) {
                    rc = new SnesCore(file.getAbsolutePath(), saveDir.getAbsolutePath());
                    dpTag = "Snes";
                } else if ("md".equals(sd.id) || "gg".equals(sd.id) || "sms".equals(sd.id)) {
                    rc = new MdCore(file.getAbsolutePath(), saveDir.getAbsolutePath());
                    dpTag = "Md";
                } else if ("ps1".equals(sd.id)) {
                    // 【0.1.303】PS1：saveDir 就是 files/ps1，内核在其中直接找 scph*.bin 与记忆卡
                    // 【0.1.305】没有 BIOS 时先提示一次：HLE 能进游戏，但部分盘会黑屏/卡开头
                    Ps1Bios.hintOnce(this);
                    // 【0.1.315】记忆卡与 BIOS 分家：卡落在 files/ps1/saves/<游戏基名>，
                    // 内核 memcard1 = "shared" 在那里建 pcsx-card1.mcd，一游戏一份。
                    rc = new Ps1Core(file.getAbsolutePath(), saveDir.getAbsolutePath(),
                            ps1CardDir(saveDir, file).getAbsolutePath());
                    dpTag = "Ps1";
                } else {
                    rc = new GbaCore(file.getAbsolutePath(), saveDir.getAbsolutePath());
                    dpTag = "Gba";
                }
                BootTrace.stage(this, "load:" + sd.id + " native-load 返回 " + rc.isReady());
                if (rc.isReady()) {
                    attach(rc, file.getName());
                } else {
                    Toast.makeText(this, sd.label + " 载入失败：内核拒绝了这款 ROM（看 logcat 的 Dp"
                            + dpTag + "）", Toast.LENGTH_LONG).show();
                    rc.release();
                }
                refreshRomText();
                return rc.isReady();
            }
            if (RomStore.is3dsName(file.getName())) {
                // 【0.1.168】首次载入先装一份到内部存储，再从内部跑：
                // 外面那份（下载/解压出来的 .cia/.3ds）装完就能删，空间只占一份，
                // 也不会再出现「同一款在库里挂三行重复」。
                // 【0.1.250-e10】例外：路径本身已经是「装好的标题」
                // （.../title/<hi8>/<lo8>/content/xxxx.app）时不再拷第二份，直接按标题载入。
                final boolean isTitle3 = is3dsTitlePath(file);
                if (isTitle3) {
                    String name = RomStore.displayNameForContent(this, file.getAbsolutePath());
                    if (name == null || name.isEmpty()) name = file.getName();
                    if (pending3dsLabel != null && !pending3dsLabel.isEmpty()) name = pending3dsLabel;
                    return load3dsDirect(file, name);
                }
                // 本地 .cia：也走「装成标题」弹窗（源就是这个文件，安装时不用再拷进缓存）
                if (file.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".cia")) {
                    // 【0.1.272】更新包要最先判：库里点卡片时，下面那条「已装 → 直接启动」
                    // 会把补丁当成游戏本体跑起来（漏判就出这个错）。
                    long tidCard = RomStore.titleIdFor(this, file.getName(), file.length());
                    if (tidCard == 0) {
                        // 记录里没有（补丁常落这条缝）→ 直接读 CIA 自己的 TMD
                        tidCard = RomStore.titleIdFromCia(file);
                    }
                    BootTrace.stage(this, "3ds-cia 卡片查表 " + file.getName() + " size=" + file.length()
                            + " tid=" + String.format("%016X", tidCard)
                            + " installed=" + RomStore.installedContentFor(this, file.getName(), file.length())
                            + " | 记录=" + RomStore.debugRecords(this));
                    if (classify3dsTitle(tidCard) != 0) {
                        int kindCard = classify3dsTitle(tidCard);
                        final long tidRun = tidCard;
                        BootTrace.stage(this, "load:3ds 卡片是非本体（kind=" + kindCard + " "
                                + String.format("%016X", tidCard) + "）" + file.getName() + " → 不直接运行");
                        handle3dsNonBaseEntry(kindCard, tidCard, file.getName(),
                                RomStore.installedContentFor(this, file.getName(), file.length()),
                                () -> ask3dsInstallModeForFile(file, file.getName()),
                                () -> {
                                    // 【1.0.10】真跑起来了就洗白：表头判非本体，内容却能用。
                                    if (load3dsDirect(file, file.getName())) {
                                        RomStore.markRunnableTitle(this, tidRun);
                                    }
                                });
                        refreshRomText();
                        return true;
                    }
                    String installed = RomStore.installedContentFor(this, file.getName(), file.length());
                    if (installed != null && new File(installed).isFile()) {
                        pending3dsLabel = file.getName();
                        BootTrace.stage(this, "load:3ds 已装标题，直接启动 " + installed);
                        return load3dsDirect(new File(installed), file.getName());
                    }
                    ask3dsInstallModeForFile(file, file.getName());
                    refreshRomText();
                    // 安装/选择是异步的，真正的载入在弹窗流程结束后继续
                    return true;
                }
                // 【0.1.272】裸档直接读，不装：.cci/.3ds/.cxi 本身就是一个完整镜像，
                // 内核能直接从路径读，拷一份进内部只是白占一倍空间（也拖慢首次启动）。
                String lower3 = file.getName().toLowerCase(java.util.Locale.ROOT);
                if (lower3.endsWith(".cci") || lower3.endsWith(".3ds") || lower3.endsWith(".cxi")) {
                    BootTrace.stage(this, "load:3ds 直读（不安装）" + file.getName()
                            + " size=" + file.length());
                    return load3dsDirect(file, file.getName());
                }
                File installed3 = install3dsIfNeeded(file);
                if (installed3 == null) {
                    refreshRomText();
                    return false;
                }
                return load3dsDirect(installed3, file.getName());
            }
            // 0.1.143：本地文件路径也按 GameCode 应用「存档类型 / 强制载入」
            byte[] hdr = new byte[0x200];
            try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                in.read(hdr);
            } catch (Exception ignored) {
            }
            applyNdsOverrides(hdr);
            EmulatorCore core = new EmulatorCore();
            boolean ok = core.loadRom(file.getAbsolutePath());
            BootTrace.stage(this, "load:nds native-init 返回 " + ok);            if (ok) {
                attach(core, file.getName());
            } else {
                core.release();
                String why = EmulatorCore.libraryError();
                if (!why.isEmpty()) {
                    Toast.makeText(this, "NDS 内核库加载失败：" + why, Toast.LENGTH_LONG).show();
                }
            }
            refreshRomText();
            return ok;
        } finally {
            BootTrace.clearInflight(this);
        }
    }

    private void attach(CoreSource core, String name) {        emulator = core;
        // 【0.1.321】载入新游戏＝新内存会话：上一个游戏的首扫候选表对这里没有意义，
        // 不清的话面板重开会对着新内核的旧地址列表做「再扫」。
        MemTools.clearSession();
        // 【0.1.272】别再写「软渲染」：3DS 走的是 GPU 后端（GL/Vulkan 两版 so 之一），
        // 这个字符串只是主界面副标题，写错会让人以为性能全在 CPU 上。
        // 【1.0.8】复古内核不再一律写成 melonDS：Snes9x / Genesis Plus GX / mGBA / FCEUmm
        // 各写各的，否则主界面副标题和 /api/state 的 kernel 字段全是错的（真机上看过
        // 「SFC 游戏跑着但写着 melonDS」）。
        if (core instanceof Emulator3DS) {
            kernelLabel = "Azahar（3DS · GPU 后端 · 音频待接）";
        } else if (core instanceof SnesCore) {
            kernelLabel = "Snes9x（SFC · 软渲染 · 存档自动回写）";
        } else if (core instanceof MdCore) {
            kernelLabel = "Genesis Plus GX（MD · 软渲染 · 存档自动回写）";
        } else if (core instanceof GbaCore) {
            kernelLabel = "mGBA（GBA · 软渲染 · 存档自动回写）";
        } else if (core instanceof NesCore) {
            kernelLabel = "FCEUmm（FC · 软渲染 · 存档自动回写）";
        } else if (core instanceof Ps1Core) {
            kernelLabel = "PCSX-ReARMed（PS1 · 软渲染 · 存档自动回写）";
        } else {
            kernelLabel = "melonDS（NDS · 软渲染 · 存档自动回写）";
        }
        audio.start(core);
        EmulatorCoreHolder.set(core);
        server.attachEmulator(core);
        romLoaded = true;
        romLabel = name == null || name.isEmpty() ? "rom" : name;
        server.setKernelInfo(kernelLabel, romLabel);
        // 【0.1.157】先问完「继续 / 新游戏」，再打开游戏画面。
        // 旧写法把弹窗和 startActivity 一起 post：游戏画面一起来就把弹窗盖在下面，
        // 用户按 ✕ 回主界面才看见它 —— 这就是「弹窗时机不合时宜」的成因。
        // 【0.1.158】选完必须直接进游戏画面：以前只在进程内第一次载入时自动进，
        // 之后再载入要点一次主菜单「开始游戏」，多一步且容易以为没载入成功。
        final Runnable enterGame = () -> openEmulator();
        askResumeOrColdStart(core, enterGame);
    }

    /** 进程内只自动进一次游戏画面，之后由按钮控制。 */
    private static boolean viewOpened = false;
    /**
     * 【0.1.265】自动档降级后的机器重载：跳过「继续游戏」询问，直接接上次进度。
     * 只在 reloadAfterAutoTier 带的 dp_auto_continue 生效一次。
     */
    private boolean autoContinueQuiet = false;

    /**
     * 打开游戏画面。可以从任何线程调用（内部切主线程）。
     * 【0.1.158】固定带 REORDER_TO_FRONT + SINGLE_TOP：重复载入时把已有的游戏画面带到前面，
     * 不再往栈里叠一串一样的 Activity。
     */
    private void openEmulator() {
        handler.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (!romLoaded || emulator == null) {
                Toast.makeText(MainActivity.this,
                        "还没载入 ROM（或内核已释放），先点「选 ROM 文件」或「重载 ROM」",
                        Toast.LENGTH_LONG).show();
                return;
            }
            viewOpened = true;
            // 【0.1.250-e2】进游戏前一律解除急停：上一条退出路径可能把它置上了
            // （例如「不保存就关」对话框点了取消）。
            if (emulator != null) emulator.holdFrames(false);
            try {
                Intent it = new Intent(MainActivity.this, EmulatorActivity.class);
                it.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(it);
            } catch (Throwable e) {
                CrashLog.note("open-view", e);
                Toast.makeText(MainActivity.this, "打开游戏画面失败：" + e, Toast.LENGTH_LONG).show();
            }
        });
    }

    /**
     * 3DS ROM 必须落到私有目录的普通文件——Azahar 的 Load() 只认真实路径，
     * SAF 的 fd 走不通；第一次载入要整份拷一份，之后同名同大小直接复用。
     * 这里把「空间够不够 / 拷完对不对 / 内核为什么拒绝」三件事都摊开讲清楚。
     */
    private void prepare3ds(Uri uri, String name) {
        final String label = name == null || name.isEmpty() ? "rom" : name;
        final String safe = label.replaceAll("[\\\\/:*?\"<>|]", "_");

        long want = -1;
        try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
            if (pfd != null) want = pfd.getStatSize();
        } catch (Exception ignored) {
        }
        final long wantSize = want;

        // 【0.1.250-e10】.cia 走「装成标题」路线（三选项弹窗在 ask3dsInstallMode 里）。
        if (label.toLowerCase(java.util.Locale.ROOT).endsWith(".cia")) {
            prepare3dsCia(uri, label, wantSize);
            return;
        }

        copy3dsAndRun(uri, label, wantSize);
    }

    /** 旧路线：整份拷进 <外部私有>/roms 再按文件运行（.3ds/.cci，或用户明确选「不安装」）。 */
    private void copy3dsAndRun(Uri uri, String label, long wantSize) {
        final String safe = label.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (wantSize > 0) {
            long free = freeBytes(getExternalFilesDir(null));
            if (free < wantSize + 64L * 1024 * 1024) {
                Toast.makeText(this, String.format("空间不足：3DS 镜像需要先整份拷进应用目录，约需 %s，当前可用 %s",
                        mb(wantSize + 64L * 1024 * 1024), mb(free)), Toast.LENGTH_LONG).show();
                return;
            }
        }
        Toast.makeText(this, String.format("准备 3DS ROM（%s，首次需整份拷贝）", mb(Math.max(wantSize, 0))),
                Toast.LENGTH_LONG).show();

        new Thread(() -> {
            File dir = new File(getExternalFilesDir(null), "roms");
            if (!dir.exists() && !dir.mkdirs()) {
                runOnUiThread(() -> Toast.makeText(this, "建不了 roms 目录，检查存储权限", Toast.LENGTH_LONG).show());
                return;
            }
            File target = new File(dir, safe);
            copyError = "";
            boolean copied = copyUriToFile(uri, target, percent -> runOnUiThread(() ->
                    status.setText("内核：拷贝 3DS ROM " + percent + "%")));
            if (!copied) {
                String why = copyError.isEmpty() ? "拷贝中断" : copyError;
                runOnUiThread(() -> {
                    Toast.makeText(this, "拷贝失败：" + why, Toast.LENGTH_LONG).show();
                    refreshRomText();
                });
                return;
            }
            Emulator3DS core = new Emulator3DS();
            boolean ok = core.loadRom(target.getAbsolutePath());
            final String loadError = ok ? "" : core.lastError();
            if (!ok) core.release();
            runOnUiThread(() -> {
                if (ok) {
                    attach(core, label);
                } else {
                    Toast.makeText(this, "3DS 载入失败：" + loadError, Toast.LENGTH_LONG).show();
                }
                refreshRomText();
            });
        }, "rom-copy").start();
    }

    // ===== 0.1.250-e10：.cia 装成标题到虚拟 SD 卡 =====

    /** 路径本身已经是「装好的标题」：.../title/<hi8>/<lo8>/content/xxxx.app */
    private static boolean is3dsTitlePath(File f) {
        if (f == null) return false;
        String p = f.getAbsolutePath();
        return f.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".app")
                && p.contains(java.io.File.separator + "title" + java.io.File.separator);
    }

    /** 从「装好的标题」启动时的显示名（content 路径是 00000000.app，不能直接当名字给用户看）。 */
    private String pending3dsLabel = "";

    /**
     * .cia 的入口：
     *  - 装过（RomStore 里有记录且 content 还在）→ 直接按标题启动，不再拷、不再装；
     *  - 没装过 → 弹三选项（装完删源 / 仅安装 / 不安装直载）。
     */
    /**
     * 【0.1.272】按 title id 高位分类 —— 补丁/DLC 都不能单独运行：
     *  00040000 本体（唯一能直接启动的）
     *  0004000E 更新包（汉化/补丁），低 32 位 = 本体低 32 位
     *  0004008C 追加内容（DLC），必须有本体
     *  其余（00040010 系统程序 / 0004001B 系统数据 / 00048005 TWL 等）也不是游戏
     * 返回 0 = 本体或未知（放行），1 = 更新包，2 = DLC，3 = 系统标题。
     */
    /** 【1.0.10】设置页那颗「显示补丁 / DLC」按钮的文案（开关状态唯一真源是 Library 的 prefs）。 */
    private String extrasBtnText() {
        return Library.show3dsExtras(this) ? "显示补丁/DLC：开" : "显示补丁/DLC：关";
    }

    private static int classify3dsTitle(long tid) {
        // 【1.0.10】判据收进 RomStore，库扫描与点击判定共用同一份，避免两处逻辑漂移
        return RomStore.titleKind(tid);
    }

    /**
     * 不是本体时点进库里/安装包时的说法：已装 → 只解释；没装 → 给「安装」和「直接运行试试」。
     *
     * 【0.1.401】加了「直接运行」：汉化组/整合包常把本体内容重新打成更新包或 DLC 的 title id，
     * 光看表头会被判成非本体。到底能不能直读是内容说了算，让用户一键试，比替他判死更靠谱。
     */
    private void handle3dsNonBaseEntry(int kind, long tid, String label, String installed,
                                       Runnable install, Runnable directRun) {
        if (installed == null) {
            // 安装记录会丢，但虚拟 SD 卡目录不会：按 title id 反查一次再决定说「已装」还是「要先装」
            installed = RomStore.installedContentByTitleId(this, tid);
        }
        String what = kind == 1 ? "更新包（汉化/补丁）" : kind == 2 ? "追加内容（DLC）" : "系统标题";
        String tail = kind == 1
                ? "它装好后由游戏本体在读取内容时自动叠加，从本体启动就会生效。"
                : kind == 2
                ? "它必须跟着本体一起用：先装本体，再从本体启动，追加内容才会被读到。"
                : "系统程序/系统数据不是游戏，装进虚拟 SD 卡也不会出现在游戏列表里。";
        if (installed != null && new File(installed).isFile()) {
            new AlertDialog.Builder(this)
                    .setTitle("这是" + what + "，不能单独运行")
                    .setMessage("「" + label + "」是对应游戏的" + what + "，不是游戏本体。\n\n"
                            + tail + "\n\n它已经装进虚拟 SD 卡了，这里不用点运行。")
                    .setPositiveButton("知道了", null)
                    .show();
            return;
        }
        String guess = "\n\n（有些整合包/汉化包会把本体内容重新打成更新包的 ID，表头看着是"
                + what + "，内容其实能跑。可以直接运行试试——起不起得来取决于内容是否加密。）";
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("这是" + what + "，要先安装")
                .setMessage("「" + label + "」是对应游戏的" + what + "，不能单独运行。\n\n" + tail
                        + guess + missingKeysNote())
                .setPositiveButton("现在安装", (d, w) -> {
                    if (install != null) install.run();
                })
                .setNegativeButton("取消", null);
        if (directRun != null) {
            b.setNeutralButton("直接运行试试", (d, w) -> directRun.run());
        }
        b.show();
    }

    private void prepare3dsCia(Uri uri, String label, long wantSize) {
        long tid = RomStore.titleIdFor(this, label, wantSize);
        if (tid == 0) tid = RomStore.titleIdFromCiaUri(this, uri);
        String installed = RomStore.installedContentFor(this, label, wantSize);
        // 【0.1.272】查表结果写进 boot-trace：补丁卡没被拦住时要能立刻看出
        // 「是名字/大小对不上记录」还是「记录里 titleId 是 0」。
        BootTrace.stage(this, "3ds-cia 查表 " + label + " want=" + wantSize
                + " tid=" + String.format("%016X", tid) + " installed=" + installed
                + " | 记录=" + RomStore.debugRecords(this));
        if (classify3dsTitle(tid) != 0) {
            int kind = classify3dsTitle(tid);
            BootTrace.stage(this, "load:3ds 非本体（kind=" + kind + " "
                    + String.format("%016X", tid) + "）" + label + " → 不直接运行");
            handle3dsNonBaseEntry(kind, tid, label, installed,
                    () -> start3dsInstall(uri, label, wantSize, false), null);
            refreshRomText();
            return;
        }
        if (installed != null && new File(installed).isFile()) {
            BootTrace.stage(this, "load:3ds 已装标题，直接启动 " + installed);
            pending3dsLabel = label;
            loadRomFile(new File(installed));
            return;
        }
        ask3dsInstallMode(uri, label, wantSize);
    }

    private void ask3dsInstallMode(Uri uri, String label, long wantSize) {
        // 【0.1.272】CIA 只走安装：「不安装直接跑」那条路会让补丁/本体都以裸文件方式读，
        // 缺 Secure1、DLC 读不到之类的问题全来自这里，干脆去掉这个选项。
        String[] items = new String[]{
                "安装并删除源文件（可省 " + mb(Math.max(wantSize, 0)) + "，删了不可恢复）",
                "仅安装，保留源文件 · 推荐"
        };
        new AlertDialog.Builder(this)
                .setTitle("安装 " + label)
                .setItems(items, (dlg, which) -> {
                    if (which == 0) confirmDeleteSource(uri, label, wantSize);
                    else start3dsInstall(uri, label, wantSize, false);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 选项 1 的二次确认：删源之前把后果讲清楚。 */
    private void confirmDeleteSource(Uri uri, String label, long wantSize) {
        new AlertDialog.Builder(this)
                .setTitle("确认删除源文件")
                .setMessage("安装成功后会删除：\n" + label + "（" + mb(Math.max(wantSize, 0)) + "）\n\n"
                        + "删除后无法恢复，要重装只能重新下载。已装好的游戏不受影响。")
                .setPositiveButton("安装并删除", (d, w) -> start3dsInstall(uri, label, wantSize, true))
                .setNegativeButton("改成只安装", (d, w) -> start3dsInstall(uri, label, wantSize, false))
                .setNeutralButton("取消", null)
                .show();
    }

    /** 用户自备的 3DS 密钥表在不在（正式版内核不内置任何密钥，加密内容全靠它解）。 */
    private boolean aesKeysPresent() {
        File f = new File(getExternalFilesDir(null), "saves/sysdata/aes_keys.txt");
        return f.isFile() && f.length() > 0;
    }

    /**
     * 【0.1.400】安装失败时把内核日志尾部那句真话翻出来。
     *
     * 内核安装失败只回状态码（3 = ErrorAborted），具体是「缺密钥」「内容加密」还是「写不进去」
     * 全在 saves/log/dualpane3ds_log.txt 里。不读它，UI 只能干巴巴说一句「写入失败」，
     * 用户既不知道该换文件还是该放密钥。这里只读尾部 8KB，装一次就能给准原因。
     */
    private String ciaInstallFailHint() {
        try {
            File lg = new File(getExternalFilesDir(null), "saves/log/dualpane3ds_log.txt");
            if (!lg.isFile() || lg.length() <= 0) return "";
            long len = lg.length();
            long from = Math.max(0, len - 8192);
            String tail;
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(lg, "r")) {
                raf.seek(from);
                byte[] buf = new byte[(int) (len - from)];
                raf.readFully(buf);
                tail = new String(buf, java.nio.charset.StandardCharsets.UTF_8);
            }
            final boolean noKeys = !aesKeysPresent();
            final boolean secureMissing = tail.contains("Secure1 KeyX missing")
                    || tail.contains("Secure2 KeyX missing");
            if (secureMissing && noKeys) {
                return "安装中断：这份 .cia 是零售加密版，内容需要 Secure1/Secure2 密钥才能解开，"
                        + "而本机还没导入密钥。\n\n"
                        + "三条出路：① 换未加密（decrypted）的 .cia；② 设置页开「高级设置」→「高级」组里「导入密钥」"
                        + "选你自己主机的 aes_keys.txt（boot9 生成），再装一次；③ 直接用 .3ds / .cci 镜像跑，这条路不需要密钥。";
            }
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("aborted with error code ([0-9a-fA-F]{8})").matcher(tail);
            if (m.find()) {
                return "内核报错码：" + m.group(1) + (noKeys ? "（本机没有 aes_keys.txt，加密内容解不开）" : "");
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** 没密钥时在安装确认弹窗里先说一句，省得用户对着「装到一半失败」发懵。 */
    private String missingKeysNote() {
        return aesKeysPresent() ? ""
                : "\n\n提示：本机还没导入 3DS 密钥。加密的零售 .cia 缺密钥会装到一半失败——"
                + "真要装，先在设置页开「高级设置」，到「高级」组里点「导入密钥」选自己的 aes_keys.txt；"
                + "未加密（decrypted）的 .cia 不受影响。";
    }

    /**
     * 【0.1.500】试着把 Uri 换成真实文件路径。
     *
     * 纯粹为了省一份空间：能直接读原文件时，安装就不必再把它整个拷进 cache
     * （动森那种 885MB 的 CIA，这一拷就是峰值多占一整份）。
     * 拿不到、或者拿到了但没有读权限，返回 null，调用方照旧走 cache 拷贝。
     */
    private String realPathForInstall(Uri uri) {
        try {
            if (uri == null) return null;
            final String scheme = uri.getScheme();
            if ("file".equals(scheme)) {
                final String p = uri.getPath();
                return readableCia(p) ? p : null;
            }
            if (!"content".equals(scheme)) return null;
            String docId;
            try {
                docId = DocumentsContract.getDocumentId(uri);
            } catch (Throwable t) {
                return null;
            }
            if (docId == null) return null;
            final int colon = docId.indexOf(':');
            if (colon <= 0) return null;
            final String type = docId.substring(0, colon);
            final String rel = docId.substring(colon + 1);
            final String p;
            if ("primary".equalsIgnoreCase(type)) {
                p = android.os.Environment.getExternalStorageDirectory() + "/" + rel;
            } else if ("home".equalsIgnoreCase(type)) {
                p = android.os.Environment.getExternalStorageDirectory() + "/Documents/" + rel;
            } else {
                p = "/storage/" + type + "/" + rel;
            }
            return readableCia(p) ? p : null;
        } catch (Throwable t) {
            CrashLog.note("3ds-real-path", t);
            return null;
        }
    }

    /** 路径必须真的是个能打开的非空文件，才敢绕过 cache 直接用。 */
    private boolean readableCia(String path) {
        if (path == null) return false;
        final File f = new File(path);
        if (!f.isFile() || f.length() <= 0 || !f.canRead()) return false;
        // 能真打开一次才算数：SAF 报的路径有可能「看得见、打不开」
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 真正的安装：能直读原文件就直接装（省一份 cache 拷贝），否则先拷一份进 cache
     * （内核要真实路径），交给 InstallCIA 写进虚拟 SD 卡，
     * 装完立刻删掉 cache 里那份 —— 所以这条路线下不会再出现「内部 roms 副本」那第二份占用。
     * 选 1 的话再把源文件删掉（SAF deleteDocument，失败就退回删内部同名副本）。
     */
    private void start3dsInstall(Uri uri, String label, long wantSize, boolean deleteSource) {
        // 【0.1.500】能拿到真实路径就直接用，不再拷一份进 cache
        final String directPath = realPathForInstall(uri);
        long free = freeBytes(getExternalFilesDir(null));
        if (directPath == null && wantSize > 0 && free < wantSize + 64L * 1024 * 1024) {
            Toast.makeText(this, String.format("空间不足：安装需要先拷一份到缓存，约需 %s，当前可用 %s",
                    mb(wantSize + 64L * 1024 * 1024), mb(free)), Toast.LENGTH_LONG).show();
            return;
        }

        final android.widget.TextView msg = new android.widget.TextView(this);
        msg.setText("正在准备…");
        msg.setTextSize(13f);
        msg.setPadding(dp(16), dp(12), dp(16), dp(6));
        final android.widget.ProgressBar bar = new android.widget.ProgressBar(
                this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(dp(8), 0, dp(8), 0);
        box.addView(msg);
        box.addView(bar, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(6)));
        final android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle("安装到虚拟 SD 卡 · " + label)
                .setView(box)
                .setCancelable(false)
                .create();
        dialog.show();

        new Thread(() -> {
            // borrowed = 直接借用的原文件：装完绝对不能删，删了用户的源文件就没了
            final boolean borrowed = directPath != null;
            final File dst = borrowed ? new File(directPath)
                    : new File(getCacheDir(), "install3ds_" + System.currentTimeMillis() + ".cia");
            String copyErrorText = null;
            if (borrowed) {
                runOnUiThread(() -> msg.setText("直接使用原文件（不额外占空间）…"));
            } else {
                try (java.io.InputStream in = getContentResolver().openInputStream(uri);
                     java.io.OutputStream out = new java.io.FileOutputStream(dst)) {
                    if (in == null) throw new java.io.IOException("打不开源文件");
                    byte[] buf = new byte[4 << 20];
                    int n;
                    long total = 0;
                    int lastPct = -1;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                        int pct = wantSize > 0 ? (int) (total * 1000 / wantSize) : 0;
                        if (pct != lastPct) {
                            lastPct = pct;
                            final int p = pct;
                            runOnUiThread(() -> {
                                msg.setText("正在拷贝… " + (p / 10) + "%");
                                bar.setProgress(Math.min(p, 1000));
                            });
                        }
                    }
                } catch (Exception e) {
                    copyErrorText = e.getMessage() == null ? e.toString() : e.getMessage();
                }
            }

            if (copyErrorText != null) {
                //noinspection ResultOfMethodCallIgnored
                if (!borrowed) dst.delete();
                final String why = copyErrorText;
                runOnUiThread(() -> {
                    try { dialog.dismiss(); } catch (Exception ignored) { }
                    new AlertDialog.Builder(this)
                            .setTitle("安装失败")
                            .setMessage("拷贝源文件失败：" + why)
                            .setPositiveButton("知道了", null)
                            .show();
                });
                return;
            }

            // 安装前这一次解析只当校验用（解析不出内容和 title，就不是可安装的 CIA）。
            // 它算出的 content 路径不可信：此时 tmd 还没落盘，content ID 只能取到 0，
            // 拼出来永远是 00000000.app。真正判断「装成没装成」靠下面装完后的那次复查。
            final Emulator3DS.TitleInfo pre =
                    Emulator3DS.parseTitleInfo(Emulator3DS.installedContent(dst.getAbsolutePath()));
            if (pre.contentPath == null || pre.contentPath.isEmpty()) {
                //noinspection ResultOfMethodCallIgnored
                if (!borrowed) dst.delete();
                runOnUiThread(() -> {
                    try { dialog.dismiss(); } catch (Exception ignored) { }
                    new AlertDialog.Builder(this)
                            .setTitle("不能安装")
                            .setMessage("这个文件解析不出标题（不是可安装的 .cia，或文件已损坏）。\n")
                            .setPositiveButton("改为按文件运行", (d2, w2) -> copy3dsAndRun(uri, label, wantSize))
                            .setNegativeButton("取消", null)
                            .show();
                });
                return;
            }

            // 【1.0.6】旧 content 清理：同一 title 装新版本时，旧版本 .app 的文件名（content ID）
            // 与新的不同，会原地留在 content/ 里，用户看到的就是「装一次副本 +1」。
            // 装前拍一份 mtime 快照，装成功后只删「装前就在、装后 mtime 没变」的 .app ——
            // 本次写过的文件 mtime 一定变，不会误删；.tmd 一律不碰。
            final File preContentDir = new File(pre.contentPath).getParentFile();
            final Map<String, Long> preAppMtimes = snapshotAppMtimes(preContentDir);
            runOnUiThread(() -> msg.setText("正在写入虚拟 SD 卡（装成标题）…"));
            final long tInstall = System.currentTimeMillis();
            final int st = Emulator3DS.installCia(dst.getAbsolutePath(), (done, totalBytes) -> {
                if (totalBytes <= 0) return;
                final int p = (int) (done * 1000 / totalBytes);
                runOnUiThread(() -> bar.setProgress(p));
            });
            // 【0.1.500】装完必须再查一次。content 在 SD 卡上是按 content ID 命名的
            // （content/<content_id>.app），而安装前那次解析时 tmd 还没落盘，content ID
            // 只能取到 0，算出来永远是 00000000.app。于是「content ID 不是 0」的 CIA
            // 装完必然对不上号：报「安装失败」、库里还不登记，那几百 MB 就成了不明占用。
            // 现在以盘上事实为准：装完重查一次，拿不到才退回装前的预判。
            final Emulator3DS.TitleInfo post = (st == 0)
                    ? Emulator3DS.parseTitleInfo(Emulator3DS.installedContent(dst.getAbsolutePath()))
                    : null;
            final Emulator3DS.TitleInfo fin = (post != null && post.contentPath != null
                    && !post.contentPath.isEmpty()) ? post : pre;
            // 【0.1.400】写入失败只报一句「写入失败」没法定位：把返回码、耗时、内核原话、
            // 目标 content 实际落盘字节数一起写进 boot-trace，装一次就能看出卡在哪一步。
            BootTrace.stage(this, "3ds-install 返回 " + st + " 耗时 "
                    + (System.currentTimeMillis() - tInstall) + "ms · "
                    + Emulator3DS.installStatusText(st) + " · 目标 " + fin.contentPath
                    + " · 落盘 " + new File(fin.contentPath).length() + "B");
            //noinspection ResultOfMethodCallIgnored
            if (!borrowed) dst.delete();

            final boolean okInstall = (st == 0) && new File(fin.contentPath).isFile();
            final boolean baseInstall = ((fin.titleId >>> 32) & 0xFFFFFFFFL) == 0x00040000L;
            String deletedNote = "";
            if (okInstall) {
                // 【1.0.6】清掉同一 title 下旧版本残留的 .app（只在装成功后做，失败一律不碰）
                final File postDir = new File(fin.contentPath).getParentFile();
                if (postDir != null && preContentDir != null
                        && postDir.getAbsolutePath().equals(preContentDir.getAbsolutePath())) {
                    final int stale = pruneStaleApps(postDir, preAppMtimes);
                    if (stale > 0) {
                        BootTrace.stage(this, "旧 content 清理：删掉 " + stale + " 个未被本次写入的 .app");
                    }
                } else if (postDir != null) {
                    // DLC 的 .app 在 content/00000000/ 下，与装前预判目录不同：宁可不删
                    BootTrace.stage(this, "旧 content 清理跳过（目录不一致）：预判 " + preContentDir
                            + " 实际 " + postDir);
                }
                // 记源包：库内直读时源文件就是 dst；拷进 cache 的那种没有稳定路径，不记。
                if (borrowed) {
                    RomStore.saveSource(this, fin.titleId, dst.getAbsolutePath(), wantSize, label);
                }
                if (baseInstall) RomStore.saveTitleInstall(this, label, wantSize, fin.titleId, fin.contentPath);
                // 之前按旧路线拷进内部 roms/ 的那份也清掉：装成标题后它只剩占地方。
                File legacyDir = getExternalFilesDir("roms");
                if (legacyDir != null) {
                    File old = new File(legacyDir, label.replaceAll("[\\\\/:*?\"<>|]", "_"));
                    //noinspection ResultOfMethodCallIgnored
                    if (old.isFile()) old.delete();
                }
                if (deleteSource) {
                    boolean gone = false;
                    try {
                        gone = DocumentsContract.deleteDocument(getContentResolver(), uri);
                    } catch (Throwable t) {
                        CrashLog.note("3ds-del-source", t);
                    }
                    deletedNote = gone ? "\n\n源文件已删除。"
                            : "\n\n源文件删不掉（文件管理器不给权限），请手动删除。";
                }
            }

            final String note = deletedNote;
            final String srcNote = (okInstall && borrowed && !deleteSource)
                    ? "\n源包 " + formatSize(wantSize) + " 没删，可在「设置 → 存储管理」删" : "";
            // 【1.0.9】系统 Toast 只肯显示两行左右，补丁/DLC 那条要压成一行短尾，
            // 否则「从本体启动即生效」这句正是用户最需要看的，反倒被截掉。
            final String dlcTail = note.contains("删不掉")
                    ? "｜源文件删不掉，请手动删"
                    : (!note.isEmpty() ? "｜源文件已删"
                    : (borrowed ? "｜源包没删，存储管理可删" : ""));
            runOnUiThread(() -> {
                try { dialog.dismiss(); } catch (Exception ignored) { }
                if (okInstall && baseInstall) {
                    Toast.makeText(this, "已装成标题，开始启动" + srcNote + note, Toast.LENGTH_LONG).show();
                    pending3dsLabel = label;
                    loadRomFile(new File(fin.contentPath));
                } else if (okInstall) {
                    // 【1.0.9】原来这里报的是 16 位 title id，普通用户看不懂，也看不出装的是哪个包。
                    // 改成「包名 + 体积 + 怎么生效」，并压在两行内（Toast 再多就截）。
                    Toast.makeText(this, "已装好补丁 / DLC：" + label + "（" + formatSize(wantSize) + "）"
                            + "\n从本体启动即生效" + dlcTail, Toast.LENGTH_LONG).show();
                    refreshLibrary(true);
                } else {
                    String text = Emulator3DS.installStatusText(st);
                    if (st == 0) text = "安装返回成功，但没找到装好的内容文件（可能被安全软件拦了）";
                    if (st != 0) {
                        String why = ciaInstallFailHint();
                        if (!why.isEmpty()) text = why.startsWith("安装中断") ? why : text + "\n\n" + why;
                    }
                    new AlertDialog.Builder(this)
                            .setTitle("安装失败")
                            .setMessage(text + "\n\n要按文件直接运行吗？")
                            .setPositiveButton("按文件运行", (d2, w2) -> copy3dsAndRun(uri, label, wantSize))
                            .setNegativeButton("取消", null)
                            .show();
                }
            });
        }, "3ds-install").start();
    }

    /** 直接按给定文件（通常是装好的标题 content）载入，不做任何拷贝。 */
    private boolean load3dsDirect(File f, String label) {
        final Emulator3DS core3 = new Emulator3DS();
        final boolean ok3 = core3.loadRom(f.getAbsolutePath());
        BootTrace.stage(this, "load:3ds native-init 返回 " + ok3);
        if (ok3) {
            attach(core3, label);
        } else {
            Toast.makeText(this, "3DS 载入失败：" + core3.lastError(), Toast.LENGTH_LONG).show();
            core3.release();
        }
        refreshRomText();
        return ok3;
    }

    /** 本地 .cia（已经落在磁盘上的那个文件）：只装，安装时不用再拷进缓存。 */
    private void ask3dsInstallModeForFile(File src, String label) {
        long tid = RomStore.titleIdFor(this, label, src.length());
        if (tid == 0) tid = RomStore.titleIdFromCia(src);
        if (classify3dsTitle(tid) != 0) {
            // 【0.1.272】非本体（补丁/DLC/系统标题）不给「直接按文件运行」这条路，也不当游戏启动
            int kindFile = classify3dsTitle(tid);
            final long tidFileRun = tid;
            BootTrace.stage(this, "load:3ds 本地非本体（kind=" + kindFile + " "
                    + String.format("%016X", tid) + "）" + label + " → 不直接运行");
            handle3dsNonBaseEntry(kindFile, tid, label, RomStore.installedContentFor(this, label, src.length()),
                    () -> start3dsInstallFromFile(src, label, false),
                    () -> {
                        // 【1.0.10】同上面那条路径：跑成功才洗白
                        if (load3dsDirect(src, label)) {
                            RomStore.markRunnableTitle(this, tidFileRun);
                        }
                    });
            refreshRomText();
            return;
        }
        String[] items = new String[]{
                "安装并删除源文件（可省 " + mb(src.length()) + "，删了不可恢复）",
                "仅安装，保留源文件 · 推荐"
        };
        new AlertDialog.Builder(this)
                .setTitle("安装 " + label)
                .setItems(items, (dlg, which) -> {
                    if (which == 0) {
                        new AlertDialog.Builder(this)
                                .setTitle("确认删除源文件")
                                .setMessage("安装成功后会删除：\n" + label + "（" + mb(src.length()) + "）\n\n"
                                        + "删除后无法恢复，要重装只能重新下载。已装好的游戏不受影响。")
                                .setPositiveButton("安装并删除",
                                        (d, w) -> start3dsInstallFromFile(src, label, true))
                                .setNegativeButton("改成只安装",
                                        (d, w) -> start3dsInstallFromFile(src, label, false))
                                .setNeutralButton("取消", null)
                                .show();
                    } else {
                        start3dsInstallFromFile(src, label, false);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 【1.0.6】装前快照：content 目录下每个 .app 的 mtime。目录不存在返回空表。 */
    private static Map<String, Long> snapshotAppMtimes(File dir) {
        Map<String, Long> m = new HashMap<>();
        File[] kids = dir == null ? null : dir.listFiles();
        if (kids == null) return m;
        for (File k : kids) {
            if (k.isFile() && k.getName().endsWith(".app")) m.put(k.getName(), k.lastModified());
        }
        return m;
    }

    /** 【1.0.6】装后清理：删「装前就在、装后 mtime 没变」的 .app，返回删掉的个数。 */
    private static int pruneStaleApps(File dir, Map<String, Long> before) {
        if (dir == null || before == null || before.isEmpty()) return 0;
        File[] kids = dir.listFiles();
        if (kids == null) return 0;
        int n = 0;
        for (File k : kids) {
            if (!k.isFile() || !k.getName().endsWith(".app")) continue;
            Long was = before.get(k.getName());
            if (was == null) continue;                 // 本次新写的
            if (k.lastModified() != was) continue;     // 本次覆盖过
            if (k.delete()) n++;
        }
        return n;
    }

    /** 从磁盘上的 .cia 直接装成标题（这个文件本身就是内核要的真实路径，省掉一次缓存拷贝）。 */
    private void start3dsInstallFromFile(File src, String label, boolean deleteSource) {
        final android.widget.TextView msg = new android.widget.TextView(this);
        msg.setText("正在准备…");
        msg.setTextSize(13f);
        msg.setPadding(dp(16), dp(12), dp(16), dp(6));
        final android.widget.ProgressBar bar = new android.widget.ProgressBar(
                this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(dp(8), 0, dp(8), 0);
        box.addView(msg);
        box.addView(bar, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(6)));
        final android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle("安装到虚拟 SD 卡 · " + label)
                .setView(box)
                .setCancelable(false)
                .create();
        dialog.show();

        new Thread(() -> {
            final Emulator3DS.TitleInfo pre =
                    Emulator3DS.parseTitleInfo(Emulator3DS.installedContent(src.getAbsolutePath()));
            if (pre.contentPath == null || pre.contentPath.isEmpty()) {
                runOnUiThread(() -> {
                    try { dialog.dismiss(); } catch (Exception ignored) { }
                    new AlertDialog.Builder(this)
                            .setTitle("不能安装")
                            .setMessage("这个文件解析不出标题（不是可安装的 .cia，或文件已损坏）。\n")
                            .setPositiveButton("改为按文件运行", (d2, w2) -> {
                                File ins = install3dsIfNeeded(src);
                                if (ins != null) load3dsDirect(ins, label);
                            })
                            .setNegativeButton("取消", null)
                            .show();
                });
                return;
            }
            // 【1.0.6】同 start3dsInstall：装前拍快照，装成功后清旧 content
            final File preContentDir = new File(pre.contentPath).getParentFile();
            final Map<String, Long> preAppMtimes = snapshotAppMtimes(preContentDir);
            runOnUiThread(() -> msg.setText("正在写入虚拟 SD 卡（装成标题）…"));
            final long tFile = System.currentTimeMillis();
            final int st = Emulator3DS.installCia(src.getAbsolutePath(), (done, totalBytes) -> {
                if (totalBytes <= 0) return;
                final int p = (int) (done * 1000 / totalBytes);
                runOnUiThread(() -> bar.setProgress(p));
            });
            // 【1.0.6】装完必须再查一次（补上 start3dsInstall 的同一处 P0）：装前解析时 tmd
            // 还没落盘，content ID 只能取到 0，路径永远是 00000000.app；content ID 非 0 的
            // CIA 在这条路线上同样会「进度条跑完却报失败」。以盘上事实为准。
            final Emulator3DS.TitleInfo post = (st == 0)
                    ? Emulator3DS.parseTitleInfo(Emulator3DS.installedContent(src.getAbsolutePath()))
                    : null;
            final Emulator3DS.TitleInfo fin = (post != null && post.contentPath != null
                    && !post.contentPath.isEmpty()) ? post : pre;
            BootTrace.stage(this, "3ds-install(file) 返回 " + st + " 耗时 "
                    + (System.currentTimeMillis() - tFile) + "ms · "
                    + Emulator3DS.installStatusText(st) + " · 目标 " + fin.contentPath
                    + " · 落盘 " + new File(fin.contentPath).length() + "B");
            final boolean ok = (st == 0) && new File(fin.contentPath).isFile();
            // 更新包 / DLC 不是游戏本体：不记成"上次"，也不自动启动，装完回库重启游戏生效
            final boolean isBase = ((fin.titleId >>> 32) & 0xFFFFFFFFL) == 0x00040000L;
            String deletedNote = "";
            if (ok) {
                final File postDir = new File(fin.contentPath).getParentFile();
                if (postDir != null && preContentDir != null
                        && postDir.getAbsolutePath().equals(preContentDir.getAbsolutePath())) {
                    final int stale = pruneStaleApps(postDir, preAppMtimes);
                    if (stale > 0) {
                        BootTrace.stage(this, "旧 content 清理：删掉 " + stale + " 个未被本次写入的 .app");
                    }
                } else if (postDir != null) {
                    BootTrace.stage(this, "旧 content 清理跳过（目录不一致）：预判 " + preContentDir
                            + " 实际 " + postDir);
                }
                RomStore.saveSource(this, fin.titleId, src.getAbsolutePath(), src.length(), label);
                if (isBase) RomStore.saveTitleInstall(this, label, src.length(), fin.titleId, fin.contentPath);
                if (deleteSource) {
                    boolean gone = false;
                    try {
                        gone = src.delete();
                    } catch (Throwable t) {
                        CrashLog.note("3ds-del-source-file", t);
                    }
                    deletedNote = gone ? "\n\n源文件已删除。"
                            : "\n\n源文件删不掉（可能没有写权限），请手动删除。";
                }
            }
            final String note = deletedNote;
            final String srcNote = (ok && !deleteSource)
                    ? "\n源包 " + formatSize(src.length()) + " 没删，可在「设置 → 存储管理」删" : "";
            // 【1.0.9】同 start3dsInstall：Toast 两行封顶，补丁/DLC 用短尾
            final String dlcTail = note.contains("删不掉")
                    ? "｜源文件删不掉，请手动删"
                    : (!note.isEmpty() ? "｜源文件已删" : "｜源包没删，存储管理可删");
            runOnUiThread(() -> {
                try { dialog.dismiss(); } catch (Exception ignored) { }
                if (ok && isBase) {
                    Toast.makeText(this, "已装成标题，开始启动" + srcNote + note, Toast.LENGTH_LONG).show();
                    load3dsDirect(new File(fin.contentPath), label);
                } else if (ok) {
                    // 【1.0.9】同 start3dsInstall：不再甩 16 位 title id，改成包名 + 体积 + 生效方式（两行内）
                    Toast.makeText(this, "已装好补丁 / DLC：" + label + "（" + formatSize(src.length()) + "）"
                            + "\n从本体启动即生效" + dlcTail, Toast.LENGTH_LONG).show();
                    refreshLibrary(true);
                } else {
                    String text = Emulator3DS.installStatusText(st);
                    if (st == 0) text = "安装返回成功，但没找到装好的内容文件（可能被安全软件拦了）";
                    if (st != 0) {
                        String why = ciaInstallFailHint();
                        if (!why.isEmpty()) text = why.startsWith("安装中断") ? why : text + "\n\n" + why;
                    }
                    new AlertDialog.Builder(this)
                            .setTitle("安装失败")
                            .setMessage(text + "\n\n要按文件直接运行吗？")
                            .setPositiveButton("按文件运行", (d2, w2) -> {
                                File ins = install3dsIfNeeded(src);
                                if (ins != null) load3dsDirect(ins, label);
                            })
                            .setNegativeButton("取消", null)
                            .show();
                }
            });
        }, "3ds-install-file").start();
    }

    private interface CopyProgress {
        void onProgress(int percent);
    }

    private String copyError = "";

    /** 把 SAF Uri 的内容整个拷到 target；同大小已存在则直接复用。失败时 copyError 里带原因。 */
    private boolean copyUriToFile(Uri uri, File target, CopyProgress cb) {
        long want = -1;
        try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
            if (pfd != null) want = pfd.getStatSize();
        } catch (Exception ignored) {
        }
        if (target.exists() && want > 0 && target.length() == want) {
            cb.onProgress(100);
            return true;
        }
        try (java.io.InputStream in = getContentResolver().openInputStream(uri);
             java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
            if (in == null) {
                copyError = "打不开源文件（SAF 授权可能已失效，重新选一次 ROM）";
                return false;
            }
            byte[] buf = new byte[4 << 20];
            long written = 0;
            int n;
            int lastPct = -1;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                written += n;
                if (want > 0) {
                    int pct = (int) (written * 100 / want);
                    if (pct != lastPct) {
                        lastPct = pct;
                        cb.onProgress(pct);
                    }
                }
            }
            out.flush();
            try {
                out.getFD().sync();
            } catch (Exception ignored) {
            }
            if (target.length() <= 0) {
                copyError = "写出来是 0 字节，存储可能已满或不可写";
                return false;
            }
            if (want > 0 && target.length() != want) {
                copyError = String.format("大小不一致（源 %s / 目标 %s），拷贝被截断", mb(want), mb(target.length()));
                return false;
            }
            cb.onProgress(100);
            return true;
        } catch (java.io.IOException e) {
            copyError = e.getMessage() == null ? e.toString() : e.getMessage();
            // 半截文件留着会被下次「同大小复用」误判，直接删掉
            if (target.exists() && (want <= 0 || target.length() != want)) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
            return false;
        }
    }

    private static long freeBytes(File dir) {
        try {
            android.os.StatFs stat = new android.os.StatFs(dir.getAbsolutePath());
            return stat.getAvailableBytes();
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    private static String mb(long bytes) {
        if (bytes <= 0) return "0 MB";
        return String.format(java.util.Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0);
    }

    /**
     * 【0.1.153】自动即时存档的落点：跟着内核自己的 states 目录走
     * （`saves/<system>/<romId>/states/`），一款游戏一份，不占用工具面板的 8 个手动槽。
     */
    private File autoStateFile(CoreSource core) {
        if (core == null) return null;
        try {
            File dir = core.statesDir();
            if (dir == null) return null;
            // 【0.1.155】文件名带版本号：0.1.153/0.1.154 存下来的档全是「内核没启动时的死状态
            // （PC 停在入口、画面全黑）」，读回来只会把黑屏原样复现。换成 auto2.state 后
            // 旧档自动作废，不再污染新版本。
            // 【0.1.164】再加一道：文件名必须带 romKey。
            // states/ 是「一个存档目录下所有 NDS 游戏共用」的（saveDirPath 是全局静态），
            // 之前写死 auto2.state 等于全机型共用一个自动档：白2 卡死退出存的档，
            // 会被 FF3 的「继续进度」原样读进去（loadstate 复原白2 的内存和画面，
            // PC 直接跑到白2 的 0x02035DA0），表现为「换游戏了画面还是上一个游戏」。
            // 手动槽本来就是 `<romKey>.slotN.sta`，自动档这一条以前漏了。
            String key = core.romKey();
            if (key == null) key = "";
            if (key.isEmpty()) key = "rom";   // 与 ToolPanels 手动槽的兜底一致
            return new File(dir, "auto2." + key + ".state");
        } catch (Throwable t) {
            return null;
        }
    }

    /** 退出/切换时要不要自动存档 + 下次自动续玩（默认开，可在游戏里关掉）。 */
    private boolean autoResumeEnabled() {
        return getSharedPreferences("dp", MODE_PRIVATE).getBoolean("auto_resume", true);
    }

    /**
     * 阻塞式自动存档。3DS 单次 0.3~1s、NDS 更快，**不能在 UI 线程调**（切换 ROM 的载入线程除外）。
     * 成功判据不只是内核返回 true，还要文件真的落了盘且有内容。
     */
    private boolean saveAutoStateNow(CoreSource core) {
        File f = autoStateFile(core);
        if (f == null) return false;
        // 【0.1.164】内核已经卡死就不要再存：那一刻的档等于「卡死快照」，
        // 下次点「继续进度」会把卡死原样复现（而且存档还要抢被占住的 gNdsLock，必然超时）。
        // 这里统一挡掉，所有自动存档入口（切换 ROM / 关闭）都受益。
        // 注意保留旧档：更早那份往往还是能玩的，删掉只会让用户丢进度。
        if (kernelStalled()) {
            BootTrace.stage(this, "auto-save: 跳过（内核已卡死，存档会复现卡死）");
            return false;
        }
        boolean ok = false;
        try {
            ok = core.saveState(f.getAbsolutePath());
        } catch (Throwable t) {
            CrashLog.note("auto-save", t);
        }
        if (ok && f.isFile() && f.length() > 0) {
            stampAutoState(f);
            BootTrace.stage(this, "auto-save: 写入 " + f.getName() + " " + f.length() + "B");
            return true;
        }
        if (f.isFile() && f.length() == 0) f.delete();
        return false;
    }

    /**
     * 【0.1.165】自动档的「身份证」。
     *
     * 0.1.164 把文件名改成 `auto2.<romKey>.state` 之后，日志里仍能看到某个游戏读到
     * 另一个游戏的档（比如 FF3 读到 512KB 存档的 19744142 字节档）。可见只靠 romKey
     * 拼文件名不够稳——一旦 romKey 因为任何原因变成空串，几款游戏就会落到同一个文件上。
     *
     * 所以在存档旁边写一份 `<档>.who`，内容是 ROM 显示名（attach 时拿到的文件名）。
     * 载入前必须比对：名字对不上或没有身份证，就当作「没有可继续的进度」。
     * 自动档本来就是可丢弃的临时快照（真正的存档在 .sav 里），宁可这次不续，也不能串档。
     */
    private void stampAutoState(File f) {
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f.getPath() + ".who")) {
            out.write((romLabel == null ? "" : romLabel).getBytes("UTF-8"));
        } catch (Throwable t) {
            CrashLog.note("auto-save-who", t);
        }
    }

    /** 身份证是否对得上当前 ROM；对不上返回 false（调用方按「没有进度」处理）。 */
    private boolean autoStateBelongsToRom(File f) {
        File who = new File(f.getPath() + ".who");
        if (!who.isFile() || who.length() <= 0) return false;
        try {
            byte[] buf = new byte[(int) Math.min(who.length(), 512)];
            try (java.io.FileInputStream in = new java.io.FileInputStream(who)) {
                int n = in.read(buf);
                String tag = new String(buf, 0, Math.max(n, 0), "UTF-8").trim();
                return !tag.isEmpty() && tag.equals(romLabel == null ? "" : romLabel);
            }
        } catch (Throwable t) {
            CrashLog.note("auto-save-who-read", t);
            return false;
        }
    }

    /** 切换 ROM / 重载前用：先存自动档，再彻底释放旧内核（顺序不能反，释放后就没法序列化了）。 */
    private void releaseEmulatorSaving() {
        CoreSource core = emulator;
        if (core != null && romLoaded && autoResumeEnabled()) {
            try {
                // 【0.1.250-e2】先急停再存档（同 ✕ 退出），否则存档期间会冻住一帧。
                if (server != null) server.markCoreReleasing();   // 【1.0.8】这一拍不算慢帧
                core.holdFrames(true);
                if (saveAutoStateNow(core)) {
                    BootTrace.stage(this, "auto-save: 切换前已保存进度");
                }
            } catch (Throwable e) {
                CrashLog.note("auto-save-switch", e);
            }
        }
        releaseEmulator();
    }

    /**
     * 【0.1.156】载入成功后不再「自动读档」，改成让用户二选一：
     *   继续上次进度 —— 读 auto2.state；从新游戏开始 —— 忽略它（文件留着，不删）。
     * 之前自动读档有个坑：如果上一次退出时画面已经卡住，那份档本身就是「卡死瞬间」，
     * 读回来等于把卡死原样复现，用户看到的就是「重启也没用」。
     */
    private void askResumeOrColdStart(final CoreSource core, final Runnable next) {
        if (core == null) { next.run(); return; }
        // 【0.1.164】顺手清掉 0.1.163 及以前那份全局共用的 auto2.state（不分游戏，
        // 留在盘上只会白白占十几 MB，还有被后人误读的风险）。
        try {
            File dir = core.statesDir();
            if (dir != null) {
                File legacy = new File(dir, "auto2.state");
                if (legacy.isFile()) {
                    long n = legacy.length();
                    if (legacy.delete()) BootTrace.stage(this, "auto-save: 已清理遗留 auto2.state " + n + "B");
                }
            }
        } catch (Throwable t) {
            CrashLog.note("auto-save-legacy", t);
        }
        final File f = autoStateFile(core);
        if (!autoResumeEnabled() || f == null || !f.isFile() || f.length() <= 0) { next.run(); return; }
        // 【0.1.165】身份证不符就不问「继续」——这是防串档的最后一道闸。
        if (!autoStateBelongsToRom(f)) {
            if (f.isFile()) {
                BootTrace.stage(this, "auto-resume: 存档身份证不符，忽略 " + f.getName());
            }
            next.run();
            return;
        }
        BootTrace.stage(this, "auto-resume: 候选 " + f.getName() + " " + f.length() + "B");
        // 【0.1.265】自动档降级后的机器重载：直接接上次进度，不再弹框
        if (autoContinueQuiet) {
            autoContinueQuiet = false;
            BootTrace.stage(this, "auto-resume: 自动档重载，直接接上次进度");
            doAutoResume(core, f, next);
            return;
        }
        handler.post(() -> {
            if (isFinishing() || isDestroyed() || emulator != core) { next.run(); return; }
            new AlertDialog.Builder(this)
                    .setTitle("继续游戏")
                    .setMessage("检测到上次退出游戏时保存的进度。\n\n"
                            + "「继续上次进度」：直接从上次退出处接着玩。\n"
                            + "「从新游戏开始」：忽略这份进度，从游戏开头进入（存档文件保留，不会被删除）。\n"
                            + "「取消」：不进入游戏，退回主页（已载入的内核会被释放，存档保留）。")
                    .setPositiveButton("继续上次进度", (d, w) -> doAutoResume(core, f, next))
                    .setNegativeButton("从新游戏开始", (d, w) -> {
                        BootTrace.stage(MainActivity.this, "auto-resume: 用户选择从新游戏开始");
                        next.run();
                    })
                    // 【0.1.250-e3】必须留出口：这个框不可取消（setCancelable(false)），
                    // 之前只有两个按钮，误点就只能硬进游戏。取消＝放弃本次进入，
                    // 把已载入的内核放掉退回主页，存档文件保留。
                    .setNeutralButton("取消", (d, w) -> {
                        BootTrace.stage(MainActivity.this, "auto-resume: 用户取消进入（释放内核回主页）");
                        viewOpened = false;
                        releaseEmulator();
                        refreshRomText();
                        Toast.makeText(MainActivity.this, "已取消，未进入游戏（进度仍保留）",
                                Toast.LENGTH_SHORT).show();
                    })
                    .setCancelable(false)
                    .show();
        });
    }

    /** 用户选了「继续上次进度」才真的读档；读完（成功或失败）再进游戏画面。 */
    private void doAutoResume(final CoreSource core, final File f, final Runnable next) {
        Toast.makeText(this, "正在读取上次进度…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            boolean ok = false;
            try {
                ok = core.loadState(f.getAbsolutePath());
            } catch (Throwable t) {
                CrashLog.note("auto-resume", t);
            }
            final boolean resumed = ok;
            // 【0.1.155】续档后自检：档里的内核状态若本身就是「没在跑」，等于把黑屏读回来，
            // 这种情况记一条明确日志（用户可见的仍是黑屏，但日志能一眼看出是旧档污染）。
            boolean run = true;
            if (core instanceof EmulatorCore) run = ((EmulatorCore) core).isKernelRunning();
            final boolean alive = run;
            BootTrace.stage(MainActivity.this, "auto-resume: " + (resumed ? "已从上次退出处继续" : "读档失败，按冷启动")
                    + (resumed ? (alive ? "（内核在跑）" : "（警告：内核未启动，此档无效）") : ""));
            handler.post(() -> {
                Toast.makeText(MainActivity.this,
                        resumed && alive ? "已从上次退出处继续游戏"
                                : "上次进度读取失败，已从游戏开头开始",
                        Toast.LENGTH_SHORT).show();
                next.run();
            });
        }, "dp-auto-resume").start();
    }

    /**
     * 【0.1.156】内核跑帧线程是否已经卡住：emu-clock 每帧都会刷新 lastTickAt，
     * 超过 3 秒不刷新就说明某一次 stepFrame 没返回（游戏里那种 halt 不到的死循环）。
     * 这种状态下任何「再载入 / 存档 / 释放」都会去抢 native 的 gNdsLock，UI 会一起冻住，
     * 所以必须先判出来，别再往里塞新动作。
     */
    private boolean kernelStalled() {
        if (!romLoaded || server == null) return false;
        long last = server.lastTickAt();
        if (last <= 0) return false;
        return SystemClock.elapsedRealtime() - last > 3000L;
    }

    /**
     * 【0.1.153】点 ✕ / 「关闭游戏」的正式流程：先自动存档，再彻底中断内核。
     * 存不上（个别游戏内核不支持序列化）才弹确认框，让用户自己决定要不要放弃这次进度。
     */
    private void closeWithAutoSave() {
        final CoreSource core = emulator;
        if (!romLoaded || core == null) {
            releaseEmulator();
            refreshRomText();
            return;
        }
        if (!autoResumeEnabled()) {
            releaseEmulator();
            refreshRomText();
            return;
        }
        // 【0.1.156】内核已经卡死：存档会去抢被占住的 gNdsLock（必然超时），
        // 画面也定格在最后一帧。直接走「无响应」流程，别让用户以为还能继续玩。
        if (kernelStalled()) {
            askCloseStuck();
            return;
        }
        final File f = autoStateFile(core);
        if (f == null) {
            askCloseWithoutSave();
            return;
        }
        Toast.makeText(this, "正在保存游戏进度…", Toast.LENGTH_SHORT).show();
        // 【0.1.250-e2】先急停再存档：存档要拿内核锁，之前帧线程还在跑，
        // 一帧就被冻住 ~800ms（就是「824ms 单帧」），而且人已经回到主页、游戏还在后台推进。
        // 停帧后存档立刻拿到锁，画面定格、声音停，后台不再空转。
        // 【1.0.8】停帧/存档这一拍不是卡顿：emu-clock 正卡在 holdFrames 里等的这次 step
        // 会返回 1.7–2.2 秒，以前会被记成 emu-slow 现场。先打招呼，让它别报。
        if (server != null) server.markCoreReleasing();
        core.holdFrames(true);
        new Thread(() -> {
            boolean ok = false;
            try {
                ok = core.saveState(f.getAbsolutePath());
            } catch (Throwable t) {
                CrashLog.note("auto-save-close", t);
            }
            if (ok && !(f.isFile() && f.length() > 0)) ok = false;
            if (!ok && f.isFile() && f.length() == 0) f.delete();
            if (ok) stampAutoState(f);   // 【0.1.165】写身份证
            final boolean saved = ok;
            BootTrace.stage(this, "auto-save(关闭): " + (saved
                    ? ("已保存到 " + f.getName() + " " + f.length() + "B")
                    : "失败，转确认框"));
            handler.post(() -> {
                if (saved) {
                    Toast.makeText(this, "进度已保存，下次进入可选择从此处继续", Toast.LENGTH_SHORT).show();
                    releaseEmulator();
                    refreshRomText();
                } else {
                    askCloseWithoutSave();
                }
            });
        }, "dp-autosave-close").start();
    }

    /**
     * 【0.1.156】内核卡死时的关闭流程。
     * 此时跑帧线程还停在 RunFrame() 里没出来，native 的释放/存档都可能抢不到锁；
     * 我们把「放弃卡死内核」这件事做成一条明确提示，避免出现「✕ 按了没反应、声音一直嗡嗡」的观感。
     */
    private void askCloseStuck() {
        if (isFinishing() || isDestroyed()) {
            releaseEmulator();
            refreshRomText();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("游戏已无响应")
                .setMessage("模拟内核已停止响应（画面停在最后一帧，声音可能重复）。\n\n"
                        + "本次进度无法保存。关闭游戏后，请从最近任务中彻底结束本应用再重新打开，"
                        + "否则内核仍然处于卡死状态，载入任何游戏都会失败。")
                .setPositiveButton("关闭游戏", (d, w) -> {
                    BootTrace.stage(this, "close: 内核卡死，用户选择关闭（放弃进度）");
                    releaseEmulator();
                    refreshRomText();
                })
                .setNegativeButton("继续等待", null)
                .setCancelable(false)
                .show();
    }

    /** 内核卡死时想切 ROM 的提示：只能重启应用，不能硬来。 */
    private void warnNeedRestart() {
        handler.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            new AlertDialog.Builder(this)
                    .setTitle("需要重新启动应用")
                    .setMessage("上一个游戏的内核线程已经卡死，此时载入新的游戏会一起卡住。\n\n"
                            + "请从最近任务中彻底结束本应用，再重新打开。")
                    .setPositiveButton("确定", null)
                    .show();
        });
    }

    /** 未能自动存档时的确认框：文案按「官方提示」口径写，不带口语。 */
    private void askCloseWithoutSave() {
        if (isFinishing() || isDestroyed()) {
            releaseEmulator();
            refreshRomText();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("退出游戏")
                .setMessage("当前游戏进度未能自动保存。\n\n"
                        + "退出后，本次未保存的游戏进度将无法恢复。如需保留进度，请先取消，"
                        + "在游戏内通过「工具 → 即时存档」手动保存。")
                .setPositiveButton("确定", (d, w) -> {
                    releaseEmulator();
                    refreshRomText();
                })
                .setNegativeButton("取消", (d, w) -> openEmulator())
                .setCancelable(false)
                .show();
    }

    private void releaseEmulator() {
        romLoaded = false;
        // 【0.1.89】顺序必须是「先断消费者、再放原生对象」。
        // 旧写法是先 emulator.release()、后 attachEmulator(null)：中间那个窗口里
        // 推流线程和游戏画面仍然持有旧内核的引用，拿到的是已经释放的 native 指针。
        audio.stop();                       // 内部会 join 音频线程（不再只置标志）
        if (server != null) {
            // 【1.0.8】先打招呼再拆：这一拍 stepFrame 会被打断，不该记成 emu-slow
            server.markCoreReleasing();
            server.attachEmulator(null);
        }
        EmulatorCoreHolder.set(null);
        StickTuning.reset();
        CoreSource old = emulator;
        emulator = null;
        if (old != null) {
            try {
                old.release();
            } catch (Throwable e) {
                CrashLog.note("release-core", e);
            }
        }
        // 【0.1.278】内置小游戏撤除：退出游戏后不再把上屏帧源还原成小游戏，
        // 无 ROM 时副屏统一看到 test 桩 / 欢迎页。
    }

    /**
     * 游戏界面里的「重载 ROM / 关闭游戏 / 重启游戏」都会带 extra 回到这里。
     * 重载走和主页「重载 ROM」同一套流程，不额外发明拆内核顺序。
     */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration cfg) {
        super.onConfigurationChanged(cfg);
        // 【0.1.328】manifest 里声明了 configChanges（orientation|screenSize），
        // 分辨率/密度/窗口尺寸变化不会重建 Activity，布局参数得自己重算一遍，
        // 否则外接显示器、分屏、改显示大小之后内容限宽会停在旧值。
        applyContentLayoutWidth();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null) return;
        if (intent.getBooleanExtra("dp_close_core", false)) {
            intent.removeExtra("dp_close_core");
            // 【0.1.153】✕ / 关闭游戏：先自动存档再彻底中断；存不上才弹确认框
            closeWithAutoSave();
            return;
        }
        if (intent.getBooleanExtra("dp_reload_rom", false)
                || intent.getBooleanExtra("dp_restart_rom", false)) {
            intent.removeExtra("dp_reload_rom");
            intent.removeExtra("dp_restart_rom");
            // 【0.1.265】NDS 自动档降级后的机器重载：别把「继续游戏」再弹一遍
            autoContinueQuiet = intent.getBooleanExtra("dp_auto_continue", false);
            intent.removeExtra("dp_auto_continue");
            // attach() 里只自动进一次游戏画面；重载后要允许它再进一次
            viewOpened = false;
            releaseEmulatorSaving();
            romLoaded = false;
            reloadCurrent();
        }
    }

    private String displayName(Uri uri) {
        String name = uri.getLastPathSegment();
        return name == null ? "rom.nds" : name;
    }

    private void refreshRomText() {
        // 【0.1.327】修重名：romLabel 与 RomStore.romName 经常是同一个文件名，
        // 以前无条件拼成「当前 ROM：X（X）」看着像 bug。相同就只保留一份。
        if (romLoaded) {
            String stored = RomStore.romName(this);
            romText.setText(stored == null || stored.equals(romLabel)
                    ? "当前 ROM：" + romLabel
                    : "当前 ROM：" + romLabel + "（" + stored + "）");
        } else {
            romText.setText("当前 ROM：未载入");
        }
        if (homeRom != null) {
            String last = romLoaded ? "" : lastRomLabel();
            homeRom.setText(romLoaded ? romLabel
                    : (last.isEmpty() ? "未载入 · 选了 ROM 就能开始"
                    : "上次：" + shortName(last, 22) + " · 点「继续」直接载入"));
        }
        if (homeTopLabel != null && romLoaded) {
            homeTopLabel.setText("主屏 · " + kernelLabel);
        }
        updateStartBtn();
    }

    // ---- 状态刷新 ----

    private final Runnable updateLoop = new Runnable() {
        @Override
        public void run() {
            if (server == null) {
                // 启动阶段就失败时不要再刷出新的空指针，屏幕上留错误文字就够了
                handler.postDelayed(this, 500);
                return;
            }
            String ip = localIp();
            long touch = server.lastTouchTime();
            String touchText = touch == 0 ? "副屏触摸：尚未收到"
                    : String.format("副屏触摸：x=%.3f y=%.3f（%.1f 秒前）",
                    server.lastTouchX(), server.lastTouchY(), (System.currentTimeMillis() - touch) / 1000f);

            String url = remoteUrl(ip);
            if (!url.equals(qrFor)) {
                qrFor = url;
                Bitmap qr = makeQr(url);
                if (qr != null) qrView.setImageBitmap(qr);
            }

            status.setText((romLoaded ? "内核：" + kernelLabel + "\n" : "内核：测试图案（未载入 ROM）\n")
                    + "副屏打开浏览器访问：\n" + remoteUrl(ip) + "\n\n"
                    + "已编码帧：" + server.frameCount() + "\n"
                    + "在线副屏：" + server.clientCount() + "\n"
                    + touchText + "\n"
                    + keyBrief + "\n"
                    + "音频：主机输出 48kHz 立体声（副屏静音）\n"
                    // 【0.1.202】副屏自己量的硬件底子：核数/内存/显卡/基准分
                    + "副屏硬件：" + (server.probeSummary().isEmpty()
                    ? "未上报（副屏打开 4 秒后自动上报）"
                    : server.probeSummary() + "（" + (server.probeAgeMs() / 1000) + " 秒前）"));

            // 设置页开着时顺带刷新在线设备数（不重画二维码，靠 qrFor 去重）
            if (pageSettings != null
                    && pageSettings.getVisibility() == android.view.View.VISIBLE) {
                refreshStreamInfo();
            }

            handler.postDelayed(this, 500);
        }
    };

    /** 主机页二维码：副屏用相机/微信扫一下就进，不用手输 IP。 */
    private Bitmap makeQr(String text) {
        try {
            com.google.zxing.qrcode.QRCodeWriter writer = new com.google.zxing.qrcode.QRCodeWriter();
            com.google.zxing.common.BitMatrix matrix = writer.encode(text,
                    com.google.zxing.BarcodeFormat.QR_CODE, 360, 360);
            int w = matrix.getWidth();
            int h = matrix.getHeight();
            int[] pixels = new int[w * h];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    pixels[y * w + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
                }
            }
            return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.RGB_565);
        } catch (Throwable t) {
            return null;
        }
    }

    private String localIp() {
        // 0.1.135+lib16：优先 USB 网络共享网卡（rndis/usb）——有线这条路画质最好，
        // 地址也就是接上数据线后电脑能直接打开的那个。没有线再退回 WiFi。
        String usb = usbIp();
        if (!usb.isEmpty()) return usb;
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && addr.isSiteLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "设备IP";
    }

    /** USB 网络共享网卡的 IPv4（没有则空串）：手机开共享后电脑侧就是这个网段里的地址。 */
    private String usbIp() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = (nif.getName() + " " + nif.getDisplayName()).toLowerCase();
                boolean usbLike = name.contains("rndis") || name.contains("usb")
                        || name.contains("ncm") || name.contains("rmnet_usb");
                if (!usbLike) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && addr.isSiteLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    // ---- 0.1.73 副屏独立布局：主机端管理 ----

    private void cycleRemoteSid() {
        RemoteProfile p = RemoteProfile.get();
        p.setFromHost(() -> {
            if (RemoteProfile.SID_TOP.equals(p.sid)) p.sid = RemoteProfile.SID_BOTTOM;
            else if (RemoteProfile.SID_BOTTOM.equals(p.sid)) p.sid = RemoteProfile.SID_BOTH;
            else p.sid = RemoteProfile.SID_TOP;
        });
        refreshRemotePanel();
    }

    private void cycleRemoteLayout() {
        RemoteProfile p = RemoteProfile.get();
        p.setFromHost(() -> {
            p.layout = p.layout == DisplayProfile.MODE_C_BOTTOM
                    ? DisplayProfile.MODE_A : p.layout + 1;
        });
        refreshRemotePanel();
    }

    private void toggleRemoteMain() {
        RemoteProfile p = RemoteProfile.get();
        p.setFromHost(() -> {
            p.mainBottom = !p.mainBottom;
            p.layout = DisplayProfile.MODE_B;
        });
        refreshRemotePanel();
    }

    private void toggleRemoteKeys() {
        RemoteProfile p = RemoteProfile.get();
        p.setFromHost(() -> p.keysVisible = !p.keysVisible);
        refreshRemotePanel();
    }

    private void refreshRemotePanel() {
        RemoteProfile p = RemoteProfile.get();
        if (remoteSidBtn != null) remoteSidBtn.setText("副屏投送："
                + (RemoteProfile.SID_TOP.equals(p.sid) ? "上屏"
                : (RemoteProfile.SID_BOTTOM.equals(p.sid) ? "下屏" : "双屏同投")));
        if (remoteLayoutBtn != null) remoteLayoutBtn.setText("副屏模式："
                + DisplayProfile.name(p.layout));
        if (remoteMainBtn != null) remoteMainBtn.setText(p.mainBottom
                ? "副屏主屏：下" : "副屏主屏：上");
        if (remoteKeysBtn != null) remoteKeysBtn.setText(p.keysVisible
                ? "副屏按键：显示" : "副屏按键：隐藏");
        if (remotePreview != null) remotePreview.invalidate();
    }

    // ---- 0.1.74/0.1.75 输入分工 + 竖持接口预留 ----

    private void toggleLocalTouch() {
        InputPolicy p = InputPolicy.get();
        p.localTouch = !p.localTouch;
        p.save();
        refreshInputPanel();
    }

    private void toggleRemoteTouch() {
        InputPolicy p = InputPolicy.get();
        p.remoteTouch = !p.remoteTouch;
        p.save();
        refreshInputPanel();
    }

    private void cycleDedupe() {
        InputPolicy p = InputPolicy.get();
        p.dedupeMs = p.dedupeMs == 0 ? 60 : (p.dedupeMs == 60 ? 120 : 0);
        p.save();
        refreshInputPanel();
    }

    private void togglePortraitSlot() {
        InputPolicy p = InputPolicy.get();
        p.portraitSlotReserved = !p.portraitSlotReserved;
        p.save();
        if (spec != null) {
            DisplayProfile dp = spec.profile();
            dp.portraitSlot = p.portraitSlotReserved;
            dp.save(this);
        }
        refreshInputPanel();
    }

    private void refreshInputPanel() {
        InputPolicy p = InputPolicy.get();
        if (inputLocalBtn != null) inputLocalBtn.setText("本机触摸：" + (p.localTouch ? "开" : "关"));
        if (inputRemoteBtn != null) inputRemoteBtn.setText("副机接管下屏：" + (p.remoteTouch ? "开" : "关"));
        if (inputDedupeBtn != null) inputDedupeBtn.setText("重复点击去重：" + p.dedupeMs + "ms");
        if (portraitSlotBtn != null) portraitSlotBtn.setText("竖持接口：" + (p.portraitSlotReserved ? "预留" : "关"));
    }

    /** 主机端副屏缩略预览：按 RemoteProfile 的矩形画设备框与两块屏。 */
    private static class RemotePreviewView extends View {
        private final Paint frame = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint topPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint botPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

        RemotePreviewView(android.content.Context c) {
            super(c);
            frame.setStyle(Paint.Style.STROKE);
            frame.setColor(Color.rgb(90, 110, 130));
            frame.setStrokeWidth(2);
            topPaint.setColor(Color.rgb(70, 140, 220));
            botPaint.setColor(Color.rgb(220, 150, 70));
            text.setColor(Color.WHITE);
            text.setTextSize(18);
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            c.drawColor(Color.rgb(16, 20, 26));
            RectF device = new RectF(4, 4, w - 4, h - 4);
            c.drawRect(device, frame);
            RemoteProfile p = RemoteProfile.get();
            float sx = device.width() / p.devW;
            float sy = device.height() / p.devH;
            drawBox(c, device.left, device.top, sx, sy, p.boxForView(DisplayProfile.TOP), topPaint, "上");
            drawBox(c, device.left, device.top, sx, sy, p.boxForView(DisplayProfile.BOTTOM), botPaint, "下");
        }

        private void drawBox(Canvas c, float ox, float oy, float sx, float sy,
                             RemoteProfile.Rect b, Paint paint, String label) {
            if (b == null || !b.show()) return;
            RectF r = new RectF(ox + b.x * sx, oy + b.y * sy,
                    ox + (b.x + b.w) * sx, oy + (b.y + b.h) * sy);
            c.drawRect(r, paint);
            c.drawText(label, r.left + 6, Math.min(r.bottom - 4, r.top + 20), text);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        uiForeground = true;
        MjpegServer.setUiForeground(true);
        refreshRemotePanel();
        refreshInputPanel();
        // 从游戏画面退回来时，预览应该立刻换成刚玩过的画面
        loadLastPreview();
        // 从「所有文件访问」设置页回来：库页开着就重扫一次，把新目录吃进来
        if (pageLibrary != null && pageLibrary.getVisibility() == android.view.View.VISIBLE) {
            permAsked = false;
            refreshLibrary();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        uiForeground = false;
        MjpegServer.setUiForeground(false);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(updateLoop);
        if (server != null) server.stop();
        WebRtcBridge.closeAll();
        audio.stop();
        releaseEmulator();
        // 【0.1.319】界面没了就别再对外接遥控请求，省得远端以为主机还在
        HostCommand.setHook(null);
        super.onDestroy();
    }
}
