# SPDX-License-Identifier: AGPL-3.0-or-later
import io
import json
import unittest
import zipfile

from verify_notices import LICENSE, verify


class NoticesTest(unittest.TestCase):
    def apk(self, final_notice, licence=LICENSE.read_bytes()):
        apk = io.BytesIO()
        with zipfile.ZipFile(apk, 'w') as archive:
            index = [dict(name='A', summary='First', files=['notices/a'], modules=[]),
                     dict(name='B', summary='Second', files=['notices/a', 'other/b'], modules=[])]
            archive.writestr('assets/notices/index.json', json.dumps(index))
            archive.writestr('assets/notices/a', 'Notice A')
            if licence is not None:
                archive.writestr('assets/notices/AGPL-3.0.txt', licence)
            if final_notice is not None:
                archive.writestr('assets/other/b', final_notice)
        return apk

    def test_all_members_present(self):
        verify(self.apk('Notice B'))

    def test_missing_licence_of_the_app(self):
        with self.assertRaisesRegex(KeyError, 'AGPL-3.0.txt'):
            verify(self.apk('Notice B', licence=None))

    def test_other_licence_text(self):
        with self.assertRaisesRegex(ValueError, 'LICENSE'):
            verify(self.apk('Notice B', licence=LICENSE.read_bytes() + b' '))

    def test_missing_nested_member(self):
        with self.assertRaisesRegex(KeyError, 'assets/other/b'):
            verify(self.apk(None))

    def test_empty_nested_member(self):
        with self.assertRaisesRegex(ValueError, 'assets/other/b'):
            verify(self.apk(''))

    def test_whitespace_only_nested_member(self):
        with self.assertRaisesRegex(ValueError, 'assets/other/b'):
            verify(self.apk(' \t\n\u2003'))

    def test_invalid_utf8_nested_member(self):
        with self.assertRaises(UnicodeDecodeError):
            verify(self.apk(b'\xff'))
