#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Reject an APK whose signing block carries the Android Gradle plugin's dependency list.

Layout: https://source.android.com/docs/security/features/apksigning/v2#apk-signing-block
"""
import struct
import sys

DEPENDENCIES = 0x504b4453
MAGIC = b'APK Sig Block 42'


def block_ids(data):
    end = data.rfind(b'PK\x05\x06')
    if end < 0 or end + 22 > len(data) or end + 22 + struct.unpack_from('<H', data, end + 20)[0] != len(data):
        raise ValueError('No ZIP end record')
    directory = struct.unpack_from('<I', data, end + 16)[0]
    # The block sits just before the central directory: size, pairs, size again, magic.
    if directory > end or directory < 32 or data[directory - 16:directory] != MAGIC:
        raise ValueError('No APK signing block')
    size = struct.unpack_from('<Q', data, directory - 24)[0]
    start = directory - size - 8
    if size < 24 or start < 0 or struct.unpack_from('<Q', data, start)[0] != size:
        raise ValueError('Malformed APK signing block')
    ids, position, limit = [], start + 8, directory - 24
    while position < limit:
        if limit - position < 12:
            raise ValueError('Malformed APK signing block entry')
        length, identifier = struct.unpack_from('<QI', data, position)
        if length < 4 or length > limit - position - 8:
            raise ValueError('Malformed APK signing block entry')
        ids.append(identifier)
        position += 8 + length
    return ids


def verify(data):
    ids = block_ids(data)
    if DEPENDENCIES in ids:
        raise ValueError(f'Dependency list 0x{DEPENDENCIES:08x} is in the APK signing block')
    print('APK signing block entries: ' + ', '.join(f'0x{i:08x}' for i in ids))


if __name__ == '__main__':
    with open(sys.argv[1], 'rb') as apk:
        verify(apk.read())
