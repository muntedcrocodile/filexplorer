#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Record exact selected zsh compilation inputs; not an automatic license verdict."""
import argparse
import hashlib
import json
from pathlib import Path
import re

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--source', type=Path, required=True)
parser.add_argument('--build', type=Path, required=True)
parser.add_argument('--ncurses', type=Path, required=True)
parser.add_argument('--tinfo', type=Path, required=True)
args = parser.parse_args()

def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

modules = ['Src/zsh.mdd', 'Src/Zle/zle.mdd', 'Src/Zle/zleparameter.mdd',
           'Src/Modules/parameter.mdd', 'Src/Modules/system.mdd']
compiled = {'Src/main.c'}
for name in modules:
    text = (args.source / name).read_text()
    objects = re.search(r'objects="(.*?)"', text, re.S).group(1).replace('\\\n', ' ').split()
    for obj in objects:
        compiled.add(str(Path(name).parent / (obj[:-2] + '.c')))
inputs = []
for name in sorted(compiled):
    source = args.source / name
    generated = not source.exists()
    source = args.build / name if generated else source
    inputs.append(dict(path=name, generated=generated, sha256=digest(source)))
print(json.dumps(dict(
    zsh_version='5.9.2', zsh_commit='ddee3e7a751a4f03d5a1041fd44bb7af7bc0cebb',
    zsh_archive_sha256='36fa734374b44783582cec09bcd67822e2f992c779ec1624ab5596df078d2f81',
    ncurses_version='6.6',
    ncurses_archive_sha256='355b4cbbed880b0381a04c46617b7656e362585d52e9cf84a67e2009b749ff11',
    selected_module_definitions={name:digest(args.source/name) for name in modules},
    upstream_shell_functions_shipped=[], inputs=inputs,
    notice_inputs={name:digest(args.source/name) for name in ['LICENCE','Src/pattern.c','Src/compat.c','Src/openssh_bsd_setres_id.c']},
    ncurses_copying_sha256=digest(args.ncurses/'COPYING'),
    selected_tinfo_archive_sha256=digest(args.tinfo),
    assessment='Input inventory only. See zsh findings for manual license review, dependencies, notices and unresolved proof gates.'
), indent=2))
