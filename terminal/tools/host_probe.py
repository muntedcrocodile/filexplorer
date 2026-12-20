#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Keep even setsid() jobs inside a disposable Linux test's cleanup boundary."""
import ctypes
import os
from pathlib import Path
import signal
import subprocess
import sys
import time

children = Path('/proc/thread-self/children')
children.read_text()  # Require enumeration before starting the fixture.
libc = ctypes.CDLL(None, use_errno=True)
if libc.prctl(36, 1, 0, 0, 0):  # PR_SET_CHILD_SUBREAPER
    raise OSError(ctypes.get_errno(), 'subreaper')

cancelled = False


def cancel(*_):
    global cancelled
    cancelled = True


signal.signal(signal.SIGTERM, cancel)
child = subprocess.Popen(sys.argv[1:])
try:
    while not cancelled:
        try:
            sys.exit(child.wait(timeout=0.1))
        except subprocess.TimeoutExpired:
            pass
    sys.exit(124)
finally:
    # Only signal unreaped direct children, then repeat for jobs adopted
    # when their parents exit. No other waiter can recycle these PIDs.
    deadline = time.monotonic() + 5
    while True:
        try:
            pid, _ = os.waitpid(-1, os.WNOHANG)
        except ChildProcessError:
            break
        if pid:
            continue
        if time.monotonic() >= deadline:
            raise TimeoutError(f'unreaped children: {children.read_text()}')
        for owned in children.read_text().split():
            os.kill(int(owned), signal.SIGKILL)
        time.sleep(0.01)
