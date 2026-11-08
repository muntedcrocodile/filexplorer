#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Trace exact upstream fallback entry inheritance; inventory, not license clearance."""
import hashlib
import json
from pathlib import Path
import re
import sys

source=Path(sys.argv[1]); entries={}; aliases={}; current=None; lines=[]
def store():
    if current is None:return
    text=''.join(lines)
    entries[current]=dict(sha256=hashlib.sha256(text.encode()).hexdigest(),
                         uses=re.findall(r'(?:^|,)\s*use=([^,\s]+)', ''.join(line for line in lines if not line.lstrip().startswith('#'))))
for line in source.read_text().splitlines(keepends=True):
    if line and not line[0].isspace() and not line.startswith('#') and line.rstrip().endswith(','):
        store(); header=line.rstrip('\n,'); names=header.split('|')[:-1] if '|' in header else [header]
        current=names[0]; lines=[line]
        for alias in names:aliases[alias]=current
    elif current is not None:
        lines.append(line)
store()
closure={}
def visit(name):
    key=aliases.get(name,name)
    if key in closure:return
    assert key in entries,('missing entry',name)
    closure[key]=entries[key]
    for dep in entries[key]['uses']:visit(dep)
for root in ('xterm-256color','vt100'):visit(root)
print(json.dumps(dict(source_sha256=hashlib.sha256(source.read_bytes()).hexdigest(),
    roots=['xterm-256color','vt100'],entry_closure=closure,
    scope='Tracks named entry inheritance and source hashes. Full per-entry provenance/notices still need review; not blanket database clearance.'),indent=2))
