#!/usr/bin/env python3
"""Patch ELF PT_LOAD p_align to 16384 for 16KB page devices."""
import struct
import sys

PAGE = 0x4000
PT_LOAD = 1


def align_so(path: str) -> None:
    with open(path, "r+b") as f:
        data = bytearray(f.read())
    if data[:4] != b"\x7fELF":
        raise SystemExit(f"not ELF: {path}")
    ei_class = data[4]
    if ei_class != 2:
        raise SystemExit("only ELF64 supported")
    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize = struct.unpack_from("<H", data, 54)[0]
    e_phnum = struct.unpack_from("<H", data, 56)[0]
    changed = 0
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type = struct.unpack_from("<I", data, off)[0]
        if p_type != PT_LOAD:
            continue
        align_off = off + 48
        cur = struct.unpack_from("<Q", data, align_off)[0]
        if cur < PAGE:
            struct.pack_into("<Q", data, align_off, PAGE)
            changed += 1
    if changed:
        with open(path, "wb") as f:
            f.write(data)
    print(f"aligned {path}: {changed} PT_LOAD segment(s)")


if __name__ == "__main__":
    for arg in sys.argv[1:]:
        align_so(arg)
