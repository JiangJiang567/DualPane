#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成 DualPane 的 PS1 自检镜像（自制内容，无任何版权素材）。

产物：
  dp-ps1-selftest.bin   MODE2/2352 单轨 CD 镜像
  dp-ps1-selftest.cue   指向上面那个 bin

盘里只有两个文件：
  SYSTEM.CNF   BOOT = cdrom:\\MAIN.EXE;1
  MAIN.EXE     PS-EXE，程序只做一件事：用 GP0 把绘图区填成纯蓝，然后死循环。

为什么自己写：PS1 没有「ROM」概念，跑什么都要一张 CD 镜像 + BIOS。机身没有 PS1 素材，
只有自检镜像才能把「内核能不能起、能不能出画」和「某款游戏兼容性」这两件事分开。

ISO9660 是最小实现：PVD + 终止符 + 两条 path table + 一个 root 目录 + 两个文件。
ECC/EDC 全部填 0——PCSX-ReARMed 的 cdriso 读 MODE2/Form1 时只取 24..2072 这 2048 字节，
不做校验，所以这里不花时间算 EDC。
"""

import os
import struct

SECTOR = 2352
DATA = 2048

# ---------------- MIPS 小程序 ----------------
# GP0 = 0x1F801810
CODE = [
    0x3C081F80,  # lui  t0, 0x1F80
    0x35081810,  # ori  t0, t0, 0x1810      t0 = GP0
    0x3C09E300,  # lui  t1, 0xE300
    0xAD090000,  # sw   t1, 0(t0)           绘图区左上 (0,0)
    0x3C09E4DF,  # lui  t1, 0xE4DF
    0x3529027F,  # ori  t1, t1, 0x027F      绘图区右下 (639,479)
    0xAD090000,  # sw   t1, 0(t0)
    0x3C09E500,  # lui  t1, 0xE500
    0xAD090000,  # sw   t1, 0(t0)           绘图偏移 (0,0)
    0x3C0902FF,  # lui  t1, 0x02FF
    0xAD090000,  # sw   t1, 0(t0)           填充矩形，颜色 0xFF0000（PSX 色字是 BGR → 纯蓝）
    0x00000000,  # nop  (XY = 0,0)
    0xAD090000,  # sw   zero, 0(t0)
    0x3C0901E0,  # lui  t1, 0x01E0
    0x35290280,  # ori  t1, t1, 0x0280      WH = 640x480
    0xAD090000,  # sw   t1, 0(t0)
]
LOOP_INDEX = len(CODE)
CODE.append(0x08000000)  # j loop（地址回填）
CODE.append(0x00000000)  # nop

T_ADDR = 0x80010000
# 【0.1.303 坑】PCSX 的 loadExeFromCd 用 `for (t_size; t_size & ~2047; )` 拷贝正文，
# t_size < 2048 时一次都不拷，RAM 里全是 0 → PC 跑飞 → "game crash @f000xxxx"。
# 真实游戏的 EXE 都大于 2 KB 所以没人踩到；这里补 NOP 到 2048 字节。
PAD_TO = 2048
target = (T_ADDR + LOOP_INDEX * 4) >> 2
CODE[LOOP_INDEX] = 0x08000000 | (target & 0x03FFFFFF)
TEXT = b"".join(struct.pack("<I", w) for w in CODE)
assert len(TEXT) <= PAD_TO
TEXT = TEXT.ljust(PAD_TO, b"\x00")


def psx_exe(text, t_addr=T_ADDR, entry=T_ADDR):
    """PS-EXE：2048 字节头 + 正文（按 2048 对齐）。"""
    h = bytearray(2048)
    h[0:8] = b"PS-X EXE"
    struct.pack_into("<I", h, 0x10, entry)
    struct.pack_into("<I", h, 0x14, 0)          # GP
    struct.pack_into("<I", h, 0x18, t_addr)
    struct.pack_into("<I", h, 0x1C, len(text))
    struct.pack_into("<I", h, 0x30, 0x801FFFF0)  # SP
    struct.pack_into("<I", h, 0x34, 0)
    # 0x4C 起是 32 字节厂商标识区。注意别写成 34 字节切片：切片赋值长度不同会
    # 增减 bytearray 长度，导致正文起点偏移、CPU 读出非法指令（NI）。
    tag = b"Sony Computer Entertainment Inc."
    assert len(tag) == 0x20
    h[0x4C:0x4C + 0x20] = tag
    body = bytes(h) + text
    assert len(h) == 2048, "PS-EXE 头必须正好 2048 字节"
    if len(body) % 2048:
        body += b"\x00" * (2048 - len(body) % 2048)
    return body


# ---------------- ISO9660 最小实现 ----------------
def _both16(v):
    return struct.pack("<H", v) + struct.pack(">H", v)


def _both32(v):
    return struct.pack("<I", v) + struct.pack(">I", v)


def dir_record(name: bytes, lba: int, size: int, is_dir=False):
    """ISO9660 目录记录。name 为 b'\\x00'（.）/ b'\\x01'（..）/ 带 ;1 的 ASCII。"""
    rec_len = 33 + len(name)
    if rec_len % 2:
        rec_len += 1
    b = bytearray(rec_len)
    b[0] = rec_len
    b[2:6] = _both32(lba)[:4]        # extent（LE 4）
    b[6:10] = _both32(lba)[4:]       # extent（BE 4）
    b[10:14] = struct.pack("<I", size)
    b[14:18] = struct.pack(">I", size)
    b[25] = 0x02 if is_dir else 0x00
    b[28:32] = _both16(1)            # volume seq（both-endian 16 = 4 字节，占 28..31）
    b[32] = len(name)
    b[33:33 + len(name)] = name
    return bytes(b)


def build_iso(files):
    """files: [(name, bytes)]，返回 (iso_bytes, 每个文件 LBA)。"""
    # 布局：16 PVD / 17 终止符 / 18 L-path / 19 M-path / 20 root dir / 21.. 文件
    root_lba = 20
    data_lba = 21
    placed = []
    lba = data_lba
    for name, blob in files:
        placed.append((name, blob, lba))
        lba += max(1, (len(blob) + DATA - 1) // DATA)

    # root 目录
    root = bytearray()
    root += dir_record(b"\x00", root_lba, DATA, True)
    root += dir_record(b"\x01", root_lba, DATA, True)
    for name, blob, flba in placed:
        root += dir_record(name.encode("ascii"), flba, len(blob), False)
    root = bytes(root).ljust(DATA, b"\x00")

    # PVD
    pvd = bytearray(DATA)
    pvd[0] = 1
    pvd[1:6] = b"CD001"
    pvd[6] = 1
    pvd[8:40] = b"DUALPANE".ljust(32, b" ")          # system id
    pvd[40:72] = b"DUALPANE PS1 SELFTEST".ljust(32, b" ")
    pvd[80:88] = _both32(lba)                          # volume space size
    pvd[120:124] = _both16(1)                          # volume set size
    pvd[124:128] = _both16(1)                          # volume seq number
    pvd[128:132] = _both16(DATA)                       # logical block size
    pvd[132:140] = _both32(10)                         # path table size
    pvd[140:144] = struct.pack("<I", 18)               # L path table lba
    pvd[148:152] = struct.pack(">I", 19)               # M path table lba
    pvd[156:156 + 34] = dir_record(b"\x00", root_lba, DATA, True)
    pvd[881] = 1                                       # 文件结构版本

    # path table：只有根，10 字节
    pt = bytearray(10)
    pt[0] = 1
    pt[2:6] = struct.pack("<I", root_lba)
    pt[6:8] = _both16(1)
    pt[8] = 0

    term = bytearray(DATA)
    term[0] = 255
    term[1:6] = b"CD001"
    term[6] = 1

    # license 区：真实 PS 盘 LBA 4-15 放 Sony 授权数据，CheckCdrom 只在 LBA 4 的
    # 数据区偏移 60 处比对区域名（"of America" / "Inc." / "Euro pe"）来决定 NTSC-U/J/PAL。
    # 自检盘伪造这一段，让内核日志干净且区域判定为 NTSC-U（帧率 59.94）。
    lic = bytearray(DATA)
    lic[0:20] = b"DUALPANE SELFTEST LI"
    lic[60:60 + 10] = b"of America"

    # path table 必须整块 2048 字节，否则后面所有扇区在文件里前移，PVD 之后的布局全错
    pt_sec = bytes(pt).ljust(DATA, b"\x00")

    sectors = [b"\x00" * DATA] * 4 + [bytes(lic)] + [b"\x00" * DATA] * 11
    sectors += [bytes(pvd), bytes(term), pt_sec, pt_sec, root]
    for name, blob, flba in placed:
        padded = blob + b"\x00" * ((DATA - len(blob) % DATA) % DATA)
        for i in range(0, len(padded), DATA):
            sectors.append(padded[i:i + DATA])
    return sectors


def to_mode2(sectors):
    """2048 数据 → 2352 MODE2/Form1 扇区（ECC/EDC 留 0，PCSX 不校验）。"""
    out = bytearray()
    for i, sec in enumerate(sectors):
        assert len(sec) == DATA, "sector %d 长度 %d，应为 %d" % (i, len(sec), DATA)
        sync = b"\x00" + b"\xff" * 10 + b"\x00"
        lba = i + 150
        msf = bytes([(lba // 4500) % 100, (lba // 75) % 60, lba % 75])
        msf = bytes([((b // 10) << 4) | (b % 10) for b in msf])
        out += sync + msf + b"\x02"
        out += b"\x00\x00\x08\x00\x00\x00\x08\x00"     # subheader
        out += sec
        out += b"\x00" * (SECTOR - 24 - DATA)
    return bytes(out)


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    cnf = b"BOOT = cdrom:\\MAIN.EXE;1\r\nTCB = 4\r\nEVENT = 10\r\nSTACK = 801FFF00\r\n"
    exe = psx_exe(TEXT)
    sectors = build_iso([("SYSTEM.CNF;1", cnf), ("MAIN.EXE;1", exe)])
    img = to_mode2(sectors)

    bin_path = os.path.join(here, "dp-ps1-selftest.bin")
    cue_path = os.path.join(here, "dp-ps1-selftest.cue")
    with open(bin_path, "wb") as f:
        f.write(img)
    with open(cue_path, "w", encoding="ascii", newline="\r\n") as f:
        f.write('FILE "dp-ps1-selftest.bin" BINARY\n')
        f.write("  TRACK 01 MODE2/2352\n")
        f.write("    INDEX 01 00:00:00\n")
    print("bin", len(img), "bytes,", len(sectors), "sectors")
    print("exe", len(exe), "bytes; text", len(TEXT), "bytes")


if __name__ == "__main__":
    main()
