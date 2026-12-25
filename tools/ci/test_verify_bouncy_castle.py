#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
import contextlib
import io
import tempfile
import unittest
from pathlib import Path

from test_verify_sora_numbers import apk, dex
from verify_bouncy_castle import KALYNA, KALYNA_TABLE, PARTS, REMOVED, main, removed_parts, verify

KALYNA_CODE = bytes.fromhex(KALYNA_TABLE[1])
# Names that stay in the real app.
LEFT = ['DSTU7564:I', 'dstu7564mac_256:I', 'Zuc:I', 'GOST3411-2012-256:I',
        'a(Lorg/bouncycastle/crypto/digests/GOST3411_2012_256Digest;)V']
# What the DEX files of the real app contain of each part once every class has another name.
RENAMED = {'PhotonBeetle': 'Photon-Beetle AEAD', 'Elephant': 'Elephant 160 AEAD', 'GIFT-COFB': 'GIFT-COFB AEAD',
           'Kupyna': 'DSTU7564Mac', 'ZUC': 'Zuc-128', 'Streebog': 'STREEBOG-256'}


class VerifyBouncyCastleTest(unittest.TestCase):
    def assert_rejected(self, message, classes, code=b'', **options):
        with self.assertRaisesRegex(ValueError, message):
            verify(apk(dex({KALYNA: ['a:I'], **classes}) + KALYNA_CODE + code), **options)

    def test_accepts_the_names_that_stay(self):
        with contextlib.redirect_stdout(io.StringIO()) as output:
            verify(apk(dex({KALYNA: LEFT}) + KALYNA_CODE, dex({'Lzuc;': ['$r8$lambda$OyQ-p50LyalEpdMqaZuc1frezuc:I']})))
        self.assertIn('Verified', output.getvalue())

    def test_rejects_every_listed_class(self):
        parts = removed_parts(REMOVED.read_text())
        self.assertEqual(65, sum(map(len, parts.values())))
        self.assertEqual(list(PARTS), list(parts))
        for part, classes in parts.items():
            for name in classes:
                self.assert_rejected(f'{part}: class', {f'L{name};': ['a:I']})

    def test_rejects_a_part_in_another_package(self):
        for part, classes in removed_parts(REMOVED.read_text()).items():
            with self.subTest(part):
                self.assert_rejected(f"{part}: 'Lmoved/", {f'Lmoved/{classes[0].split("/")[-1]};': ['a:I']})

    def test_rejects_a_renamed_part_by_its_texts(self):
        for part, text in RENAMED.items():
            with self.subTest(part):
                self.assert_rejected(f'{part}: ', {'La;': [f'{text}:I']})

    def test_rejects_a_renamed_part_by_its_tables(self):
        for part in ('PhotonBeetle', 'Elephant', 'ZUC', 'Streebog'):
            for size, table in PARTS[part].tables:
                with self.subTest(part, table=table):
                    self.assert_rejected(f'{part}: table', {'La;': ['a:I']}, bytes.fromhex(table))

    def test_finds_a_byte_table_that_became_an_int_table(self):
        size, table = PARTS['ZUC'].tables[0]
        code = b''.join(bytes([number, 0, 0, 0]) for number in bytes.fromhex(table))
        self.assert_rejected('ZUC: table', {'La;': ['a:I']}, code)

    def test_a_part_can_be_put_back(self):
        removed = removed_parts(REMOVED.read_text())
        code = bytes.fromhex(PARTS['ZUC'].tables[0][1])
        self.assert_rejected('ZUC', {'Lorg/bouncycastle/crypto/engines/Zuc128Engine;': ['a:I']}, code, removed=removed)
        del removed['ZUC']
        with contextlib.redirect_stdout(io.StringIO()):
            verify(apk(dex({KALYNA: LEFT, 'Lorg/bouncycastle/crypto/engines/Zuc128Engine;': ['a:I']})
                       + KALYNA_CODE + code), removed)

    def test_rejects_an_app_in_which_the_searches_find_nothing(self):
        for content in (dex({'La;': ['a:I']}) + KALYNA_CODE, dex({KALYNA: ['a:I']})):
            with self.assertRaisesRegex(ValueError, 'Cannot find Kalyna'):
                verify(apk(content))

    def test_takes_the_directory_that_gradle_writes(self):
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaisesRegex(ValueError, 'No APK'):
                main(directory)
            Path(directory, 'app-debug.apk').write_bytes(apk(dex({KALYNA: LEFT}) + KALYNA_CODE).getvalue())
            with contextlib.redirect_stdout(io.StringIO()) as output:
                main(directory)
        self.assertIn('Verified', output.getvalue())


if __name__ == '__main__':
    unittest.main()
