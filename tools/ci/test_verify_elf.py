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

    def package(self, *alignments):
        library = self.apk.with_suffix('.so')
        with zipfile.ZipFile(self.apk, 'w', compression=zipfile.ZIP_DEFLATED) as apk:
            for i, align in enumerate(alignments):
                subprocess.run([self.bin / 'aarch64-linux-android35-clang', '-x', 'c', '-', '-shared',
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

    def test_rejects_empty_archive(self):
        self.package()
        with self.assertRaisesRegex(ValueError, 'No native libraries'):
            verify(self.apk, self.bin / 'llvm-readelf')
