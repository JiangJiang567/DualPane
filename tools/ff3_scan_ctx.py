"""在 ARM9 代码段里扫「谁读写 ctx+0xc4/c8/cc/d0」，把音频环形缓冲的协议摸清楚。

用法：python ff3_scan_ctx.py [起始(hex)] [结束(hex)] [偏移列表,逗号分隔]
"""
import struct
import sys
import capstone

ROM = r"D:\BaiduNetdisk\download\ff3x\最终幻想3.nds"
LO = int(sys.argv[1], 16) if len(sys.argv) > 1 else 0x0206C000
HI = int(sys.argv[2], 16) if len(sys.argv) > 2 else 0x0206F000
OFFS = (sys.argv[3].split(',') if len(sys.argv) > 3 else ['c4', 'c8', 'cc', 'd0'])
REGNAMES = ('sl', 'r10', 'fp', 'r11')

f = open(ROM, 'rb')
hdr = f.read(0x1000)
arm9_rom = struct.unpack_from('<I', hdr, 0x20)[0]
arm9_ram = struct.unpack_from('<I', hdr, 0x28)[0]
arm9_size = struct.unpack_from('<I', hdr, 0x2C)[0]
f.seek(arm9_rom)
arm9 = f.read(arm9_size)

md = capstone.Cs(capstone.CS_ARCH_ARM, capstone.CS_MODE_ARM)
code = arm9[LO - arm9_ram:HI - arm9_ram]

for ins in md.disasm(code, LO):
    t = ins.op_str
    if '[' not in t:
        continue
    for rn in REGNAMES:
        for off in OFFS:
            if ('[%s, #0x%s]' % (rn, off)) in t or ('[%s, #%d]' % (rn, int(off, 16))) in t:
                print('%08X  %-6s %s' % (ins.address, ins.mnemonic, t))
                break
        else:
            continue
        break
