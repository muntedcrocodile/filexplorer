#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Build a host PTY test executable from the same pinned zsh and module list."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'shell-runtime/tools'))
from build_zsh import fetch, select_modules, unpack

with tempfile.TemporaryDirectory() as work:
    source = Path(work) / 'zsh'
    unpack(fetch('zsh-5.9.2.tar.xz'), source)
    subprocess.run(['./configure', '--disable-dynamic', '--disable-dynamic-nss',
                    '--disable-gdbm', '--disable-pcre', '--enable-multibyte',
                    '--enable-etcdir=/nonexistent', '--enable-fndir=/nonexistent/functions'],
                   cwd=source, check=True)
    select_modules(source / 'config.modules')
    subprocess.run(['make', '-j2', 'all'], cwd=source, check=True)
    shutil.copy(source / 'Src/zsh', sys.argv[1])
