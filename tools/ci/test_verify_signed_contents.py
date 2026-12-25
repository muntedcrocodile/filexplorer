# SPDX-License-Identifier: AGPL-3.0-or-later
import contextlib
import io
from pathlib import Path
import tempfile
import unittest
import zipfile

from verify_signed_contents import verify

FILES = {'classes.dex': b'code', 'lib/arm64-v8a/libx.so': b'\x7fELF'}


class SignedContentsTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.unsigned = self.apk('unsigned', FILES)

    def apk(self, name, files, align=True):
        path = self.root / name
        with zipfile.ZipFile(path, 'w') as archive:
            for member, data in files.items():
                info = zipfile.ZipInfo(member)
                if align:
                    unit = 16384 if member.endswith('.so') else 4
                    start = archive.fp.tell() + 30 + len(member) + 4
                    # One extra field of zeros moves the data to the next boundary.
                    padding = -start % unit
                    info.extra = b'\xfe\xca' + padding.to_bytes(2, 'little') + bytes(padding)
                archive.writestr(info, data)
        return path

    def check(self, signed):
        with contextlib.redirect_stdout(io.StringIO()):
            verify(self.unsigned, signed)

    def test_same_files_pass(self):
        self.check(self.apk('same', FILES))

    def test_directory_entries_are_ignored(self):
        self.check(self.apk('directories', {'lib/': b'', **FILES}))

    def test_differences_fail(self):
        cases = {
            'changed': {**FILES, 'classes.dex': b'evil'},
            'added': {**FILES, 'classes2.dex': b'evil'},
            'removed': {'classes.dex': b'code'},
        }
        for name, files in cases.items():
            with self.subTest(name), self.assertRaises(ValueError):
                self.check(self.apk(name, files))

    def test_lost_alignment_fails(self):
        with self.assertRaisesRegex(ValueError, 'aligned'):
            self.check(self.apk('unaligned', FILES, align=False))


if __name__ == '__main__':
    unittest.main()
