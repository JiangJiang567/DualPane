package io.dualpane.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 机种定义表（任务 T0-3）：扩展名 → 机种 → 运行方式。
 *
 * 全项目只认这一张表，别再在各处写 endsWith。加机种 = 在这里加一行。
 *
 * mode 含义：
 *  - "3ds" / "nds" / "nes"：主机 native 内核直接跑；
 *  - "web"：副屏浏览器 wasm 内核跑（B 通道），主机只发 ROM 与按键；
 *  - "todo"：认得出来但还没实现，库里有条目、点了给明确提示，不静默失败。
 */
final class SystemDef {

    static final String MODE_3DS = "3ds";
    static final String MODE_NDS = "nds";
    static final String MODE_NES = "nes";
    static final String MODE_WEB = "web";
    /** 【0.1.230】主机 native 内核 + 副屏本地双实现（GBA / GB / GBC / SFC） */
    static final String MODE_RETRO = "retro";
    static final String MODE_TODO = "todo";

    /** 排序即库里的分组顺序：先能玩的，再浏览器档，最后未实现。 */
    static final List<SystemDef> ALL = new ArrayList<>();

    static final SystemDef S3DS = add(new SystemDef("3ds", "3DS", "3DS", MODE_3DS, true,
            new String[]{".3ds", ".cci", ".cxi", ".app", ".cia", ".3dsx"},
            "主机 native · 双屏推流", false));

    static final SystemDef NDS = add(new SystemDef("nds", "NDS", "NDS", MODE_NDS, true,
            new String[]{".nds", ".dsi"},
            "主机 native · 双屏推流", false));

    static final SystemDef NES = add(new SystemDef("nes", "FC / NES", "NES", MODE_NES, true,
            new String[]{".nes", ".unf", ".unif", ".fds"},
            "主机 native + 浏览器双实现", false));

    static final SystemDef GBA = add(new SystemDef("gba", "GBA", "GBA", MODE_RETRO, true,
            new String[]{".gba"},
            "主机 mGBA 投屏 / 副屏本地 EmulatorJS", false));

    static final SystemDef GB = add(new SystemDef("gb", "GB", "GB", MODE_RETRO, true,
            new String[]{".gb"},
            "主机 mGBA 投屏 / 副屏本地 EmulatorJS", false));

    static final SystemDef GBC = add(new SystemDef("gbc", "GBC", "GBC", MODE_RETRO, true,
            new String[]{".gbc"},
            "主机 mGBA 投屏 / 副屏本地 EmulatorJS", false));

    static final SystemDef SNES = add(new SystemDef("snes", "SFC / SNES", "SNES", MODE_RETRO, true,
            new String[]{".smc", ".sfc", ".fig", ".swc"},
            "主机 Snes9x 投屏 / 副屏本地 EmulatorJS", false));

    // 【0.1.302】MD / GG / SMS 升级成双路线：主机 native（Genesis Plus GX，源码直编）
    // + 副屏本地（EmulatorJS genesis_plus_gx）。PCE 只有副屏那条，主机侧没接。
    static final SystemDef MD = add(new SystemDef("md", "MD / Genesis", "MD", MODE_RETRO, true,
            new String[]{".md", ".gen", ".smd", ".32x", ".bin"},
            "主机 Genesis Plus GX 投屏 / 副屏本地 EmulatorJS；.bin 视为 MD", true));

    static final SystemDef GG = add(new SystemDef("gg", "Game Gear", "GG", MODE_RETRO, true,
            new String[]{".gg"},
            "主机 Genesis Plus GX 投屏 / 副屏本地 EmulatorJS", false));

    static final SystemDef SMS = add(new SystemDef("sms", "SMS", "SMS", MODE_RETRO, true,
            new String[]{".sms"},
            "主机 Genesis Plus GX 投屏 / 副屏本地 EmulatorJS", false));

    static final SystemDef PCE = add(new SystemDef("pce", "PCE / TG16", "PCE", MODE_WEB, true,
            new String[]{".pce", ".sgx"},
            "副屏本地（Mednafen PCE）", false));

    // 【0.1.303】PS1：主机 native（PCSX-ReARMed，aarch64 + ari64 dynarec + neon GPU）。
    // 只走主机这条路：副屏 WASM 那边 pcsx_rearmed 的 .data 有四十几 MB，不适合塞 APK。
    // .bin 已归 MD，PS1 的 .bin 靠 .cue 指路，所以这里只认 cue / chd / pbp / iso。
    static final SystemDef PS1 = add(new SystemDef("ps1", "PS1", "PS1", MODE_RETRO, true,
            new String[]{".cue", ".chd", ".pbp", ".iso", ".img"},
            "主机 PCSX-ReARMed 投屏；BIOS 放 files/ps1", false));

    static final SystemDef ARCADE = add(new SystemDef("arcade", "街机", "ARC", MODE_TODO, false,
            new String[]{".zip"},
            "需 ROM set 校验（T8-3）", true));

    final String id;
    final String label;
    final String tag;
    final String mode;
    final boolean available;
    final String[] exts;
    final String note;
    /** 扩展名有多义（.bin / .zip），判定按「最高概率」，允许用户手动改机种 */
    final boolean ambiguous;

    private SystemDef(String id, String label, String tag, String mode, boolean available,
                      String[] exts, String note, boolean ambiguous) {
        this.id = id;
        this.label = label;
        this.tag = tag;
        this.mode = mode;
        this.available = available;
        this.exts = exts;
        this.note = note;
        this.ambiguous = ambiguous;
    }

    private static SystemDef add(SystemDef d) {
        ALL.add(d);
        return d;
    }

    static SystemDef byId(String id) {
        if (id == null) return null;
        for (SystemDef d : ALL) if (d.id.equals(id)) return d;
        return null;
    }

    /** 按文件名判定机种；认不出来返回 null（调用方丢进「未分类」）。 */
    static SystemDef detect(String name) {
        if (name == null) return null;
        String n = name.toLowerCase(Locale.ROOT);
        for (SystemDef d : ALL) {
            for (String e : d.exts) {
                if (n.endsWith(e)) return d;
            }
        }
        return null;
    }

    /** 是否能在主机上直接跑（native 内核）。 */
    boolean runnable() {
        return available && !MODE_TODO.equals(mode) && !MODE_WEB.equals(mode);
    }

    /** 这条 ROM 有没有一条能玩的路（主机 native 或副屏本地）。 */
    boolean playable() {
        return runnable() || webPlayable();
    }

    /** 【0.1.230】有没有主机 native 内核可走（投屏路线）。 */
    boolean nativeRetro() {
        return MODE_RETRO.equals(mode);
    }

    /** 运行方式的中文说明，用在条目副标题与详情弹窗里。 */
    String modeText() {
        if (MODE_3DS.equals(mode)) return "主机 native（Azahar）";
        if (MODE_NDS.equals(mode)) return "主机 native（melonDS）";
        if (MODE_NES.equals(mode)) return "主机 native（FCEUmm）";
        if (MODE_RETRO.equals(mode)) {
            // 【0.1.303】PS1 只有主机那条：副屏 WASM 版 pcsx 的资产太大，不进 APK
            return "ps1".equals(id) ? "主机 native（PCSX-ReARMed）" : "主机 native + 副屏本地双路线";
        }
        if (MODE_WEB.equals(mode)) return available ? "副屏本地（浏览器内核）" : "浏览器通道（未接入）";
        return "未接入";
    }

    /** 【0.1.229】能不能在副屏本地跑（webemu 页 + EmulatorJS）。 */
    boolean webPlayable() {
        if ("ps1".equals(id)) return false;   // 【0.1.303】副屏没有 pcsx 核心
        return available && (MODE_WEB.equals(mode) || MODE_RETRO.equals(mode));
    }
}

