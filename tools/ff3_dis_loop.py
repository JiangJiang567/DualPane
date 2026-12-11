import struct, capstone

PATH = r'D:\BaiduNetdisk\download\ff3x\最终幻想3.nds'
f = open(PATH, 'rb')
hdr = f.read(0x1000)
arm9_rom = struct.unpack_from('<I', hdr, 0x20)[0]
arm9_ram = struct.unpack_from('<I', hdr, 0x28)[0]
arm9_size = struct.unpack_from('<I', hdr, 0x2C)[0]
f.seek(arm9_rom)
arm9 = f.read(arm9_size)
print('arm9 ram=0x%08X size=0x%X' % (arm9_ram, arm9_size))

md = capstone.Cs(capstone.CS_ARCH_ARM, capstone.CS_MODE_ARM)
md.detail = True

def u32(addr):
    off = addr - arm9_ram
    if 0 <= off < len(arm9) - 4:
        return struct.unpack_from('<I', arm9, off)[0]
    return None

def dis(a0, a1):
    off = a0 - arm9_ram
    code = arm9[off:off + (a1 - a0)]
    for ins in md.disasm(code, a0):
        note = ''
        # 解 PC 相对 ldr 的字面量
        for op in ins.operands:
            if op.type == capstone.arm.ARM_OP_MEM and op.mem.base == capstone.arm.ARM_REG_PC:
                lit = ins.address + 8 + op.mem.disp
                v = u32(lit)
                note = '   ; [0x%08X] = 0x%08X' % (lit, v if v is not None else 0)
        print('0x%08X: %-8s %s%s' % (ins.address, ins.mnemonic, ins.op_str, note))

dis(0x0206DF80, 0x0206DFD0)   # 回调
print('=' * 60)
dis(0x0206E5A0, 0x0206E660)   # 自旋点所在函数
