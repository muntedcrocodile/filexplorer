#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Check a draft release as GitHub returned it.

    check_draft.py RELEASE_JSON MATCHING_TAGS_JSON TAG COMMIT DIRECTORY

It must be a draft of TAG that targets COMMIT and holds exactly the files in DIRECTORY,
and TAG must not exist yet.
"""
import hashlib
import json
from pathlib import Path
import sys


def check(release, refs, tag, commit, directory):
    if release['draft'] is not True:
        raise ValueError('the release is not a draft')
    if release['tag_name'] != tag or release['target_commitish'] != commit:
        raise ValueError(f'the draft is not {tag} at {commit}')
    if any(ref['ref'] == f'refs/tags/{tag}' for ref in refs):
        raise ValueError(f'tag {tag} was created during this run. See "Make a release" in docs/development.md')
    local = {path.name: 'sha256:' + hashlib.sha256(path.read_bytes()).hexdigest() for path in directory.iterdir()}
    assets = release['assets']
    uploaded = {asset['name']: asset['digest'] for asset in assets if asset['state'] == 'uploaded'}
    if len(assets) != len(local) or uploaded != local:
        raise ValueError('the files in the draft are not the files in ' + directory.name)


if __name__ == '__main__':
    release_path, refs_path, tag, commit, directory = sys.argv[1:]
    try:
        check(json.loads(Path(release_path).read_text()), json.loads(Path(refs_path).read_text()),
              tag, commit, Path(directory))
    except (KeyError, TypeError, ValueError) as error:
        sys.exit(f'Draft refused: {error}')
