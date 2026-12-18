#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
生成 DualPane 的 MD 自检 ROM（4KB，纯自研，无版权素材）。

用途：主机 native 的 Genesis Plus GX 刚接进来时，手边不一定有 MD 游戏。
这个 ROM 只做三件事，跑起来就能一眼看出内核是否正常：
  1. 68000 复位 + 向量表正确（SP/PC 没跑飞）；
  2. VDP 寄存器与 CRAM 写入正常（整屏纯色，不是黑屏）；
  3. 帧循环在跑（背景色在蓝和红之间来回变）。

跑通就说明「前端 ↔ 内核 ↔ 帧输出」整条链路是通的；不正常则分得清是
内核没载入（黑屏且无日志）还是渲染错（有画面但颜色/尺寸不对）。
"""

import struct
import sys

HERE = __file__.rsplit("\\", 1)[0] if "\\" in __file__ else "."
OUT = sys.argv[1] if len(sys.argv) > 1 else (HERE + "\\dp-md-selftest.bin")

ROM_SIZE = 0x1000          # 4 KB，全部 pad 成 0xFF（空 ROM 区惯例）
rom = bytearray(b"\xFF" * ROM_SIZE)


def w(addr, data):
    rom[addr:addr + len(data)] = data


def ascii_pad(s, n):
    b = s.encode("ascii")
    assert len(b) <= n, (s, len(b), n)
    return b + b" " * (n - len(b))


# ---------- 向量表 ----------
# 0x00 初始 SP，0x04 初始 PC，其余 30 个异常向量一律指向入口，避免跑飞。
w(0x00, struct.pack(">I", 0x00FF0000))
w(0x04, struct.pack(">I", 0x00000200))
for i in range(2, 32):
    w(i * 4, struct.pack(">I", 0x00000200))

# ---------- 卡带头 ----------
w(0x100, ascii_pad("SEGA MEGA DRIVE ", 16))
w(0x110, ascii_pad("(C)DP  2026.DEC", 16))
w(0x120, ascii_pad("DUALPANE MD SELF TEST", 48))          # 国内名
w(0x150, ascii_pad("DUALPANE MD SELF TEST", 48))          # 海外名
w(0x180, ascii_pad("GM DP 00000-00", 14))                 # 序列号
w(0x18E, struct.pack(">H", 0))                            # 校验和（不校验）
w(0x190, ascii_pad("J", 16))                              # IO 支持
w(0x1A0, struct.pack(">II", 0x00000000, ROM_SIZE - 1))    # ROM 起止
w(0x1A8, struct.pack(">II", 0x00FF0000, 0x00FFFFFF))      # RAM 起止
w(0x1B0, b"\x00" * 12)                                    # 无 SRAM
w(0x1B8, ascii_pad("", 12))                               # 无 modem
w(0x1C8, ascii_pad("", 40))                               # 备注
w(0x1F0, ascii_pad("JUE", 16))                            # 地区：日美欧

# ---------- 入口代码（0x200）----------
code = bytearray()
code += b"\x46\xFC\x27\x00"                     # move.w  #$2700,sr      关中断

for reg, val in [
    (0x00, 0x04),      # reg0: 关行中断
    (0x0F, 0x02),      # reg15: 自动增量 2
    (0x0C, 0x81),      # reg12: 40 列，无隔行
    (0x02, 0x30),      # reg2: 图层 A = 0xC000
    (0x04, 0x07),      # reg4: 图层 B = 0xE000
    (0x07, 0x00),      # reg7: 背景色 = 调色板 0 号
]:
    code += b"\x33\xFC" + struct.pack(">H", 0x8000 | (reg << 8) | val) + b"\x00\xC0\x00\x04"

# CRAM 地址必须用 32 位写：高 16 位的 bit7-6 是 CD1/CD0（10 = CRAM 写），
# 写成两次 16 位字会变成 CD=00 → 落进 VRAM，屏幕就是全黑（第一版本踩过）。
CRAM_ADDR0 = b"\x23\xFC\xC0\x00\x00\x00\x00\xC0\x00\x04"

code += CRAM_ADDR0                             # 控制端口：CRAM 写，地址 0
code += b"\x33\xFC\x0E\x00\x00\xC0\x00\x00"     # 数据端口：0x0E00 = 纯蓝
code += b"\x33\xFC\x81\x44\x00\xC0\x00\x04"     # reg1 = 0x44：开显示 + 开 VINT
code += b"\x32\x3C\x0E\x00"                     # move.w  #$0E00,d1

loop_at = 0x200 + len(code)
code += CRAM_ADDR0                             # 控制端口：CRAM 地址 0
code += b"\x33\xC1\x00\xC0\x00\x00"             # 数据端口：写 d1
code += b"\x0A\x41\x0E\x00"                     # eori.w  #$0E00,d1（蓝 ↔ 红）
code += b"\x34\x3C\xFF\xFF"                     # move.w  #$FFFF,d2
code += b"\x51\xCA\xFF\xFE"                     # dbra    d2,*（延时）
bra_at = 0x200 + len(code)
code += b"\x60\x00"                             # bra.s   loop（位移下面回填）

disp = loop_at - (bra_at + 2)
assert -128 <= disp <= 127, disp
code[bra_at - 0x200 + 1] = disp & 0xFF

w(0x200, bytes(code))

# ---------- 校验和（Genesis 规范：从 0x200 起按字累加）----------
s = 0
for i in range(0x200, ROM_SIZE, 2):
    s = (s + struct.unpack(">H", rom[i:i + 2])[0]) & 0xFFFF
w(0x18E, struct.pack(">H", s))

with open(OUT, "wb") as f:
    f.write(rom)

print("wrote %s  %d bytes  entry=0x200  loop=0x%03X  bra=%02X  sum=%04X"
      % (OUT, len(rom), loop_at, disp & 0xFF, s))
