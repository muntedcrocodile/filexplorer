#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Check the extracted ELF layout independently of APK entry compression/alignment.

The libraries we compile must also be free of debug sections, build IDs and the checkout path.
"""
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile


OURS = ('libfilexplorer_pty.so', 'libfilexplorer_zsh.so', 'libfilexplorer_fish.so', 'libfilexplorer_atuin.so',
        'libfilexplorer_proot.so', 'libfilexplorer_proot_loader.so')


def verify(apk, readelf, checkout):
    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory() as temp:
        members = [m for m in archive.infolist() if m.filename.endswith('.so')]
        if not members:
            raise ValueError('No native libraries')
        library = Path(temp) / 'library.so'
        for member in members:
            with archive.open(member) as src, library.open('wb') as dest:
                # ELF magic followed by EI_CLASS (ELFCLASS64) and EI_DATA (ELFDATA2LSB).
                ident = src.read(6)
                if ident != b'\x7fELF\x02\x01':
                    raise ValueError(f'{member.filename}: expected 64-bit little-endian ELF')
                dest.write(ident)
                shutil.copyfileobj(src, dest)
            headers = subprocess.check_output([readelf, '-h', '-lW', library], text=True)
            if not any(line.split() == ['Machine:', 'AArch64'] for line in headers.splitlines()):
                raise ValueError(f'{member.filename}: expected ARM64 ELF')
            loads = [line.split() for line in headers.splitlines() if line.lstrip().startswith('LOAD ')]
            if not loads:
                raise ValueError(f'{member.filename}: missing PT_LOAD')
            for segment in loads:
                align = int(segment[-1], 0)
                if (align < 16384 or align & (align - 1)
                        or (int(segment[1], 0) - int(segment[2], 0)) % align):
                    raise ValueError(f'{member.filename}: invalid 16 KiB PT_LOAD layout: {segment}')
            if Path(member.filename).name in OURS:
                sections = subprocess.check_output([readelf, '-SW', library], text=True)
                debug = sorted(set(re.findall(r'\.z?debug_\w+', sections)))
                if debug:
                    raise ValueError(f'{member.filename}: not stripped: {", ".join(debug)}')
                if '.note.gnu.build-id' in sections:
                    raise ValueError(f'{member.filename}: contains a build ID')
                if os.fsencode(checkout) in library.read_bytes():
                    raise ValueError(f'{member.filename}: contains the checkout path {checkout}')
            print(f'{member.filename}: {len(loads)} aligned PT_LOAD segments')


if __name__ == '__main__':
    llvm = Path(os.environ['ANDROID_HOME']) / 'ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64'
    verify(sys.argv[1], llvm / 'bin/llvm-readelf', Path(__file__).resolve().parents[2])
