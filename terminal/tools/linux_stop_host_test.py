#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Stopping the Linux shell must stop everything that was started in it.

    python3 shell-runtime/tools/build_linux.py --host FOLDER
    python3 terminal/tools/linux_stop_host_test.py FOLDER

Does what the app's guardian process does: it adopts orphans, ends PRoot, then ends what it adopted.
"""
import ctypes, os, signal, subprocess, sys, tempfile, time
from pathlib import Path

folder = Path(sys.argv[1]).resolve()
system = folder / 'system'
if not system.is_dir():
    system.mkdir()
    subprocess.run(['tar', 'xf', folder / 'system.tar', '-C', system], check=True)
assert ctypes.CDLL(None).prctl(36, 1, 0, 0, 0) == 0  # PR_SET_CHILD_SUBREAPER
SCRIPT = 'sleep 7001 & setsid sleep 7002 & (nohup setsid sh -c "trap : TERM HUP INT; sleep 7003; sleep 7003" >/dev/null 2>&1 &); echo up; '


def children():
    return [int(p) for p in Path('/proc/thread-self/children').read_text().split()]


def running():
    found = []
    for process in Path('/proc').glob('[0-9]*'):
        try:
            words = (process / 'cmdline').read_bytes().split(b'\0')
        except OSError:
            continue
        found += [w.decode() for w in words if w in (b'7001', b'7002', b'7003')]
    return sorted(set(found))


for how, last in (('the shell ends', 'exit 3'), ('PRoot is killed', 'sleep 7001')):
    with tempfile.TemporaryDirectory() as temp:
        env = {'PATH': '/bin:/usr/bin', 'PROOT_LOADER': str(folder / 'proot_loader'), 'PROOT_TMP_DIR': temp}
        shell = subprocess.Popen([folder / 'proot', '-0', '--link2symlink', '--kill-on-exit', '-r', system, '-b', '/dev', '-b', '/proc',
                                  '/bin/sh', '-c', SCRIPT + 'sleep 1; ' + last], env=env, stdout=subprocess.PIPE)
        assert shell.stdout.readline() == b'up\n'
        time.sleep(0.5)
        assert running() == ['7001', '7002', '7003'], running()
        if last.startswith('sleep'):
            time.sleep(1.5)
            shell.send_signal(signal.SIGKILL)
        code = shell.wait(20)
        time.sleep(1)
        assert not running(), f'{how}: running without PRoot: {running()}'
        deadline = time.monotonic() + 10
        while (left := children()) and time.monotonic() < deadline:
            for pid in left:
                os.kill(pid, signal.SIGKILL)
                os.waitpid(pid, 0)
        assert not running(), f'{how}: still running: {running()}'
        assert code == (3 if last == 'exit 3' else -9), code
        print(f'PASS  {how}: nothing is left')
