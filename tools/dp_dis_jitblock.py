"""把设备端 dump 出来的 JIT 块（native AArch64 代码）反汇编，用于定位 FF3 卡死的编错点。

用法：python dp_dis_jitblock.py <jitblock.bin> [guest起始地址(hex)] [字节数]
文件格式：每块 16 字节头（guest起始 / 指令数 / 长度 / 入口地址）+ 512 字节代码。
"""
import sys
import capstone

PATH = sys.argv[1]
ONLY = int(sys.argv[2], 16) if len(sys.argv) > 2 else None
NBYTES = int(sys.argv[3]) if len(sys.argv) > 3 else 512

md = capstone.Cs(capstone.CS_ARCH_ARM64, capstone.CS_MODE_ARM)
md.detail = False

data = open(PATH, 'rb').read()
REC = 16 + 512
for off in range(0, len(data), REC):
    start, num, ln, entry = (
        int.from_bytes(data[off + 0:off + 4], 'little'),
        int.from_bytes(data[off + 4:off + 8], 'little'),
        int.from_bytes(data[off + 8:off + 12], 'little'),
        int.from_bytes(data[off + 12:off + 16], 'little'))
    code = data[off + 16:off + 16 + min(ln, NBYTES)]
    if ONLY is not None and start != ONLY:
        continue
    print('=' * 100)
    print('guest 起始 = %08X  指令数=%d  入口=%08X  代码 %d 字节' % (start, num, entry, len(code)))
    for i, ins in enumerate(md.disasm(code, 0)):
        print('  +%03X  %08x  %-8s %s' % (i * 4, ins.address, ins.mnemonic, ins.op_str))
