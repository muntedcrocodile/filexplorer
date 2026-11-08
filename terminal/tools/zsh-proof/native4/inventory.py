#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Record exact native4 compiled inputs without changing earlier inventories."""
import hashlib
import json
from pathlib import Path
import sys

here=Path(__file__).resolve().parent
base=json.loads(Path(sys.argv[1]).read_text())
host,android=Path(sys.argv[2]),Path(sys.argv[3])
lock=json.loads((here/'source-lock.json').read_text())
def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest()
inputs=[]
for item in base['inputs']:
    name=item['path']
    inputs.append(dict(path=name,origin='native4_original' if name=='Src/fx_control.c' else item['origin'],
                       host_sha256=sha(host/name),android_sha256=sha(android/name)))
for name,preimage in lock['required_preimages'].items():
    expected=lock['after'].get(name,preimage)
    assert sha(host/name)==expected and sha(android/name)==expected,('unexpected source',name)
assert len(inputs)==51
print(json.dumps(dict(source=lock,inputs=inputs,modules=base['modules'],upstream_shell_functions_shipped=[],
    host_binary_sha256=sha(host/'Src/zsh'),android_binary_sha256=sha(android/'Src/zsh'),
    android=base['android'],terminal_library=base['terminal_library'],
    scope='Native4 source-retention test proof; no target attach, rejoin, production shell or blanket FOSS clearance.'),indent=2))
