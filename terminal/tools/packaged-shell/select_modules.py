#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Production completion variant: seven static modules; no shipped Functions."""
import re
import sys
from pathlib import Path

path = Path(sys.argv[1])
selected = {'zsh/main', 'zsh/zle', 'zsh/zleparameter', 'zsh/parameter', 'zsh/system', 'zsh/complete', 'zsh/compctl'}
lines = path.read_text().splitlines()
found = set()
for index, line in enumerate(lines):
    if not line.startswith('name='):
        continue
    name = line.split()[0][5:]
    if name in selected:
        found.add(name)
    line = re.sub(r'link=\w+', 'link=' + ('static' if name in selected else 'no'), line)
    line = re.sub(r'auto=\w+', 'auto=no', line)
    line = re.sub(r'functions=.*', 'functions=no', line)
    lines[index] = line
assert found == selected, 'source module list changed; review before building'
path.write_text('\n'.join(lines) + '\n')
