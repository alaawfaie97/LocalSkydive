#!/usr/bin/env python3
"""Check 16 KB page-size compatibility of native libs in an APK or a directory.

Rules (Android 15+ / 16 KB devices, matching NativeLibraryHelper.checkAlignment):
  * every ELF64 AArch64 (e_machine=0xB7) loaded by the Android linker must have
    all PT_LOAD segments with p_align >= 0x4000 and p_offset % p_align == p_vaddr % p_align;
  * GNU_RELRO (if present) sharing its RW LOAD must either end on a 16 KB boundary
    or occupy the whole remainder of that LOAD segment.
Non-AArch64 ELF files (e.g. Hexagon DSP ELF32 skels, e_machine=0xA4) are not loaded
by the Android dynamic linker and are reported as SKIP.

Usage: python check_16kb_alignment.py <apk | dir-with-*.so>
Exit code 0 = all AArch64 libs compliant.
"""
import glob
import os
import struct
import sys
import zipfile

PT_LOAD = 1
PT_GNU_RELRO = 0x6474E552
EM_AARCH64 = 0xB7
PAGE_16K = 0x4000


def parse_elf(data):
    if data[:4] != b'\x7fELF':
        return None
    cls, endian = data[4], data[5]
    end = '<' if endian == 1 else '>'
    if cls == 2:
        machine = struct.unpack_from(end + 'H', data, 0x12)[0]
        phoff = struct.unpack_from(end + 'Q', data, 0x20)[0]
        phentsize, phnum = struct.unpack_from(end + 'HH', data, 0x36)
        phdrs = []
        for i in range(phnum):
            off = phoff + i * phentsize
            p_type, p_flags = struct.unpack_from(end + 'II', data, off)
            p_offset, p_vaddr, _paddr, p_filesz, p_memsz, p_align = struct.unpack_from(
                end + 'QQQQQQ', data, off + 8)
            phdrs.append((p_type, p_offset, p_vaddr, p_filesz, p_memsz, p_align))
        return 'ELF64', machine, phdrs
    if cls == 1:
        machine = struct.unpack_from(end + 'H', data, 0x12)[0]
        phoff = struct.unpack_from(end + 'I', data, 0x1C)[0]
        phentsize, phnum = struct.unpack_from(end + 'HH', data, 0x2A)
        phdrs = []
        for i in range(phnum):
            off = phoff + i * phentsize
            p_type, p_offset, p_vaddr, _paddr, p_filesz, p_memsz, p_flags, p_align = struct.unpack_from(
                end + 'IIIIIIII', data, off)
            phdrs.append((p_type, p_offset, p_vaddr, p_filesz, p_memsz, p_align))
        return 'ELF32', machine, phdrs
    return None


def check_elf(name, data):
    parsed = parse_elf(data)
    if not parsed:
        return 'SKIP', 'not ELF'
    cls, machine, phdrs = parsed
    if cls != 'ELF64' or machine != EM_AARCH64:
        return 'SKIP', '%s machine=0x%x (not AArch64 / not loaded by Android linker)' % (cls, machine)
    loads = [p for p in phdrs if p[0] == PT_LOAD]
    if not loads:
        return 'FAIL', 'no PT_LOAD segments'
    bad = []
    for (_t, off, vaddr, _fs, _ms, align) in loads:
        if align < PAGE_16K or (align and off % align != vaddr % align):
            bad.append('LOAD off=0x%x vaddr=0x%x align=0x%x' % (off, vaddr, align))
    relros = [p for p in phdrs if p[0] == PT_GNU_RELRO]
    for (_t, _off, vaddr, _fs, memsz, _align) in relros:
        end = vaddr + memsz
        # RELRO is fine if 16 KB aligned OR it occupies the whole remainder of its LOAD.
        in_load = [l for l in loads if l[2] <= vaddr < l[2] + l[4]]
        suffix_ok = any(l[2] + l[4] == end for l in in_load)
        if end % PAGE_16K != 0 and not suffix_ok:
            bad.append('RELRO end=0x%x not 16 KB aligned' % end)
    aligns = sorted(set(p[5] for p in loads))
    if bad:
        return 'FAIL', '; '.join(bad)
    return 'ALIGNED', 'LOAD=%d align=%s' % (len(loads), ','.join(hex(a) for a in aligns))


def iter_targets(path):
    if os.path.isdir(path):
        for p in sorted(glob.glob(os.path.join(path, '*.so'))):
            yield os.path.basename(p), open(p, 'rb').read()
        return
    with zipfile.ZipFile(path) as z:
        for info in z.infolist():
            if info.filename.startswith('lib/') and info.filename.endswith('.so'):
                yield info.filename, z.read(info.filename)


def main():
    if len(sys.argv) != 2:
        print(__doc__)
        return 2
    path = sys.argv[1]
    failed = 0
    counted = 0
    skipped = 0
    for name, data in iter_targets(path):
        state, detail = check_elf(name, data)
        print('%-6s %-52s %s' % (state, name, detail))
        if state == 'FAIL':
            failed += 1
        elif state == 'SKIP':
            skipped += 1
        else:
            counted += 1
    print('SUMMARY: aligned=%d failed=%d skipped=%d' % (counted, failed, skipped))
    return 1 if failed else 0


if __name__ == '__main__':
    sys.exit(main())
