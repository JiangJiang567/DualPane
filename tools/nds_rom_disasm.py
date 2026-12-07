import sys, struct, capstone

path = r'D:\BaiduNetdisk\download\ff3x\最终幻想3.nds'
f = open(path, 'rb')
hdr = f.read(0x1000)
title = hdr[0:12].decode('ascii', 'replace').strip('\0 ')
gcode = hdr[0x0C:0x10].decode('ascii', 'replace')
arm9_rom = struct.unpack_from('<I', hdr, 0x20)[0]
arm9_entry = struct.unpack_from('<I', hdr, 0x24)[0]
arm9_ram = struct.unpack_from('<I', hdr, 0x28)[0]
arm9_size = struct.unpack_from('<I', hdr, 0x2C)[0]
arm7_rom = struct.unpack_from('<I', hdr, 0x30)[0]
arm7_entry = struct.unpack_from('<I', hdr, 0x34)[0]
arm7_ram = struct.unpack_from('<I', hdr, 0x38)[0]
arm7_size = struct.unpack_from('<I', hdr, 0x3C)[0]
print(f'title={title!r} gamecode={gcode}')
print(f'ARM9 rom=0x{arm9_rom:08X} entry=0x{arm9_entry:08X} ram=0x{arm9_ram:08X} size={arm9_size}')
print(f'ARM7 rom=0x{arm7_rom:08X} entry=0x{arm7_entry:08X} ram=0x{arm7_ram:08X} size={arm7_size}')
f.seek(0, 2); print('filesize', f.tell())

def blob(rom_off, size):
    f.seek(rom_off); return f.read(size)

arm9 = blob(arm9_rom, arm9_size)
arm7 = blob(arm7_rom, arm7_size)

# 期望在 0x02036908 看到 E59F2058
for addr in (0x02036908, 0x02036904):
    off = addr - arm9_ram
    w = struct.unpack_from('<I', arm9, off)[0]
    print(f'check 0x{addr:08X} -> {w:08X}')

md = capstone.Cs(capstone.CS_ARCH_ARM, capstone.CS_MODE_ARM)
md.detail = True

def dis(addr, n=40, back=0):
    off = addr - arm9_ram - back
    base = addr - back
    print('='*70)
    print(f'---- 0x{base:08X} (ARM9 blob off 0x{off:X}) ----')
    code = arm9[off:off + 4 * n]
    for ins in md.disasm(code, base):
        extra = ''
        if ins.mnemonic == 'ldr' or ins.mnemonic == 'str':
            extra = '   ; ' + ins.op_str
        print(f'0x{ins.address:08X}: {ins.mnemonic:<8} {ins.op_str}{extra}')

for a in (0x02036908, 0x0206E5F0):
    dis(a, 40, 32)
