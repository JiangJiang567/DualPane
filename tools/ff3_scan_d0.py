# -*- coding: utf-8 -*-
# 在 FF3 的 arm9 镜像里找 ctx 字段（默认 0xd0）的读写点，用来判断那个「等待开关」是谁、按什么条件写的。
# 用法: python ff3_scan_d0.py [偏移hex]   默认 0xd0
import struct, sys, capstone

ROM = r"D:\BaiduNetdisk\download\ff3x\最终幻想3.nds"
OFF = int(sys.argv[1], 16) if len(sys.argv) > 1 else 0xD0

with open(ROM, 'rb') as f:
    f.seek(0)
    head = f.read(0x1000)
    # NDS 头在文件 0 处：0x20 ARM9 ROM 偏移 / 0x24 ARM9 入口 / 0x28 ARM9 RAM 基址 / 0x2C ARM9 尺寸
    a9off, a9entry, a9ram, a9size = struct.unpack('<IIII', head[0x20:0x30])
    f.seek(0x4000)
    code = f.read(a9size)

base = a9ram
md = capstone.Cs(capstone.CS_ARCH_ARM, capstone.CS_MODE_ARM)
md.detail = True

hits = []
# 按 4 字节步进反汇编，避免 illegal 字节把整段打断
for off in range(0, min(len(code), 0x100000) - 4, 4):
    for ins in md.disasm(code[off:off + 4], base + off):
        m = ins.mnemonic
        if not (m.startswith('ldr') or m.startswith('str') or m.startswith('ldrb') or m.startswith('strb')):
            continue
        ops = ins.operands
        if len(ops) < 2:
            continue
        mem = ops[1]
        if mem.type != 3:   # ARM_OP_MEM
            continue
        rb = ins.reg_name(mem.mem.base)
        if rb not in ('sl', 'r10', 'fp', 'r11'):
            continue
        if mem.mem.disp != OFF:
            continue
        hits.append((ins.address, m, ins.op_str))

print("arm9: rom=0x%X entry=0x%08X ram=0x%08X  size=0x%X" % (a9off, a9entry, a9ram, len(code)))
print("字段 [ctx+0x%02X] 命中 %d 处:" % (OFF, len(hits)))
for a, m, o in hits:
    print("  %08X  %-6s %s" % (a, m, o))
