#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""模拟 PCSX 的 CheckCdrom 流程，验证自检镜像的 ISO 结构是否可被认出。

PCSX 的语义（libpcsxcore/cdriso.c + misc.c）：
  扇区 2352 → cdbuffer；ISOgetBuffer 返回 cdbuffer+12；
  buf+12 即用户数据起点（= 原始扇区偏移 24）。
"""
import sys

SECTOR = 2352
DATA_OFF = 24
DATA = 2048


def user_data(img, lba):
    base = lba * SECTOR
    return img[base + DATA_OFF: base + DATA_OFF + DATA]


def both32(b):
    le = int.from_bytes(b[0:4], "little")
    be = int.from_bytes(b[4:8], "big")
    return le, be


def parse_rec(buf, off):
    ln = buf[off]
    if ln == 0:
        return None
    le, be = both32(buf[off + 2:off + 10])
    size_le = int.from_bytes(buf[off + 10:off + 14], "little")
    flags = buf[off + 25]
    nlen = buf[off + 32]
    name = buf[off + 33: off + 33 + nlen]
    return dict(len=ln, lba_le=le, lba_be=be, size=size_le, flags=flags,
                nlen=nlen, name=name)


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else "dp-ps1-selftest.bin"
    img = open(path, "rb").read()
    total = len(img) // SECTOR
    print("sectors:", total)

    sb = img[0:12]
    print("sector0 sync ok:", sb[0] == 0 and all(x == 0xFF for x in sb[1:11]))

    pvd = user_data(img, 16)
    print("PVD type/ident:", pvd[0], pvd[1:6])
    root = parse_rec(pvd, 156)
    print("root rec:", root)
    lba = root["lba_le"]
    print("root lba =", lba, "be matches:", root["lba_le"] == root["lba_be"])

    rd = user_data(img, lba)
    off = 0
    found = {}
    while off < DATA:
        rec = parse_rec(rd, off)
        if rec is None:
            break
        raw = rec["name"]
        label = "<dot>" if raw == b"\x00" else "<dotdot>" if raw == b"\x01" else raw.decode("ascii", "replace")
        print(f"  rec off={off} len={rec['len']} name={label} flags=0x{rec['flags']:02x} "
              f"lba={rec['lba_le']} size={rec['size']}")
        found[label] = rec
        off += rec["len"]

    for want in ("SYSTEM.CNF;1", "MAIN.EXE;1"):
        rec = found.get(want)
        if not rec:
            print("MISSING", want)
            continue
        body = user_data(img, rec["lba_le"])[: rec["size"]]
        print(want, "head:", body[:64])


if __name__ == "__main__":
    main()
