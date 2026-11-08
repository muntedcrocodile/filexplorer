#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Inventory the 51 actually selected C inputs and seven changed input postimages."""
import hashlib
import json
from pathlib import Path
import sys

here=Path(__file__).resolve().parent
# Caller supplies baseline explicitly: no environment-dependent reference paths.
base=json.loads(Path(sys.argv[1]).read_text()); host=Path(sys.argv[2]); android=Path(sys.argv[3])
lock=json.loads((here/'source-lock.json').read_text())
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
inputs=[]
for item in base['inputs']+[dict(path='Src/fx_control.c',generated=False)]:
    name=item['path']
    origin='generated' if item['generated'] else 'new_original' if name=='Src/fx_control.c' else 'patched_upstream' if name in lock['after'] else 'upstream'
    inputs.append(dict(path=name,origin=origin,host_sha256=sha(host/name),android_sha256=sha(android/name)))
for name,expected in lock['after'].items():
    assert sha(host/name)==expected and sha(android/name)==expected,('changed input mismatch',name)
assert len(inputs)==51
print(json.dumps(dict(source=lock,inputs=inputs,modules=['zsh/main','zsh/zle','zsh/zleparameter','zsh/parameter','zsh/system'],upstream_shell_functions_shipped=[],host_binary_sha256=sha(host/'Src/zsh'),android_binary_sha256=sha(android/'Src/zsh'),android=dict(ndk='29.0.14206865',api=35,abi='aarch64',interpreter='/system/bin/linker64',load_alignment='0x4000',needed=['libm.so','libc.so','libdl.so']),terminal_library=dict(version='ncurses 6.6',archive_sha256=base['ncurses_archive_sha256'],selected_library_sha256=base['selected_tinfo_archive_sha256']),scope='Test-only patched build inventory, not production adoption or blanket license clearance.'),indent=2))
