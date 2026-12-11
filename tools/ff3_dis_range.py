# -*- coding: utf-8 -*-
# 反汇编 FF3 arm9 镜像里任意区间（自动标注 PC 相对字面量）
# 用法: python ff3_dis_range.py 0x02055480 0x020554D0
import struct, sys, capstone

ROM = r"D:\BaiduNetdisk\download\ff3x\最终幻想3.nds"
start = int(sys.argv[1], 16)
end = int(sys.argv[2], 16)

with open(ROM, 'rb') as f:
    f.seek(0)
    head = f.read(0x1000)
    a9off, a9entry, a9ram, a9size = struct.unpack('<IIII', head[0x20:0x30])
    f.seek(0x4000)
    code = f.read(a9size)

md = capstone.Cs(capstone.CS_ARCH_ARM, capstone.CS_MODE_ARM)
md.detail = True
off0 = start - a9ram
off1 = end - a9ram
n = off0
while n < off1:
    got = False
    for ins in md.disasm(code[n:n + 4], start + (n - off0)):
        line = "  %08X  %-8s %s" % (ins.address, ins.mnemonic, ins.op_str)
        # PC 相对字面量：算出目标地址，方便对照内存
        if ins.mnemonic in ('ldr', 'ldrb', 'str') and ins.operands and ins.operands[0].type == 1:
            try:
                mem = ins.operands[-1]
                if mem.type == 3 and mem.mem.base == capstone.arm.ARM_REG_PC:
                    target = (ins.address + 8 + mem.mem.disp) & 0xFFFFFFFF
                    line += "        ; [%08X]" % target
            except Exception:
                pass
        print(line)
        got = True
    n += 4
