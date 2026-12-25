#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Verify the notice inventory against actual APK contents."""
import json
import sys
import zipfile
from pathlib import Path

LICENSE = Path(__file__).resolve().parents[2] / 'LICENSE'


def verify(apk):
    with zipfile.ZipFile(apk) as archive:
        index = json.loads(archive.read('assets/notices/index.json'))
        if not isinstance(index, list) or not index:
            raise ValueError('Expected a non-empty notice inventory')
        for entry in index:
            files = entry['files']
            if not isinstance(files, list) or not files:
                raise ValueError('Expected a non-empty notice file list')
            for path in files:
                member = 'assets/' + path
                if not archive.read(member).decode('utf-8').strip():
                    raise ValueError('Empty packaged notice: ' + member)
        if archive.read('assets/notices/AGPL-3.0.txt') != LICENSE.read_bytes():
            raise ValueError('The packaged AGPL text is not the LICENSE file of this repository')
        print(f'Verified packaged notices for {len(index)} entries')


if __name__ == '__main__':
    verify(sys.argv[1])
