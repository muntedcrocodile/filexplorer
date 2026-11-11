#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Apply native5 only to exact native4 source in caller-owned scratch storage."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys

here=Path(__file__).resolve().parent
root=Path(sys.argv[1]).resolve(strict=True)
lock=json.loads((here/'source-lock.json').read_text())
patch=here/'0005-attach-rejoin.patch'
def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest()
assert sha(patch)==lock['patch_sha256']
for name,expected in lock['required_preimages'].items():
    assert sha(root/name)==expected,('native4 preimage mismatch',name)
subprocess.run(['patch','--batch','--forward','-p1','-i',str(patch)],cwd=root,check=True)
for name,expected in lock['after'].items():
    assert sha(root/name)==expected,('native5 postimage mismatch',name)
print('Native5 delta applied; seven native4 preimages and one native5 postimage verified')
