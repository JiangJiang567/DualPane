package io.dualpane.app;

/**
 * NDS ROM 体检：只读文件头 0x200 字节，解出 melonDS 真正关心的那些字段，
 * 再跟内核里的兼容表（ROMList）对一遍，直接告诉用户"这颗 ROM 为什么进不去"。
 *
 * 为什么放在 Java 侧：头只有 512 字节，用 pread 读一下就够，不用为体检再把
 * 几百 MB 的镜像拷一遍；ROMList 是内核里的常量表，通过 nativeLookupRom 查。
 */
final class RomDiag {

    /** 内核兼容表里的 SaveMemType → 字节数（与 CartRetail 的 sramlengths 同序）。 */
    private static final long[] SAVE_LEN = {
            0L, 512L, 8L * 1024, 64L * 1024, 128L * 1024,
            256L * 1024, 512L * 1024, 1024L * 1024,
            8L * 1024 * 1024, 16L * 1024 * 1024, 64L * 1024 * 1024
    };

    static final String[] SAVE_NAMES = {
            "无存档", "512B EEPROM(小)", "8KB EEPROM", "64KB FLASH", "128KB FLASH",
            "256KB FLASH", "512KB FLASH", "1MB FLASH",
            "8MB NAND", "16MB NAND", "64MB NAND"
    };

    /** 手动指定的候选（下标 = 写进 prefs 的值，-1 是自动）。 */
    static final int[] OVERRIDE_VALUES = {-1, 1, 2, 3, 4, 5, 6, 7, 8};
    static final String[] OVERRIDE_LABELS = {
            "自动（按兼容表）", "512B EEPROM(小)", "8KB EEPROM", "64KB FLASH", "128KB FLASH",
            "256KB FLASH", "512KB FLASH", "1MB FLASH", "8MB NAND"
    };

    long size;              // 文件实际大小
    String title = "";      // 0x00 12 字节
    String gameCode = "";   // 0x0C 4 字节
    String makerCode = "";  // 0x10 2 字节
    int unitCode;           // 0x12
    long romSizeField;      // 0x80
    long arm9Off, arm9Size, arm7Off, arm7Size;
    boolean dsi;
    boolean homebrew;

    // 兼容表查询结果
    boolean tblHit;
    long tblRomSize;
    int tblSaveType = -1;

    /** 解析 0x200 字节头；hdr 长度不足时返回 null。 */
    static RomDiag parse(long fileSize, byte[] hdr) {
        if (hdr == null || hdr.length < 0x100) return null;
        RomDiag d = new RomDiag();
        d.size = fileSize;
        d.title = text(hdr, 0x00, 12);
        d.gameCode = text(hdr, 0x0C, 4);
        d.makerCode = text(hdr, 0x10, 2);
        d.unitCode = u8(hdr, 0x12);
        d.arm9Off = u32(hdr, 0x20);
        d.arm9Size = u32(hdr, 0x2C);
        d.arm7Off = u32(hdr, 0x30);
        d.arm7Size = u32(hdr, 0x3C);
        d.romSizeField = u32(hdr, 0x80);
        d.dsi = (d.unitCode & 0x02) != 0;
        // 与 NDSHeader::IsHomebrew() 同判据
        d.homebrew = d.arm9Off < 0x4000 || "####".equals(d.gameCode);

        int[] r = EmulatorCore.lookupRom(d.gameCode);
        if (r != null && r.length >= 3) {
            d.tblHit = r[0] != 0;
            d.tblRomSize = r[1] & 0xFFFFFFFFL;
            d.tblSaveType = r[2];
        }
        return d;
    }

    /** 内核会用的存档类型（表命中用表，否则 8KB EEPROM）。 */
    int effectiveSaveType() {
        return tblHit && tblSaveType >= 0 ? tblSaveType : 2;
    }

    /** 头校验结论：空 = 通过。与 native 的 headerProblem 同规则。 */
    String headerProblem() {
        if (size < 0x1000) return "文件小于 4KB，不是 NDS ROM";
        if (size > 512L * 1024 * 1024) return "文件超过 512MB，超过 NDS ROM 上限";
        if (arm9Off < 0x200) return String.format("ARM9 偏移异常（0x%X < 0x200）", arm9Off);
        if (arm9Off + arm9Size > size)
            return String.format("ARM9 段越界（0x%X + 0x%X > 文件 0x%X）", arm9Off, arm9Size, size);
        if (arm7Off < 0x200) return String.format("ARM7 偏移异常（0x%X < 0x200）", arm7Off);
        if (arm7Off + arm7Size > size)
            return String.format("ARM7 段越界（0x%X + 0x%X > 文件 0x%X）", arm7Off, arm7Size, size);
        return "";
    }

    /** 补齐到 2 的幂后的字节数（melonDS 的 PadToPowerOf2 目标）。 */
    long paddedSize() {
        long n = 1;
        while (n < size && n < (1L << 31)) n <<= 1;
        return n;
    }

    /** 人读的报告（可复制给开发者）。 */
    String report(int overrideSaveType, boolean forceLoad) {
        StringBuilder b = new StringBuilder();
        b.append("文件：").append(fmtSize(size)).append('\n');
        b.append("标题：").append(title.isEmpty() ? "（空）" : title).append('\n');
        b.append("GameCode：").append(gameCode.isEmpty() ? "（空）" : gameCode)
                .append("　Maker：").append(makerCode).append('\n');
        b.append("单元码：").append(String.format("0x%02X", unitCode))
                .append(dsi ? "（DSi）" : "（NDS）")
                .append(homebrew ? "　homebrew" : "").append('\n');
        b.append("头里的 ROM 大小：").append(fmtSize(romSizeField)).append('\n');
        b.append("ARM9：off 0x").append(Long.toHexString(arm9Off)).append(" + 0x")
                .append(Long.toHexString(arm9Size)).append('\n');
        b.append("ARM7：off 0x").append(Long.toHexString(arm7Off)).append(" + 0x")
                .append(Long.toHexString(arm7Size)).append('\n');
        b.append("补齐后：").append(fmtSize(paddedSize())).append('\n');

        String hp = headerProblem();
        b.append("头校验：").append(hp.isEmpty() ? "通过" : "不过 —— " + hp).append('\n');

        b.append("兼容表：");
        if (tblHit) {
            b.append("命中（表里 ROM ").append(fmtSize(tblRomSize))
                    .append("，存档 ").append(saveName(tblSaveType)).append("）\n");
        } else {
            b.append("没有这个 GameCode → 存档类型落到默认 8KB EEPROM\n");
            b.append("  （汉化版沿用日版 code 时最常见；卡在存档/读档就先试 FLASH 512KB）\n");
        }

        int use = overrideSaveType >= 0 ? overrideSaveType : effectiveSaveType();
        b.append("实际使用：").append(saveName(use))
                .append(overrideSaveType >= 0 ? "（手动指定）" : "").append('\n');
        b.append("强制载入：").append(forceLoad ? "开（头校验不过也继续）" : "关").append('\n');

        if (tblHit && tblRomSize > 0 && tblRomSize != size && tblRomSize != paddedSize()) {
            b.append("⚠ 表里登记的大小与文件不一致，可能是 trim 过或缺数据的 dump\n");
        }
        return b.toString();
    }

    static String saveName(int type) {
        if (type < 0 || type >= SAVE_NAMES.length) return "未知(" + type + ")";
        long len = SAVE_LEN[type];
        return SAVE_NAMES[type] + (len > 0 ? " / " + fmtSize(len) : "");
    }

    static String fmtSize(long bytes) {
        if (bytes <= 0) return "0";
        if (bytes % (1024 * 1024) == 0) return (bytes / (1024 * 1024)) + "MB";
        if (bytes >= 1024 * 1024) return String.format("%.1fMB", bytes / 1048576.0);
        if (bytes >= 1024) return String.format("%.1fKB", bytes / 1024.0);
        return bytes + "B";
    }

    /** 12 字节标题这类字段：截到第一个 0，非可打印字符换成 '?'。 */
    private static String text(byte[] b, int off, int len) {
        StringBuilder s = new StringBuilder();
        for (int i = off; i < off + len && i < b.length; i++) {
            int c = b[i] & 0xFF;
            if (c == 0) break;
            s.append(c >= 0x20 && c < 0x7F ? (char) c : '?');
        }
        return s.toString().trim();
    }

    private static int u8(byte[] b, int off) {
        return off < b.length ? (b[off] & 0xFF) : 0;
    }

    private static long u32(byte[] b, int off) {
        if (off + 3 >= b.length) return 0;
        return ((long) (b[off] & 0xFF))
                | ((long) (b[off + 1] & 0xFF) << 8)
                | ((long) (b[off + 2] & 0xFF) << 16)
                | ((long) (b[off + 3] & 0xFF) << 24);
    }

    private RomDiag() {}
}
