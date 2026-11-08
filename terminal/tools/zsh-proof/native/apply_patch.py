#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Apply test-only patch to caller-owned pristine pinned source, never a live app."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys

here=Path(__file__).resolve().parent
root=Path(sys.argv[1]).resolve(strict=True)
lock=json.loads((here/'source-lock.json').read_text())
patch=here/'0001-native-idle-control.patch'
assert hashlib.sha256(patch.read_bytes()).hexdigest()==lock['patch_sha256']
for name,expected in lock['before'].items():
    p=root/name
    assert (not p.exists() if expected is None else p.exists() and hashlib.sha256(p.read_bytes()).hexdigest()==expected),('source preimage mismatch',name)
subprocess.run(['patch','--batch','--forward','-p1','-i',str(patch)],cwd=root,check=True)
for name,expected in lock['after'].items():
    assert hashlib.sha256((root/name).read_bytes()).hexdigest()==expected,('patch postimage mismatch',name)
print(f'Pinned native1 patch applied and all {len(lock["after"])} postimages verified')
