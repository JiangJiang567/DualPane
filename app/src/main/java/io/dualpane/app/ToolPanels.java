package io.dualpane.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 0.1.114：模拟器页的「工具」三件套 —— 金手指 / 内存修改 / 即时存档。
 *
 * 都是纯代码布局的对话框：项目里没有 XML 布局的传统，模拟器页的所有面板也都是这样搭的。
 * 内核差异（ARDS vs Gateway、NDS/3DS 地址空间）只在文案与默认值上，逻辑完全共用 CoreSource。
 */
final class ToolPanels {

    /** 即时存档槽数。3DS 单份状态 10~30MB，别开太多。 */
    private static final int STATE_SLOTS = 4;

    private ToolPanels() {
    }

    private static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics()));
    }

    private static TextView title(Context c, String text) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(13f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(c, 10), 0, dp(c, 4));
        return t;
    }

    private static TextView body(Context c, String text, boolean mono) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(12f);
        if (mono) t.setTypeface(Typeface.MONOSPACE);
        t.setPadding(0, dp(c, 2), 0, dp(c, 6));
        return t;
    }

    private static EditText input(Context c, String hint, String value, int type) {
        EditText e = new EditText(c);
        e.setHint(hint);
        e.setText(value);
        e.setTextSize(13f);
        e.setTypeface(Typeface.MONOSPACE);
        e.setInputType(type);
        e.setSingleLine(true);
        return e;
    }

    private static ScrollView scrollWrap(Context c, View content) {
        ScrollView sv = new ScrollView(c);
        LinearLayout pad = new LinearLayout(c);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.setPadding(dp(c, 18), dp(c, 6), dp(c, 18), dp(c, 6));
        pad.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sv.addView(pad, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    // ========================================================================
    // 金手指
    // ========================================================================

    static void showCheats(Activity a, CoreSource core) {
        final boolean is3ds = core instanceof Emulator3DS;
        final String plat = RetroTools.platOf(core);
        final boolean retro = plat != null;
        final List<CheatEntry> list = core.loadCheats();
        final AlertDialog[] holder = new AlertDialog[1];

        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        // 横屏对话框内容区只有 ~590px：原来「码型说明 3 行大字 + 独立说明行 + 两个整宽按钮」
        // 会把条目列表挤得只剩一条露头（第二条被「关闭」压住，真机实测）。这里压成
        // 11 号说明（最多 3 行）+ 目录与操作提示合一行 + 按钮并成一行小按钮，列表优先占位。
        TextView hintTv = body(a, retro
                ? RetroTools.hint(plat)
                : is3ds
                ? "放文件：cheats/3ds/〈游戏ID 16 位〉.txt —— Gateway 格式，[名字] 一行标题，下面每行 8+8。"
                : "放文件：cheats/nds/〈ROM 名〉.txt 或 usrcheat.dat —— AR 码，每行 8+8 十六进制。", false);
        hintTv.setTextSize(11f);
        hintTv.setMaxLines(3);
        hintTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        box.addView(hintTv);
        // 【0.1.267】把「该往哪儿放」直接写在面板上：找不到目录是这套功能唯一的学习成本
        TextView dirText = body(a, "目录：" + CheatImporter.dirHint(retro ? plat : (is3ds ? "3ds" : "nds"))
                + "\n点一行勾选/取消（立刻生效）；长按看代码或删除。", true);
        dirText.setTextSize(10f);
        dirText.setTextColor(Color.parseColor("#8FA0B4"));
        box.addView(dirText);

        final LinearLayout rows = new LinearLayout(a);
        rows.setOrientation(LinearLayout.VERTICAL);
        box.addView(rows);

        // 重建列表：勾选状态直接改 list 并下发，不点"保存"也不会丢
        final Runnable[] rebuild = new Runnable[1];
        rebuild[0] = () -> {
            rows.removeAllViews();
            if (list.isEmpty()) {
                rows.addView(body(a, "还没有金手指。往上面的目录放一份文件，或点「新增」粘贴代码。", false));
                return;
            }
            // 【0.1.267】按来源分组：同一份文件里的条目排在一起，用户才能对上「我放的那份」
            java.util.LinkedHashSet<String> sources = new java.util.LinkedHashSet<>();
            for (CheatEntry e : list) sources.add(e.source == null ? "" : e.source);
            for (String src : sources) {
                String head = src.isEmpty() ? "我手动加的" : ("来自 " + src);
                int n = 0;
                for (CheatEntry e : list) {
                    if (src.isEmpty() ? e.source == null : src.equals(e.source)) n++;
                }
                TextView groupTitle = title(a, head + "（" + n + " 条）");
                groupTitle.setTextColor(Color.parseColor("#C8D2DC"));
                rows.addView(groupTitle);
                for (int i = 0; i < list.size(); i++) {
                    final CheatEntry e = list.get(i);
                    boolean inGroup = src.isEmpty() ? e.source == null : src.equals(e.source);
                    if (!inGroup) continue;
                    TextView row = body(a, (e.enabled ? "✓ " : "✗ ") + e.name
                            + "（" + e.lineCount() + " 行）", false);
                    row.setTextSize(12f);
                    row.setTextColor(e.enabled ? Color.parseColor("#9CFFC4")
                            : Color.parseColor("#9AA6B2"));
                    row.setPadding(dp(a, 6), dp(a, 5), dp(a, 6), dp(a, 5));
                    row.setOnClickListener(v -> {
                        e.enabled = !e.enabled;
                        core.applyCheats(list);
                        rebuild[0].run();
                    });
                    row.setOnLongClickListener(v -> {
                        showCheatDetail(a, core, list, e, rebuild[0]);
                        return true;
                    });
                    rows.addView(row);
                }
            }
        };
        rebuild[0].run();

        // 【0.1.267】手动重扫：用户刚把文件推进去又不想退出游戏时用
        // 两个按钮并成一行 30dp 小按钮：原来各占一整行，把列表压得只剩一条露头。
        LinearLayout tools = new LinearLayout(a);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        Button rescan = smallButton(a, "重扫目录");
        rescan.setOnClickListener(v -> {
            int added = core.importCheats();
            list.clear();
            list.addAll(core.loadCheats());
            rebuild[0].run();
            dirText.setText("目录：" + CheatImporter.dirHint(retro ? plat : (is3ds ? "3ds" : "nds"))
                    + "\n点一行勾选/取消（立刻生效）；长按看代码或删除。");
            Toast.makeText(a, added > 0 ? ("新导入 " + added + " 条") : "目录里没有新条目",
                    Toast.LENGTH_SHORT).show();
        });
        tools.addView(rescan, weight1());
        box.addView(tools);

        Button add = smallButton(a, "新增");
        add.setOnClickListener(v -> {
            LinearLayout form = new LinearLayout(a);
            form.setOrientation(LinearLayout.VERTICAL);
            form.setPadding(dp(a, 18), dp(a, 6), dp(a, 18), dp(a, 6));
            EditText name = input(a, "名称（可随便写）", "", InputType.TYPE_CLASS_TEXT);
            EditText code = input(a, "代码，一行一条，如\n" + (retro
                            ? RetroTools.sampleCode(plat)
                            : (is3ds ? "D3000000 30000000" : "02000000 00000063")), "",
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            code.setSingleLine(false);
            code.setMinLines(4);
            form.addView(title(a, "名称"));
            form.addView(name);
            form.addView(title(a, "代码"));
            form.addView(code);
            new AlertDialog.Builder(a)
                    .setTitle("新增金手指")
                    .setView(form)
                    .setPositiveButton("确定", (d, w) -> {
                        CheatEntry e = new CheatEntry(name.getText().toString().trim(),
                                code.getText().toString().trim(), true);
                        if (e.lineCount() == 0) {
                            Toast.makeText(a, "代码是空的", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if (e.name.isEmpty()) e.name = "金手指 " + (list.size() + 1);
                        list.add(e);
                        core.applyCheats(list);
                        rebuild[0].run();
                    })
                    .setNegativeButton("取消", null)
                    .show();
        });
        tools.addView(add, weight1());

        holder[0] = new AlertDialog.Builder(a)
                .setTitle("金手指（" + (retro ? RetroTools.platLabel(plat) : (is3ds ? "3DS" : "NDS")) + "）")
                .setView(scrollWrap(a, box))
                .setPositiveButton("关闭", null)
                .create();
        holder[0].show();
    }

    /**
     * 【0.1.267】长按一条金手指：看完整代码，或删掉本机这条。
     * 文件来源的条目删了也只是「本机不再列出」，文件还在，重扫目录会再导进来（默认不勾）。
     */
    private static void showCheatDetail(Activity a, CoreSource core, List<CheatEntry> list,
                                        CheatEntry e, Runnable rebuild) {
        String code = e.code == null ? "" : e.code;
        String preview = code.length() > 800 ? code.substring(0, 800) + "\n…" : code;
        String msg = (e.source == null ? "来源：手动添加" : "来源：" + e.source) + "\n\n" + preview;
        new AlertDialog.Builder(a)
                .setTitle(e.name)
                .setMessage(msg)
                .setPositiveButton("删除这条", (d, w) -> {
                    list.remove(e);
                    core.applyCheats(list);
                    rebuild.run();
                    Toast.makeText(a, e.source == null ? "已删除"
                            : "已删除（文件还在，重扫目录会再列出来）", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /**
     * 0.1.115：CE 风格的内存扫描面板。
     *
     * 流程与 CE 一致：
     *   1) 填「当前值」→ 首次扫描（全内存找等于它的地址）；
     *   2) 回游戏让数值变化 → 再扫（填新值，只在候选里留等于新值的）；
     *   3) 或者用「未知初值」首扫，之后按 变大/变小/未变 逐轮过滤；
     *   4) 结果里点一条 → 改值 / 锁定（每帧回写，治「游戏每帧重算」的派生值）。
     *
     * 回调里做的都是内核侧一次调用，3DS 那边会阻塞到扫描完成（几十~几百 ms），
     * 所以扫描一律扔到后台线程，UI 只负责恢复按钮和刷新列表。
     */
    static void showMemory(Activity a, CoreSource core) {
        final boolean is3ds = core instanceof Emulator3DS;
        final String plat = RetroTools.platOf(core);
        final boolean retro = plat != null;
        // 【0.1.321】换过内核实例（重载 ROM / 退出再进）先作废旧会话，再按会话恢复宽度：
        // 宽度跟首扫绑定，重开面板回到默认宽度会让「再扫」拿错粒度去比。
        MemTools.bind(core);
        final int[] width = {MemTools.sessionWidth(is3ds ? 4 : 2)};
        final int[][] rows = {new int[0]};
        final List<Button> buttons = new ArrayList<>();
        final Runnable[] refresh = new Runnable[1];

        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(a, 2), 0, dp(a, 2));

        // 所有关键控件（数值 / 宽度 / 三排按钮）都放面板顶部。
        // 横屏对话框内容区只有 ~600px，而且 3DS 上 ScrollView 滚不到下面，
        // 只把按钮前置的话数值框就永远点不到，精确搜索等于不可用。
        final EditText value = input(a, "当前数值（十进制或 0x 十六进制）", "0",
                InputType.TYPE_CLASS_TEXT);
        final TextView status = body(a, "还没开始扫描", false);
        // 结果行用 TextView 而不是 ListView：ListView + 固定高度会把按钮挤出可见区。
        final LinearLayout rowsBox = new LinearLayout(a);
        rowsBox.setOrientation(LinearLayout.VERTICAL);

        final TextView widthLabel = body(a, "", false);
        final Runnable[] refreshWidth = new Runnable[1];
        refreshWidth[0] = () -> widthLabel.setText(
                "读取宽度：" + (width[0] * 8) + " 位（点这里切换 8/16/32）");
        refreshWidth[0].run();
        widthLabel.setTextSize(13f);
        widthLabel.setPadding(dp(a, 6), dp(a, 2), dp(a, 6), dp(a, 2));
        widthLabel.setOnClickListener(v -> {
            width[0] = width[0] == 1 ? 2 : width[0] == 2 ? 4 : 1;
            refreshWidth[0].run();
            // 换宽度后候选表不再有效（对齐粒度变了），必须从头扫
            core.scanReset();
            MemTools.clearSession();
            rows[0] = new int[0];
            rowsBox.removeAllViews();
            status.setText("宽度已改为 " + (width[0] * 8) + " 位，请重新首扫");
        });

        LinearLayout row1 = new LinearLayout(a);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout row2 = new LinearLayout(a);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout row3 = new LinearLayout(a);
        row3.setOrientation(LinearLayout.HORIZONTAL);

        // 横屏对话框内容区只有 ~590px：标题行能省就省（EditText 的 hint 已经说明要填什么），
        // 输入框与按钮一律压到最小高度，否则第二排「变大/变小/未变/已变」会被裁出可视区。
        value.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 38)));
        box.addView(value);
        box.addView(widthLabel);
        // 手动入口提到扫描按钮之上：这一行是「找不到就直接按地址改」的兜底，一屏内必须点得到
        box.addView(row3);
        box.addView(row1);
        box.addView(row2);
        // 顺序要点：按钮（含「按地址读写」）与 status 必须在说明文字之前。
        // 说明文字再长也只是把结果列表往下推，不会把可点的按钮挤出可视区。
        box.addView(status);
        box.addView(body(a, (retro
                ? "扫 " + rampNote(plat) + "，地址是 RAM 段内偏移（从 0 起）。"
                : is3ds
                ? "扫已映射的可写段（.data / 堆 / 线性堆）。"
                : "扫主内存 0x02000000~0x02400000（4MB）。")
                + "填当前值→首扫→回游戏让值变化→再扫。", false));
        box.addView(rowsBox);

        final java.util.function.BiConsumer<String, java.util.function.IntSupplier> runScan =
                (label, task) -> {
            status.setText(label + "…");
            for (Button b : buttons) b.setEnabled(false);
            new Thread(() -> {
                final int r = task.getAsInt();
                android.util.Log.d("DPScan", "op=" + label + " result=" + r
                        + " core=" + core.getClass().getSimpleName());
                a.runOnUiThread(() -> {
                    for (Button b : buttons) b.setEnabled(true);
                    if (r == -2) {
                        status.setText("内存太大（超过 160MB），未知初值首扫已放弃");
                    } else if (r < 0) {
                        status.setText("扫描失败：内核没在跑帧？");
                    } else if (label.equals("未知初值首扫")) {
                        // 未知初值首扫只建快照，候选表还是空的；照常报「0 条」会让人以为没扫到
                        status.setText(String.format(Locale.US,
                                "待过滤地址 %d 个，请按 变大/变小/未变 收敛", r));
                    } else {
                        refresh[0].run();
                    }
                });
            }, "dp-scan").start();
        };

        refresh[0] = () -> {
            final int total = core.scanCount();
            final int limit = Math.min(total, 200);
            android.util.Log.d("DPScan", "refresh count=" + total + " shown=" + limit);
            final int[] addrs = core.scanResults(0, limit);
            rows[0] = addrs;
            rowsBox.removeAllViews();
            for (int ad : addrs) {
                final int addr = ad;
                final int cur = core.readMem(addr, width[0]);
                TextView row = body(a, String.format(Locale.US, "0x%08X  =  %d  (0x%X)%s",
                        addr, cur & 0xFFFFFFFFL, cur & 0xFFFFFFFFL,
                        MemTools.isFrozen(addr) ? "   [已锁]" : ""), true);
                row.setTextSize(12f);
                row.setPadding(dp(a, 4), dp(a, 5), dp(a, 4), dp(a, 5));
                row.setOnClickListener(v -> {
                    final boolean locked = MemTools.isFrozen(addr);
                    String[] items = {"改值…", locked ? "解除锁定" : "锁定为当前值"};
                    new AlertDialog.Builder(a)
                            .setTitle(String.format(Locale.US, "0x%08X = %d",
                                    addr, cur & 0xFFFFFFFFL))
                            .setItems(items, (d, which) -> {
                                if (which == 0) {
                                    promptWrite(a, core, addr, width[0], cur,
                                            () -> refresh[0].run());
                                } else if (locked) {
                                    MemTools.unfreeze(addr);
                                    MemTools.sync(core);
                                    refresh[0].run();
                                } else if (!MemTools.freeze(addr, width[0], cur)) {
                                    Toast.makeText(a, "锁定数量已达上限（64 条）",
                                            Toast.LENGTH_SHORT).show();
                                } else {
                                    MemTools.sync(core);
                                    refresh[0].run();
                                }
                            })
                            .show();
                });
                rowsBox.addView(row);
            }
            if (total == 0) {
                status.setText("0 条：这个值没找到，或已经被过滤光");
            } else if (total > limit) {
                status.setText(String.format(Locale.US,
                        "共 %d 条（列表只显示前 %d 条）", total, limit));
            } else {
                status.setText(String.format(Locale.US, "共 %d 条", total));
            }
        };

        // 【0.1.321】上次会话的候选表还活着：直接把结果刷出来。
        // 以前关一次面板再开就是空列表，用户会以为首扫结果被清掉了（其实内核里还在）。
        if (MemTools.sessionStarted()) {
            refresh[0].run();
            status.setText(status.getText() + "（上次会话，接着再扫就行）");
        }

        // ---- 第一排：首扫 / 再扫 / 未知初值 / 重置 ----

        Button first = smallButton(a, "首次扫描");
        first.setOnClickListener(v -> {
            Integer val = parseNum(value.getText().toString());
            if (val == null) {
                status.setText("数值格式不对");
                return;
            }
            runScan.accept("首次扫描", () -> {
                int r = core.scanFirstExact(val, width[0]);
                // 只有真的建起候选表才算会话开始（失败的首扫会让再扫报「没候选」）
                if (r >= 0) MemTools.startSession(width[0]);
                return r;
            });
        });
        buttons.add(first);
        row1.addView(first, weight1());

        Button next = smallButton(a, "再扫");
        next.setOnClickListener(v -> {
            if (!MemTools.sessionStarted()) {
                status.setText("请先做一次首扫");
                return;
            }
            Integer val = parseNum(value.getText().toString());
            if (val == null) {
                status.setText("数值格式不对");
                return;
            }
            runScan.accept("再扫", () -> core.scanNextExact(val));
        });
        buttons.add(next);
        row1.addView(next, weight1());

        Button unknown = smallButton(a, "未知初值");
        unknown.setOnClickListener(v -> {
            runScan.accept("未知初值首扫", () -> {
                int r = core.scanFirstUnknown(width[0]);
                if (r >= 0) MemTools.startSession(width[0]);
                return r;
            });
        });
        buttons.add(unknown);
        row1.addView(unknown, weight1());

        Button reset = smallButton(a, "重置");
        reset.setOnClickListener(v -> {
            core.scanReset();
            MemTools.clearSession();
            rows[0] = new int[0];
            rowsBox.removeAllViews();
            status.setText("已重置，请重新首扫");
        });
        row1.addView(reset, weight1());

        // ---- 第二排：模糊过滤方向 ----
        final int[] ops = {1, 2, 3, 0};
        final String[] opNames = {"变大", "变小", "未变", "已变"};
        for (int i = 0; i < ops.length; i++) {
            final int op = ops[i];
            final String name = opNames[i];
            Button b = smallButton(a, name);
            b.setOnClickListener(v -> {
                if (!MemTools.sessionStarted()) {
                    status.setText("请先做一次首扫（含「未知初值」）");
                    return;
                }
                runScan.accept("过滤「" + name + "」", () -> core.scanFilter(op));
            });
            buttons.add(b);
            row2.addView(b, weight1());
        }

        // ---- 底部：手动地址 + 解冻 ----
        Button manual = smallButton(a, "按地址读写…");
        manual.setOnClickListener(v -> showMemManual(a, core));
        row3.addView(manual, weight1());

        Button unfreeze = smallButton(a, "解除全部锁定");
        unfreeze.setOnClickListener(v -> {
            MemTools.clearFrozen();
            MemTools.sync(core);
            refresh[0].run();
        });
        row3.addView(unfreeze, weight1());

        new AlertDialog.Builder(a)
                .setTitle("内存修改（" + (retro ? RetroTools.platLabel(plat) : (is3ds ? "3DS" : "NDS")) + "）")
                .setView(scrollWrap(a, box))
                .setPositiveButton("关闭", null)
                .show();
    }

    /** 各机种 RAM 段大小/边界，一句话说清"搜不到不算 bug"。 */
    private static String rampNote(String plat) {
        switch (plat) {
            case "gba": return "仅 WRAM 256KB，不含 IWRAM 32KB";
            case "sfc": return "128KB 主 RAM，SA-1/SuperFX 卡带的内存不在内";
            case "ps1": return "2MB 主内存，scratchpad（0x1F800000）不在内";
            case "md": return "64KB 工作 RAM";
            default: return "2KB 内部 RAM";
        }
    }

    private static Button smallButton(Context c, String text) {
        Button b = new Button(c);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setPadding(0, 0, 0, 0);
        b.setMinHeight(dp(c, 30));
        b.setMinimumHeight(dp(c, 30));
        return b;
    }

    private static LinearLayout.LayoutParams weight1() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    /** 「改值」小弹窗：写完立刻刷新列表，已锁定的条目同步新目标值。 */
    private static void promptWrite(Activity a, CoreSource core, int addr, int width, int cur,
                                    Runnable after) {
        EditText e = input(a, "新数值", String.valueOf(cur & 0xFFFFFFFFL),
                InputType.TYPE_CLASS_TEXT);
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(a, 18), dp(a, 8), dp(a, 18), dp(a, 8));
        box.addView(body(a, String.format(Locale.US, "地址 0x%08X（%d 位）", addr, width * 8),
                true));
        box.addView(e);
        new AlertDialog.Builder(a)
                .setTitle("改值")
                .setView(box)
                .setPositiveButton("写入", (d, w) -> {
                    Integer v = parseNum(e.getText().toString());
                    if (v == null) {
                        Toast.makeText(a, "数值格式不对", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (!core.writeMem(addr, width, v)) {
                        Toast.makeText(a, "写入失败（地址无效）", Toast.LENGTH_SHORT).show();
                    }
                    // 已锁定的话必须同步目标值，否则下一帧内核会把旧值写回去
                    if (MemTools.isFrozen(addr)) {
                        MemTools.freeze(addr, width, v);
                        MemTools.sync(core);
                    }
                    if (after != null) after.run();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    static void showMemManual(Activity a, CoreSource core) {
        final boolean is3ds = core instanceof Emulator3DS;
        final String plat = RetroTools.platOf(core);
        final boolean retro = plat != null;
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(body(a, retro
                ? "地址＝内核 RAM 段内偏移（0 起，如 0x100），越界写入忽略。"
                : is3ds
                ? "虚拟地址，写错会被忽略。3DS：镜像 0x00100000 / 堆 0x08000000 / 线性堆 0x14000000。"
                : "ARM9 地址：主内存 0x02000000 / VRAM 0x06000000 / IO 0x04000000。", false));

        EditText addr = input(a, "地址（十六进制，可带 0x）",
                retro ? "100" : is3ds ? "08000000" : "02000000", InputType.TYPE_CLASS_TEXT);
        addr.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 38)));
        box.addView(addr);

        EditText value = input(a, "数值（十进制或 0x 开头的十六进制）", "0",
                InputType.TYPE_CLASS_TEXT);
        value.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 38)));
        box.addView(value);

        final int[] width = {is3ds ? 4 : 2};
        final TextView widthLabel = body(a, "", false);
        final Runnable[] refreshLabel = new Runnable[1];
        refreshLabel[0] = () -> widthLabel.setText("宽度：" + (width[0] * 8) + " 位"
                + (width[0] == 1 ? "（0~255）" : width[0] == 2 ? "（0~65535）" : "（0~4294967295）"));
        refreshLabel[0].run();
        widthLabel.setTextSize(13f);
        widthLabel.setPadding(dp(a, 6), dp(a, 2), dp(a, 6), dp(a, 2));
        widthLabel.setOnClickListener(v -> {
            width[0] = width[0] == 1 ? 2 : width[0] == 2 ? 4 : 1;
            refreshLabel[0].run();
        });
        box.addView(widthLabel);

        final TextView result = body(a, "", true);
        box.addView(result);

        LinearLayout btns = new LinearLayout(a);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        Button read = smallButton(a, "读取");
        read.setText("读取");
        read.setAllCaps(false);
        read.setOnClickListener(v -> {
            Integer ad = parseAddr(addr.getText().toString());
            if (ad == null) {
                result.setText("地址格式不对");
                return;
            }
            int cur = core.readMem(ad, width[0]);
            result.setText(String.format(Locale.US, "0x%08X = %d  (0x%X)",
                    ad, cur & 0xFFFFFFFFL, cur & 0xFFFFFFFFL));
        });
        Button write = smallButton(a, "写入");
        write.setText("写入");
        write.setAllCaps(false);
        write.setOnClickListener(v -> {
            Integer ad = parseAddr(addr.getText().toString());
            Integer vl = parseNum(value.getText().toString());
            if (ad == null || vl == null) {
                result.setText("地址或数值格式不对");
                return;
            }
            boolean ok = core.writeMem(ad, width[0], vl);
            result.setText(ok ? String.format(Locale.US, "已写入 0x%08X = 0x%X", ad, vl)
                    : "写入失败（地址无效或内核未运行）");
        });
        btns.addView(read, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btns.addView(write, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(btns);

        new AlertDialog.Builder(a)
                .setTitle("内存修改（" + (retro ? RetroTools.platLabel(plat) : (is3ds ? "3DS" : "NDS")) + "）")
                .setView(scrollWrap(a, box))
                .setPositiveButton("关闭", null)
                .show();
    }

    /**
     * 地址一律按十六进制解析。
     *
     * 这是 0.1.115 修的一个真坑：原来看「有没有 0x 前缀」决定进制，纯数字输入会走十进制，
     * 于是 02000000 被当成 2000000 = 0x1E8480，静默指到完全无关的地方 —— 但 0209ABCD
     * 因为含字母会走十六进制回退，行为还不一致。金手指码里的地址全是 hex，直接强制 hex 最省心。
     */
    private static Integer parseAddr(String s) {
        if (s == null) return null;
        s = s.trim().replace(" ", "");
        if (s.isEmpty()) return null;
        if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        try {
            return (int) Long.parseLong(s, 16);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 支持十进制与 0x 前缀；失败返回 null。 */
    private static Integer parseNum(String s) {
        if (s == null) return null;
        s = s.trim().replace(" ", "");
        if (s.isEmpty()) return null;
        try {
            if (s.startsWith("0x") || s.startsWith("0X")) {
                return (int) Long.parseLong(s.substring(2), 16);
            }
            // 纯十六进制字母（如 02000000 之外的情况）按十进制处理，避免 1999 被当成 0x1999
            return (int) Long.parseLong(s, 10);
        } catch (NumberFormatException e) {
            try {
                return (int) Long.parseLong(s, 16);
            } catch (NumberFormatException e2) {
                return null;
            }
        }
    }

    // ========================================================================
    // 即时存档
    // ========================================================================

    static void showStates(Activity a, CoreSource core) {
        final File dir = core.statesDir();
        if (dir == null) {
            Toast.makeText(a, "还没有载入游戏，存档目录不可用", Toast.LENGTH_SHORT).show();
            return;
        }
        final String key = core.romKey().isEmpty() ? "rom" : core.romKey();
        final SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm", Locale.US);

        final AlertDialog[] holder = new AlertDialog[1];
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(body(a, "存档是本机文件，不写回游戏自己的存档。"
                + "换 ROM 或换内核版本后旧档可能读不回来。", false));

        final Runnable[] rebuild = new Runnable[1];
        rebuild[0] = () -> {
            box.removeViews(1, box.getChildCount() - 1);
            for (int slot = 1; slot <= STATE_SLOTS; slot++) {
                final int s = slot;
                final File f = new File(dir, key + ".slot" + slot + ".sta");
                LinearLayout row = new LinearLayout(a);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setPadding(0, dp(a, 6), 0, dp(a, 6));

                String when = f.isFile() ? fmt.format(new Date(f.lastModified()))
                        + " · " + (f.length() >> 20) + "MB" : "空";
                TextView label = body(a, "槽 " + slot + " · " + when, false);
                label.setTextSize(13f);
                row.addView(label, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                Button save = new Button(a);
                save.setText("存");
                save.setAllCaps(false);
                save.setOnClickListener(v -> doState(a, core, f, true, rebuild[0]));
                Button load = new Button(a);
                load.setText("读");
                load.setAllCaps(false);
                load.setEnabled(f.isFile());
                load.setOnClickListener(v -> doState(a, core, f, false, rebuild[0]));
                row.addView(save);
                row.addView(load);
                box.addView(row);
            }
        };
        rebuild[0].run();

        holder[0] = new AlertDialog.Builder(a)
                .setTitle("即时存档（" + (RetroTools.platOf(core) != null
                        ? RetroTools.platLabel(RetroTools.platOf(core))
                        : core instanceof Emulator3DS ? "3DS" : "NDS") + "）")
                .setView(scrollWrap(a, box))
                .setPositiveButton("关闭", null)
                .create();
        holder[0].show();
    }

    /** 存档/读档要跑在后台线程：3DS 要序列化整机（0.3~1s），NDS 要写几十 MB。 */
    private static void doState(Activity a, CoreSource core, File f, boolean save,
                                Runnable onDone) {
        Toast.makeText(a, save ? "正在保存…" : "正在读取…", Toast.LENGTH_SHORT).show();
        final boolean isSave = save;
        new Thread(() -> {
            boolean ok = isSave ? core.saveState(f.getAbsolutePath())
                    : core.loadState(f.getAbsolutePath());
            if (!isSave && !ok) {
                // 读档失败别把玩家原本的存档文件删了/覆盖了，什么都不做
            }
            a.runOnUiThread(() -> {
                Toast.makeText(a, (isSave ? "保存" : "读取") + (ok ? "成功" : "失败"),
                        Toast.LENGTH_SHORT).show();
                if (onDone != null) onDone.run();
            });
        }, "state-io").start();
    }
}
