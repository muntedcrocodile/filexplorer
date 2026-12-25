#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Check that an APK has FileXplorer's replacement for Sora Editor's Numbers class.

The original has the same name, so this compares the members of the class as well.
The build also compares SHA-256 hashes before the class is converted to DEX: see
buildSrc/src/main/java/dev/muntedcrocodile/filexplorer/buildlogic/VerifySoraNumbers.java.
"""
import re
import struct
import sys
import zipfile

NAME = 'Lio/github/rosemoe/sora/util/Numbers;'
# Every member of app/src/main/java/io/github/rosemoe/sora/util/Numbers.java. Only the replacement
# has the marker field. proguard-rules.pro keeps all members of this package.
MEMBERS = sorted([
    'FILEXPLORER_REPLACEMENT:Z', '<init>()V', 'stringSize(I)I', 'getChars(II[C)V', 'clearBit(II)I', 'coerceIn(III)I',
])


class Dex:
    """Just enough of the DEX format to list the members of a class.

    https://source.android.com/docs/core/runtime/dex-format
    """

    def __init__(self, data):
        # Version 041 puts several DEX files in one container, which this does not read.
        if not re.fullmatch(rb'dex\n0(3[5-9]|40)\0', data[:8]):
            raise ValueError(f'Unsupported DEX version: {data[:8]!r}')
        self.data = data
        (self.strings, self.types, self.protos, self.fields, self.methods,
         self.class_count, self.classes) = struct.unpack_from('<4xI4xI4xI4xI4xIII', data, 56)

    def uint(self, offset):
        return struct.unpack_from('<I', self.data, offset)[0]

    def uleb(self, offset):
        value = shift = 0
        while True:
            byte = self.data[offset]
            offset += 1
            value |= (byte & 0x7f) << shift
            shift += 7
            if byte < 0x80:
                return value, offset

    def string(self, index):
        _, start = self.uleb(self.uint(self.strings + 4 * index))
        return self.data[start:self.data.index(b'\0', start)].decode('utf-8', 'surrogatepass')

    def type(self, index):
        return self.string(self.uint(self.types + 4 * index))

    def field(self, index):
        _, kind, name = struct.unpack_from('<HHI', self.data, self.fields + 8 * index)
        return f'{self.string(name)}:{self.type(kind)}'

    def method(self, index):
        _, proto, name = struct.unpack_from('<HHI', self.data, self.methods + 8 * index)
        _, result, parameters = struct.unpack_from('<III', self.data, self.protos + 12 * proto)
        types = struct.unpack_from(f'<{self.uint(parameters)}H', self.data, parameters + 4) if parameters else ()
        return f'{self.string(name)}({"".join(map(self.type, types))}){self.type(result)}'

    def definitions(self, name):
        """The member list of each definition of the class."""
        for offset in range(self.classes, self.classes + 32 * self.class_count, 32):
            if self.type(self.uint(offset)) == name:
                yield self.members(self.uint(offset + 24))

    def members(self, offset):
        if not offset:
            return []
        counts = []
        for _ in range(4):
            count, offset = self.uleb(offset)
            counts.append(count)
        found = []
        # Static fields, instance fields, direct methods, virtual methods. Indexes are stored as differences.
        for count, describe, values in zip(counts, (self.field, self.field, self.method, self.method), (1, 1, 2, 2)):
            index = 0
            for _ in range(count):
                step, offset = self.uleb(offset)
                index += step
                for _ in range(values):  # access flags, and the code offset of a method
                    _, offset = self.uleb(offset)
                found.append(describe(index))
        return sorted(found)


def verify(apk):
    with zipfile.ZipFile(apk) as archive:
        files = [name for name in archive.namelist() if re.fullmatch(r'classes\d*\.dex', name)]
        found = [members for name in files for members in Dex(archive.read(name)).definitions(NAME)]
    if len(found) != 1:
        raise ValueError(f'Expected one {NAME} in {len(files)} DEX files, found {len(found)}')
    if found[0] != MEMBERS:
        # Do not print the members: whoever maintains the replacement must not see the original.
        raise ValueError(f'{NAME} is not FileXplorer\'s replacement')
    print(f'Verified FileXplorer\'s replacement for {NAME}')


if __name__ == '__main__':
    verify(sys.argv[1])
