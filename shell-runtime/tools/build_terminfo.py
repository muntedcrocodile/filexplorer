#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Compile the app's own description of its terminal, for programs such as less and vim.

Output (ignored by Git, consumed by the :shell-runtime Gradle module):
  build/terminfo/assets/filexplorer-shell/terminfo/x/xterm-256color

  build_terminfo.py            build if missing or out of date
  build_terminfo.py --fetch    download the source of the compiler, ncurses, only
"""
import hashlib, json, shutil, sys
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import authored_terminfo as authored  # noqa: E402
import common as base  # noqa: E402

SOURCE = 'ncurses-6.6.tar.gz'


def recipe():
    files = [Path(__file__), Path(base.__file__), Path(authored.__file__), authored.verify_source(), authored.LOCK]
    return hashlib.sha256(json.dumps([base.sha(p) for p in files]).encode()).hexdigest()


def build():
    out, work, stamp = base.BUILD / 'terminfo', base.BUILD / 'terminfo-work', recipe()
    if base.current(out, stamp):
        print('The terminal description is up to date')
        return
    if work.exists():
        shutil.rmtree(work)
    work.mkdir(parents=True)
    # The compiler runs here and is not packaged. It checks its result against selection.json.
    tools, stage = authored.host_tools(base.fetch(SOURCE), work), work / 'bundle'
    shutil.copytree(tools / 'compiled', stage / 'assets/filexplorer-shell/terminfo')
    base.finish(stage, out, stamp)
    shutil.rmtree(work)
    print('Built the terminal description')


if __name__ == '__main__':
    if sys.argv[1:] == ['--fetch']:
        base.fetch(SOURCE)
    elif sys.argv[1:]:
        raise SystemExit(__doc__)
    else:
        build()
