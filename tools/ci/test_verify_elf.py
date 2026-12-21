# SPDX-License-Identifier: AGPL-3.0-or-later
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile

from verify_elf import verify


class ElfTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.apk = Path(directory.name) / 'test.apk'
        self.bin = Path(os.environ['ANDROID_HOME']) / 'ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin'

    def package(self, *alignments, target='aarch64'):
        library = self.apk.with_suffix('.so')
        with zipfile.ZipFile(self.apk, 'w', compression=zipfile.ZIP_DEFLATED) as apk:
            for i, align in enumerate(alignments):
                subprocess.run([self.bin / f'{target}-linux-android35-clang', '-x', 'c', '-', '-shared',
                                '-nostdlib', f'-Wl,-z,max-page-size={align}', '-o', library],
                               input=b'int function(void) { return 42; }', check=True)
                apk.write(library, f'lib/arm64-v8a/lib{i}.so')

    def test_accepts_16k_and_larger(self):
        self.package(16384, 65536)
        verify(self.apk, self.bin / 'llvm-readelf')

    def test_rejects_later_4k_library(self):
        self.package(16384, 4096)
        with self.assertRaisesRegex(ValueError, 'lib1.so: invalid 16 KiB'):
            verify(self.apk, self.bin / 'llvm-readelf')

    def test_rejects_aligned_x86_64_under_arm64_path(self):
        self.package(16384, target='x86_64')
        with self.assertRaisesRegex(ValueError, 'lib0.so: expected ARM64 ELF'):
            verify(self.apk, self.bin / 'llvm-readelf')

    def test_requires_64_bit_little_endian_identification(self):
        for ident in (b'\x7fELF\x01\x01', b'\x7fELF\x02\x02'):
            with self.subTest(ident=ident):
                with zipfile.ZipFile(self.apk, 'w') as apk:
                    apk.writestr('lib/arm64-v8a/lib0.so', ident)
                with self.assertRaisesRegex(ValueError, 'lib0.so: expected 64-bit little-endian ELF'):
                    verify(self.apk, self.bin / 'llvm-readelf')

    def test_rejects_empty_archive(self):
        self.package()
        with self.assertRaisesRegex(ValueError, 'No native libraries'):
            verify(self.apk, self.bin / 'llvm-readelf')
