package io.dualpane.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 【0.1.267】把「放在约定目录里的金手指文件」导进本机库。
 *
 * 目录（跟库根同级，库根可自定义，所以不写死外部盘路径）：
 *   <库根>/cheats/3ds/<16 位 TITLEID>.txt      —— Citra/Azahar/CTRPF 通用的 [名字] + 8+8 段落
 *   <库根>/cheats/nds/<ROM 文件名>.txt         —— melonDS 的 CAT/CODE 格式，或上面的 [名字] 格式
 *   <库根>/cheats/nds/<4 字符游戏码>.txt       —— 同上，按卡带头 0x0C 的游戏码命名
 *   <库根>/cheats/nds/usrcheat.dat             —— R4/AK 金手指库（按游戏码取，一次管几百款）
 *
 * 为什么是「追加 + 原地更新」而不是「每次覆盖」：
 *   用户勾没勾是人工决定，只能由用户改。文件只是来源，导入时：
 *     新条目 → 默认不勾（安全，惊喜全开容易一进去就卡死）；
 *     同名但代码变了 → 只换代码，保留勾选（用户换了新版库不至于白勾一遍）；
 *     来源文件被删/被移走 → 它导进来的条目一起清掉（换库时不会中英两套并排重复）；
 *     手动粘贴的条目（没有来源）永远不动。
 *
 * 解析是纯文本，不碰内核；usrcheat.dat 是二进制，交给 melonDS 自己的 ARDatabaseDAT
 * （它按游戏码建索引，只解当前这一段，43MB 的库也不会整库进内存）。
 */
final class CheatImporter {

    /** 8 位十六进制 + 空白 + 8 位十六进制 = 一行 AR/Gateway/cwcheat 码 */
    private static final Pattern CODE_LINE =
            Pattern.compile("^[0-9A-Fa-f]{8}[ \\t]+[0-9A-Fa-f]{8}\\s*$");

    /**
     * 【0.1.317】复古码型：MD/SFC 的 Game Genie 与 Pro AR 不是 8+8。
     *   MD GG：AAAA-AAAA   /  MD AR：AAAAAA:VV
     *   SFC GG：DDDD-DDDD  /  SFC PAR：AAAAAA:VV
     * 所以按「2~8 位 + 分隔 + 2~8 位」宽认，整体至少 8 个十六进制字符、不含中文，
     * 避免把「2024-01-01」这类日期和说明文字当成码。
     */
    private static final Pattern CODE_LINE_LOOSE =
            Pattern.compile("^[0-9A-Fa-f]{2,8}(?:[-:+ ][0-9A-Fa-f]{2,8}){1,2}\\s*$");

    /**
     * 【0.1.318】FC（FCEUmm）的码型不是 hex 8+8，之前这些行被 isCodeLine 全丢掉：
     *   Game Genie 字母码：6 位（SXIOPO）/ 8 位，可带 `:YY` 尾缀；
     *   PAR：4 位地址 + `:` + 2 位值（8010:63）——只有 6 个 hex，过不了 8 hex 门槛。
     * 字母码没有字符集可校，靠「紧跟 [段名] 行 + 整行全大写且无空格」收窄。
     */
    private static final Pattern CODE_LINE_GG =
            Pattern.compile("^[A-Z]{6}(?:[A-Z]{2})?(?::[A-Z]{2})?$");
    private static final Pattern CODE_LINE_PAR4 =
            Pattern.compile("^[0-9A-Fa-f]{4}:[0-9A-Fa-f]{2}$");

    /**
     * 【0.1.318】GBA / PS1 也常见 VBA 冒号写法 `82000001:00000063`（8 位地址 + 冒号 + 2~8 位值）。
     * 原来只对 md/sfc/nes 开松散模式，GBA 的这一行被静默丢弃（真机实测 2 行只进 1 条）。
     */
    private static final Pattern CODE_LINE_COLON8 =
            Pattern.compile("^[0-9A-Fa-f]{8}[: ][0-9A-Fa-f]{2,8}$");

    /** 复古机种的投放目录后缀；顺序即 init 时预建的顺序 */
    static final String[] RETRO_PLATS = {"gba", "md", "sfc", "ps1", "nes"};

    private static Context app;

    private CheatImporter() {
    }

    static void init(Context c) {
        if (c != null) app = c.getApplicationContext();
        // 顺手把投放目录建出来：用户第一次想放文件时，目录已经在那儿，省一次「目录不存在」的困惑
        try {
            dropDir(false);
            dropDir(true);
            for (String p : RETRO_PLATS) dropDir(p);
        } catch (Throwable ignored) {
        }
    }

    /** 库根（和 roms/saves 同级）。库根被用户改过就用改过的。 */
    static File root() {
        Context c = app;
        if (c == null) return null;
        SharedPreferences sp = c.getSharedPreferences("dualpane_library", Context.MODE_PRIVATE);
        String p = sp.getString("root_path", "");
        if (p != null && !p.isEmpty()) return new File(p);
        if (Library.hasAllFiles()) {
            File ext = Environment.getExternalStorageDirectory();
            if (ext != null) return new File(ext, Library.DIR_NAME);
        }
        File base = c.getExternalFilesDir(null);
        return new File(base != null ? base : c.getFilesDir(), Library.DIR_NAME);
    }

    /** 用户投放目录：<库根>/cheats/{3ds,nds,gba,md,sfc,ps1,nes}，顺手建出来，省得用户自己猜。 */
    static File dropDir(boolean is3ds) {
        return dropDir(is3ds ? "3ds" : "nds");
    }

    /** 【0.1.317】按平台取目录；平台名就是子目录名。 */
    static File dropDir(String plat) {
        File r = root();
        if (r == null) return null;
        File d = new File(new File(r, "cheats"), plat == null ? "nds" : plat);
        if (!d.isDirectory() && !d.mkdirs()) return d;
        return d;
    }

    /** 给面板显示的一句话：目录在哪、放了几个文件。 */
    static String dirHint(boolean is3ds) {
        return dirHint(is3ds ? "3ds" : "nds");
    }

    static String dirHint(String plat) {
        File d = dropDir(plat);
        if (d == null) return "";
        String[] names = d.list();
        int n = names == null ? 0 : names.length;
        return d.getAbsolutePath() + "（" + n + " 个文件）";
    }

    // ------------------------------------------------------------------
    // 文本解析
    // ------------------------------------------------------------------

    /**
     * 两种写法一起认：
     *   [名字] / {名字}      段落标题（Citra、Azahar、Sharkive、CTRPF 都用这个）
     *   CAT 0 分类 / CODE 0 名字 / DESC 说明    melonDS 自己的金手指文件
     * `[+ 分类]` `[--]` `[-]` `[^颜色]` 这些是分组/收尾/染色标记，不是金手指，跳过。
     */
    static List<CheatEntry> parseText(String text, String source) {
        return parseText(text, source, (String) null);
    }

    /** plat=null 时只认 8+8（NDS/3DS 用的就是这一档）；复古机种按 plat 放各自的短码型。 */
    static List<CheatEntry> parseText(String text, String source, String plat) {
        List<CheatEntry> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        String curName = null;
        String curCat = "";
        StringBuilder curCode = new StringBuilder();

        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("*")) continue;                 // *citra_enabled 之类
            if (line.startsWith("//")) continue;

            // melonDS 三段指令
            if (line.length() > 3 && line.regionMatches(true, 0, "CAT", 0, 3)) {
                flush(out, curName, curCat, curCode, source);
                curName = null;
                curCode.setLength(0);
                String rest = line.substring(3).trim();
                // "CAT 0 名字" 或老格式 "CAT 名字"
                Matcher m = Pattern.compile("(?:0|1)\\s+(.+)").matcher(rest);
                curCat = m.matches() ? m.group(1).trim() : rest;
                continue;
            }
            if (line.length() > 4 && line.regionMatches(true, 0, "CODE", 0, 4)) {
                flush(out, curName, curCat, curCode, source);
                curCode.setLength(0);
                String rest = line.substring(4).trim();
                Matcher m = Pattern.compile("(?:0|1)\\s+(.+)").matcher(rest);
                curName = m.matches() ? m.group(1).trim() : rest;
                continue;
            }
            if (line.length() > 4 && line.regionMatches(true, 0, "DESC", 0, 4)) continue;

            // 段落标题
            char open = line.charAt(0);
            if ((open == '[' || open == '{') && line.length() >= 2) {
                char close = open == '[' ? ']' : '}';
                if (line.charAt(line.length() - 1) == close) {
                    String inner = line.substring(1, line.length() - 1).trim();
                    flush(out, curName, curCat, curCode, source);
                    curCode.setLength(0);
                    curName = null;
                    if (inner.isEmpty() || inner.startsWith("+") || inner.startsWith("-")
                            || inner.startsWith("^") || inner.equals("--")) {
                        continue;                                // 分组标记，不是金手指
                    }
                    curName = inner;
                    continue;
                }
            }

            if (curName != null && isCodeLine(line, plat)) {
                if (curCode.length() > 0) curCode.append('\n');
                curCode.append(line);
            }
            // 其余是说明文字，丢掉（内核也不认）
        }
        flush(out, curName, curCat, curCode, source);
        return out;
    }

    /**
     * 一行是不是代码。按机种分档：
     *   null（NDS/3DS）  只认 8+8（AR / Gateway / cwcheat / GBA 金手指都是这个形状）；
     *   nes             GG 6/8 字母码、PAR 4+2、8:2~8，外加 8+8；
     *   gba / ps1       8+8 与 VBA 冒号型 8:2~8；
     *   md / sfc        Game Genie / Pro AR 短码（AAAA-AAAA、AAAAAA:VV）+ 8 hex 门槛，挡日期行。
     */
    private static boolean isCodeLine(String line, String plat) {
        if (CODE_LINE.matcher(line).matches()) return true;
        if ("nes".equals(plat)) {
            return CODE_LINE_GG.matcher(line).matches()
                    || CODE_LINE_PAR4.matcher(line).matches()
                    || CODE_LINE_COLON8.matcher(line).matches();
        }
        if ("gba".equals(plat) || "ps1".equals(plat)) {
            return CODE_LINE_COLON8.matcher(line).matches();
        }
        if (!CODE_LINE_LOOSE.matcher(line).matches()) return false;
        // 至少 8 个十六进制字符：挡住「2024-01-01」这种日期行
        int hex = 0;
        for (int i = 0; i < line.length(); i++) {
            if (Character.digit(line.charAt(i), 16) >= 0) hex++;
        }
        return hex >= 8;
    }

    private static void flush(List<CheatEntry> out, String name, String cat, StringBuilder code,
                              String source) {
        if (name == null || code.length() == 0) return;
        String full = (cat == null || cat.isEmpty()) ? name : cat + " · " + name;
        CheatEntry e = new CheatEntry(full, code.toString(), false);
        e.source = source;
        out.add(e);
        code.setLength(0);
    }

    private static List<CheatEntry> readTextFile(File f, String source) {
        return readTextFile(f, source, (String) null);
    }

    private static List<CheatEntry> readTextFile(File f, String source, String plat) {
        List<CheatEntry> out = new ArrayList<>();
        if (f == null || !f.isFile()) return out;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 2L * 1024 * 1024)];
            int n = in.read(buf);
            if (n <= 0) return out;
            String text = new String(buf, 0, n, StandardCharsets.UTF_8);
            // 有些库是 GBK 名字，UTF-8 解出来会一片问号；退回按 ISO-8859-1 只求代码行正确
            if (text.indexOf('\uFFFD') >= 0) {
                text = new String(buf, 0, n, StandardCharsets.ISO_8859_1);
            }
            return parseText(text, source, plat);
        } catch (Throwable ignored) {
            return out;
        }
    }

    // ------------------------------------------------------------------
    // 合并
    // ------------------------------------------------------------------

    /**
     * 导入条目的来源文件是否还在投放目录里（用户换库/删库时用它清掉残留）。
     * 目录本身不可用（比如 SD 卡没挂上、库根暂时读不到）时一律当作「还在」——
     * 宁可留着旧条目，也不能因为一次读不到就把用户勾好的金手指删光。
     */
    static boolean sourceExists(String src) {
        if (src == null || src.isEmpty()) return true;       // 手动粘贴条目没有来源，不动
        int slash = src.indexOf('/');
        if (slash <= 0) return true;
        File dir = dropDir(src.substring(0, slash));
        if (dir == null || !dir.isDirectory()) return true;
        return new File(dir, src.substring(slash + 1)).isFile();
    }

    /** 来源文件没了 → 它导进来的条目一起删（换库不重复、删库不残留）。 */
    private static boolean pruneStale(List<CheatEntry> list) {
        boolean changed = false;
        for (int i = list.size() - 1; i >= 0; i--) {
            CheatEntry e = list.get(i);
            if (e.source != null && !e.source.isEmpty() && !sourceExists(e.source)) {
                list.remove(i);
                changed = true;
            }
        }
        return changed;
    }

    /**
     * 把导入项并进本机库：新条目默认不勾；同名但代码变了只更新代码，保留用户的勾选。
     * 返回 true 表示库有变化（调用方决定要不要回写 json）。
     */
    static boolean merge(List<CheatEntry> list, List<CheatEntry> incoming) {
        boolean changed = pruneStale(list);
        for (CheatEntry in : incoming) {
            CheatEntry hit = null;
            for (CheatEntry e : list) {
                if (e.name != null && e.name.equals(in.name)) {
                    hit = e;
                    break;
                }
            }
            if (hit == null) {
                list.add(in);          // enabled=false 已在解析时置好
                changed = true;
            } else if (in.code != null && !in.code.equals(hit.code)) {
                hit.code = in.code;    // 库更新了代码，勾选状态留给用户
                if (hit.source == null) hit.source = in.source;
                changed = true;
            }
        }
        return changed;
    }

    // ------------------------------------------------------------------
    // 两个机种各自的扫描
    // ------------------------------------------------------------------

    /** NDS：romKey 文本 + 游戏码文本 + usrcheat.dat 三路，全都并进来。 */
    static List<CheatEntry> scanNds(String romKey, String gameCode) {
        List<CheatEntry> out = new ArrayList<>();
        File dir = dropDir(false);
        if (dir == null) return out;
        if (romKey != null && !romKey.isEmpty()) {
            File f = new File(dir, romKey + ".txt");
            out.addAll(readTextFile(f, "nds/" + f.getName()));
        }
        if (gameCode != null && !gameCode.isEmpty() && !gameCode.equals(romKey)) {
            File f = new File(dir, gameCode.toUpperCase(Locale.US) + ".txt");
            if (f.isFile()) out.addAll(readTextFile(f, "nds/" + f.getName()));
        }
        for (String dbName : new String[]{"usrcheat.dat", "cheat.dat"}) {
            File db = new File(dir, dbName);
            if (!db.isFile()) continue;
            out.addAll(readCheatDb(db, gameCode));
        }
        return out;
    }

    /**
     * R4/AK 二进制库：交给 melonDS 的 ARDatabaseDAT（按游戏码建索引，只解这一段）。
     * 失败（格式不对/库损坏）就返回空，不能因为金手指把游戏拖慢或拖挂。
     */
    private static List<CheatEntry> readCheatDb(File db, String gameCode) {
        List<CheatEntry> out = new ArrayList<>();
        if (db == null || !db.isFile()) return out;
        int code = gameCodeToInt(gameCode);
        if (code == 0) return out;
        try {
            String[] rows = EmulatorCore.nativeCheatDb(db.getAbsolutePath(), code);
            if (rows == null) return out;
            for (String row : rows) {
                if (row == null) continue;
                int sep = row.indexOf('\u0001');
                if (sep <= 0) continue;
                String name = row.substring(0, sep).trim();
                String codes = row.substring(sep + 1).trim();
                if (name.isEmpty() || codes.isEmpty()) continue;
                CheatEntry e = new CheatEntry(name, codes, false);
                e.source = "nds/" + db.getName();
                out.add(e);
                if (out.size() >= 400) break;      // 一个游戏上千条也没人翻得动，防 UI 卡死
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 4 字符游戏码 → melonDS 的 u32（内存序：'B','K','I','J' → 0x4A494B42）。 */
    static int gameCodeToInt(String code) {
        if (code == null || code.length() < 4) return 0;
        int c0 = code.charAt(0), c1 = code.charAt(1), c2 = code.charAt(2), c3 = code.charAt(3);
        return (c3 << 24) | (c2 << 16) | (c1 << 8) | c0;
    }

    /** 3DS：cheats/3ds/<TITLEID>.txt（大小写都认）。 */
    static List<CheatEntry> scan3ds(long titleId) {
        List<CheatEntry> out = new ArrayList<>();
        File dir = dropDir(true);
        if (dir == null || titleId <= 0) return out;
        String upper = String.format(Locale.US, "%016X", titleId);
        String lower = String.format(Locale.US, "%016x", titleId);
        for (String n : new String[]{upper + ".txt", lower + ".txt"}) {
            File f = new File(dir, n);
            if (f.isFile()) {
                out.addAll(readTextFile(f, "3ds/" + f.getName()));
                break;
            }
        }
        return out;
    }

    /**
     * 【0.1.317】复古机种：cheats/<plat>/<ROM 名>.txt。
     * 文件名两种都认（「大航海外传.bin.txt」不现实，所以给去掉扩展名的那份也留一手）：
     *   <ROM 完整名>.txt   —— 和库里 romKey 一致，最稳
     *   <ROM 去扩展名>.txt —— 用户按游戏名起名的习惯
     */
    static List<CheatEntry> scanRetro(String plat, String romKey) {
        List<CheatEntry> out = new ArrayList<>();
        File dir = dropDir(plat);
        if (dir == null || romKey == null || romKey.isEmpty()) return out;
        // 码型按机种分档（见 isCodeLine）：每档都认自己的短码，不再一刀切 8+8
        File f = new File(dir, romKey + ".txt");
        out.addAll(readTextFile(f, plat + "/" + f.getName(), plat));
        int dot = romKey.lastIndexOf('.');
        if (dot > 0) {
            String base = romKey.substring(0, dot);
            File g = new File(dir, base + ".txt");
            if (g.isFile() && !g.getAbsolutePath().equals(f.getAbsolutePath())) {
                out.addAll(readTextFile(g, plat + "/" + g.getName(), plat));
            }
        }
        if (out.size() > 400) return out.subList(0, 400);   // 上千条没人翻得动，防 UI 卡死
        return out;
    }
}
