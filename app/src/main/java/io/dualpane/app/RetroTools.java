package io.dualpane.app;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 【0.1.317】复古内核（GBA / MD / SFC / PS1 / FC）的工具适配层。
 *
 * 这四个内核的面板逻辑与 NDS/3DS 完全共用（ToolPanels + CoreSource），差别只有两点：
 *  1) 金手指码格式由内核自己的 retro_cheat_set 解释，前端只负责「先全清、再逐条下发」；
 *  2) 内存扫描的地址是 SYSTEM_RAM 段内偏移（0 起），不是虚拟地址。
 *
 * 每个 Core 只要实现一个 RetroBridge（把方法转发到自己那份 JNI），其余都在这里。
 * 为什么不直接写进各自 Core：四份重复的解析/下发逻辑，改一处漏三处是迟早的事。
 */
final class RetroTools {

    private RetroTools() {
    }

    /** Core 侧只需实现这 5 个转发。 */
    interface RetroBridge {
        /** "gba" / "md" / "sfc" / "ps1" / "nes"，决定投放目录与码型提示 */
        String plat();

        /** 存档/金手指落盘目录（Core 自己的 statesDir 同级更合适） */
        File saveDir();

        /** ROM 名（金手指 json 与投放文件的匹配键） */
        String romKey();

        void cheatReset();

        void cheatSet(int index, boolean enabled, String code);
    }

    /** 读取本机库 + 顺手扫一遍投放目录（放了文件就能用，不用记「点一下导入」）。 */
    static List<CheatEntry> loadCheats(RetroBridge b) {
        File dir = b.saveDir();
        List<CheatEntry> list = dir == null
                ? new ArrayList<>() : CheatStore.load(CheatStore.dirOf(dir), b.romKey());
        importInto(b, list);
        return list;
    }

    static int importCheats(RetroBridge b) {
        File dir = b.saveDir();
        if (dir == null) return 0;
        List<CheatEntry> list = new ArrayList<>(
                CheatStore.load(CheatStore.dirOf(dir), b.romKey()));
        return importInto(b, list);
    }

    private static int importInto(RetroBridge b, List<CheatEntry> list) {
        File dir = b.saveDir();
        if (dir == null) return 0;
        int before = list.size();
        try {
            List<CheatEntry> incoming = CheatImporter.scanRetro(b.plat(), b.romKey());
            if (CheatImporter.merge(list, incoming)) {
                CheatStore.save(CheatStore.dirOf(dir), b.romKey(), list);
            }
        } catch (Throwable ignored) {
            // 导入失败就当没有：金手指不能拖垮载入
        }
        return list.size() - before;
    }

    /**
     * 落盘 + 下发。四家的 retro_cheat_set 语义不一致（mGBA 忽略 index 只累加、Snes9x 累加、
     * GenPlusGX 每次清 patch 但列表保留、PCSX 按 index 编辑或新增），唯一对四家都成立的做法：
     * 先 reset 全清，再按 0..n-1 只下发启用项。
     */
    static void applyCheats(RetroBridge b, List<CheatEntry> list) {
        File dir = b.saveDir();
        if (dir != null) CheatStore.save(CheatStore.dirOf(dir), b.romKey(), list);
        b.cheatReset();
        int idx = 0;
        for (CheatEntry e : list) {
            if (!e.enabled || e.lineCount() == 0) continue;
            b.cheatSet(idx++, true, e.code);
        }
        // 下发结果内核侧大多静默（无效码只打 debug 日志），这里留一条可追溯的记录
        android.util.Log.d("DPCheat", "apply plat=" + b.plat() + " rom=" + b.romKey()
                + " 下发 " + idx + " 条 / 共 " + list.size() + " 条");
    }

    /** 面板用：CoreSource → 平台名；非复古内核返回 null（NDS/3DS 走原来的文案）。 */
    static String platOf(CoreSource c) {
        if (c instanceof GbaCore) return "gba";
        if (c instanceof MdCore) return "md";
        if (c instanceof SnesCore) return "sfc";
        if (c instanceof Ps1Core) return "ps1";
        if (c instanceof NesCore) return "nes";
        return null;
    }

    static String platLabel(String plat) {
        switch (plat) {
            case "gba": return "GBA";
            case "ps1": return "PS1";
            case "md": return "MD";
            case "sfc": return "SFC";
            default: return "FC";
        }
    }

    /** 面板顶部的一句话：码格式 + 投放目录。 */
    static String hint(String plat) {
        switch (plat) {
            case "gba":
                return "放文件：cheats/gba/〈ROM 名〉.txt —— GameShark / Action Replay，每行 8+8 十六进制。";
            case "ps1":
                return "放文件：cheats/ps1/〈ROM 名〉.txt —— cwcheat 码，每行 8 位地址 + 8 位值（如 8009A2C4 00000063）。";
            case "md":
                return "放文件：cheats/md/〈ROM 名〉.txt —— Game Genie（AAAA-AAAA）或 Action Replay（AAAAAA:VV）。";
            case "sfc":
                return "放文件：cheats/sfc/〈ROM 名〉.txt —— Game Genie（DDDD-DDDD）或 Pro Action Replay（AAAAAA:VV）。";
            default:
                return "放文件：cheats/nes/〈ROM 名〉.txt —— Game Genie 6 位或 8 位码（如 GOSSIP / GOSSIP+PARENT）。";
        }
    }

    /** 新增面板里的示例码（点「新增」时输入框预填）。 */
    static String sampleCode(String plat) {
        switch (plat) {
            case "gba":
                return "82000000 00000063";
            case "ps1":
                return "8009A2C4 00000063";
            case "md":
                return "A0DE-0001";
            case "sfc":
                return "C0DE-1234";
            default:
                return "GOSSIP";
        }
    }
}
