#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Apply native2 only to verified native1 source in caller-owned scratch storage."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
here=Path(__file__).resolve().parent;root=Path(sys.argv[1]).resolve(strict=True)
lock=json.loads((here/'source-lock.json').read_text());patch=here/'0002-cwd-outcomes.patch'
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
assert sha(patch)==lock['patch_sha256']
for name,expected in lock['required_preimages'].items():assert sha(root/name)==expected,('native1 preimage mismatch',name)
subprocess.run(['patch','--batch','--forward','-p1','-i',str(patch)],cwd=root,check=True)
for name,expected in lock['after'].items():assert sha(root/name)==expected,('native2 postimage mismatch',name)
print('Native2 delta applied; all native1 preimages and two native2 postimages verified')
