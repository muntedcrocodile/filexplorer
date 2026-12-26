#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Check that signing changed nothing: same files, same bytes, still aligned.

    verify_signed_contents.py UNSIGNED_APK SIGNED_APK

The build job checked the unsigned APK. This shows that its checks hold for the signed one.
apksigner drops directory entries, so those are ignored.
"""
import struct
import sys
import zipfile


def data_offset(apk, entry):
    # The local header has its own name and extra lengths, which may differ from the directory's.
    apk.fp.seek(entry.header_offset)
    header = apk.fp.read(30)
    if len(header) != 30 or header[:4] != b'PK\x03\x04':
        raise ValueError(f'{entry.filename}: no local header')
    name, extra = struct.unpack_from('<HH', header, 26)
    return entry.header_offset + 30 + name + extra


def files(apk):
    entries = [entry for entry in apk.infolist() if not entry.is_dir()]
    names = [entry.filename for entry in entries]
    if len(names) != len(set(names)):
        raise ValueError('An APK holds two files with one name')
    return {entry.filename: entry for entry in entries}


def verify(unsigned_path, signed_path):
    with zipfile.ZipFile(unsigned_path) as unsigned, zipfile.ZipFile(signed_path) as signed:
        before, after = files(unsigned), files(signed)
        if not before or before.keys() != after.keys():
            raise ValueError('The signed APK does not hold the same files')
        for name, entry in after.items():
            if entry.compress_type != before[name].compress_type or signed.read(entry) != unsigned.read(before[name]):
                raise ValueError(f'{name}: changed by signing')
            if entry.compress_type == zipfile.ZIP_STORED:
                alignment = 16384 if name.endswith('.so') else 4
                if data_offset(signed, entry) % alignment:
                    raise ValueError(f'{name}: not aligned to {alignment} bytes')
    print(f'{len(after)} files are the same as in the unsigned APK')


if __name__ == '__main__':
    verify(sys.argv[1], sys.argv[2])
