"""从 .cia / .3ds / .cci 里抽出 NCCH 的 exeFS .code（以及 exheader 的关键字段）。

用法:
  python dp3ds_extract_code.py <rom> <outdir>

输出:
  <outdir>/code.bin     可执行段原始字节（VA 基准见打印出来的 text_addr）
  <outdir>/exheader.bin
"""
import sys, os, struct

def find_ncch(data):
    cands = []
    pos = 0
    while True:
        pos = data.find(b'NCCH', pos)
        if pos < 0:
            break
        base = pos - 0x100
        if base >= 0 and data[pos:pos+4] == b'NCCH' and base not in cands:
            cands.append(base)
        pos += 4
    return cands

def parse_ncch(data, base):
    magic = data[base+0x100:base+0x104]
    if magic != b'NCCH':
        return None
    content_size = struct.unpack('<I', data[base+0x104:base+0x108])[0] * 16
    partition_id = struct.unpack('<Q', data[base+0x108:base+0x110])[0]
    exhdr_size = struct.unpack('<I', data[base+0x180:base+0x184])[0] * 16
    flags = data[base+0x184:base+0x18C]
    exefs_off = struct.unpack('<I', data[base+0x18C:base+0x190])[0] * 16
    exefs_size = struct.unpack('<I', data[base+0x190:base+0x194])[0] * 16
    exhdr_off = 0x200
    return dict(base=base, content_size=content_size, partition_id=partition_id,
                flags=flags, exefs_off=exefs_off, exefs_size=exefs_size,
                exhdr_off=exhdr_off, exhdr_size=exhdr_size)

def read_exefs_item(data, ncch, name):
    start = ncch['base'] + ncch['exefs_off']
    # exeFS: 头 0x200 —— 8 个条目 (name 8, offset u32, size u32)，偏移相对 exeFS 起点
    for i in range(8):
        ent = start + i * 16
        nm = data[ent:ent+8].rstrip(b'\x00')
        off = struct.unpack('<I', data[ent+8:ent+12])[0]
        size = struct.unpack('<I', data[ent+12:ent+16])[0]
        if nm == name.encode():
            return data[start+off:start+off+size]
    return None

def main():
    rom, outdir = sys.argv[1], sys.argv[2]
    data = open(rom, 'rb').read()
    os.makedirs(outdir, exist_ok=True)
    cands = find_ncch(data)
    print('NCCH 候选:', [hex(c) for c in cands[:8]])
    if not cands:
        print('没找到 NCCH，可能是 .3ds(CCI) —— 用整段第 0x100 起当 NCCH 试一次')
        cands = [0]
    ncch = parse_ncch(data, cands[0])
    if not ncch:
        print('候选位置不是 NCCH 头')
        return
    print('flags=', ncch['flags'].hex(), 'exefs_off=', hex(ncch['exefs_off']),
          'exefs_size=', hex(ncch['exefs_size']),
          'exhdr_off=', hex(ncch['exhdr_off']), 'exhdr_size=', hex(ncch['exhdr_size']))
    exhdr = data[ncch['base']+ncch['exhdr_off']: ncch['base']+ncch['exhdr_off']+ncch['exhdr_size']]
    if exhdr:
        open(os.path.join(outdir, 'exheader.bin'), 'wb').write(exhdr)
        # CodeSetInfo 在 exheader + 0x200：name[8] flags u32 stack u16 pad u16
        # 然后 text: addr u32 / size u32 / memory_size u32 ...
        csi = exhdr[0x200:0x200+0x40]
        name = csi[0:8].rstrip(b'\x00').decode('ascii', 'ignore')
        text_addr, text_size, text_mem = struct.unpack('<III', csi[0x10:0x1C])
        ro_addr, ro_size, ro_mem = struct.unpack('<III', csi[0x1C:0x28])
        data_addr, data_size, data_mem = struct.unpack('<III', csi[0x28:0x34])
        bss_addr, bss_size = struct.unpack('<II', csi[0x34:0x3C])
        print(f'程序名={name}')
        print(f'text: 地址 {text_addr:08X} 大小 {text_size:X} 内存 {text_mem:X}')
        print(f'ro  : 地址 {ro_addr:08X} 大小 {ro_size:X} 内存 {ro_mem:X}')
        print(f'data: 地址 {data_addr:08X} 大小 {data_size:X} 内存 {data_mem:X}')
        print(f'bss : 地址 {bss_addr:08X} 大小 {bss_size:X}')
    code = read_exefs_item(data, ncch, '.code')
    if code:
        path = os.path.join(outdir, 'code.bin')
        open(path, 'wb').write(code)
        print('已写出', path, len(code), '字节')
    else:
        print('exeFS 里没有 .code')

main()
