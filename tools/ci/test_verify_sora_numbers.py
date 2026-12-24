#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
import contextlib
import io
import struct
import unittest
import zipfile

from verify_sora_numbers import MEMBERS, NAME, verify

OTHER = 'Lexample/Other;'


def dex(classes, version=b'039'):
    """A DEX file with only the tables that the check reads. Takes {class: ['name:type', 'name(types)result']}."""
    strings, types, protos, fields, methods, definitions = [], [], [], [], [], []

    def index(table, value):
        if value not in table:
            table.append(value)
        return table.index(value)

    def type_index(name):
        return index(types, index(strings, name))

    for name, members in classes.items():
        owner = type_index(name)
        field_ids, method_ids = [], []
        for member in members:
            if '(' in member:
                label, rest = member.split('(')
                parameters, result = rest.split(')')
                parameters = parameters.replace('[C', 'c')
                kinds = tuple(type_index('[C' if p == 'c' else p) for p in parameters)
                proto = index(protos, (type_index(result), kinds))
                method_ids.append(index(methods, (owner, proto, index(strings, label))))
            else:
                label, kind = member.split(':')
                field_ids.append(index(fields, (owner, type_index(kind), index(strings, label))))
        definitions.append((owner, field_ids, method_ids))

    sizes = [(strings, 4), (types, 4), (protos, 12), (fields, 8), (methods, 8), (definitions, 32)]
    offsets, position = [], 112
    for table, size in sizes:
        offsets.append(position)
        position += size * len(table)
    data = bytearray()

    def store(content):
        start = position + len(data)
        data.extend(content)
        return start

    body = b''.join(struct.pack('<I', store(bytes([len(s)]) + s.encode() + b'\0')) for s in strings)
    body += b''.join(struct.pack('<I', s) for s in types)
    for result, kinds in protos:
        listed = store(struct.pack(f'<I{len(kinds)}H', len(kinds), *kinds)) if kinds else 0
        body += struct.pack('<III', 0, result, listed)
    body += b''.join(struct.pack('<HHI', *f) for f in fields) + b''.join(struct.pack('<HHI', *m) for m in methods)
    for owner, field_ids, method_ids in definitions:
        content = bytearray([len(field_ids), 0, len(method_ids), 0])
        for ids, tail in ((sorted(field_ids), b'\x18'), (sorted(method_ids), b'\x09\x80\x01')):
            for previous, current in zip([0] + ids, ids):
                content += bytes([current - previous]) + tail
        body += struct.pack('<8I', owner, 1, 0, 0, 0, 0, store(content), 0)
    tables = b''.join(struct.pack('<II', len(table), offset) for (table, _), offset in zip(sizes, offsets))
    header = b'dex\n' + version + b'\0' + bytes(48) + tables + bytes(8)
    return header + body + bytes(data)


def apk(*files):
    archive = io.BytesIO()
    with zipfile.ZipFile(archive, 'w') as out:
        for number, content in enumerate(files, 1):
            out.writestr(f'classes{number if number > 1 else ""}.dex', content)
    return archive


class VerifySoraNumbersTest(unittest.TestCase):
    def assert_rejected(self, message, *files):
        with self.assertRaisesRegex(ValueError, message):
            verify(apk(*files))

    def test_accepts_the_replacement_in_any_dex_file(self):
        with contextlib.redirect_stdout(io.StringIO()) as output:
            verify(apk(dex({OTHER: ['a:I', 'b(I)V']}), dex({OTHER: ['c()V'], NAME: MEMBERS})))
        self.assertIn('Verified', output.getvalue())

    def test_rejects_a_class_without_the_marker(self):
        self.assert_rejected('not FileXplorer', dex({NAME: [m for m in MEMBERS if 'REPLACEMENT' not in m]}))

    def test_rejects_extra_and_missing_members(self):
        self.assert_rejected('not FileXplorer', dex({NAME: MEMBERS + ['more(I)I']}))
        self.assert_rejected('not FileXplorer', dex({NAME: MEMBERS[:-1]}))
        self.assert_rejected('not FileXplorer', dex({NAME: []}))

    def test_rejects_no_class_and_two_classes(self):
        self.assert_rejected('found 0', dex({OTHER: MEMBERS}))
        self.assert_rejected('found 2', dex({NAME: MEMBERS}), dex({NAME: MEMBERS}))
        self.assert_rejected('found 0')

    def test_rejects_a_dex_version_it_cannot_read(self):
        self.assert_rejected('Unsupported DEX version', dex({NAME: MEMBERS}, version=b'041'))


if __name__ == '__main__':
    unittest.main()
