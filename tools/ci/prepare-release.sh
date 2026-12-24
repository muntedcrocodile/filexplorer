#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
set -euo pipefail
umask 077
: "${RUNNER_TEMP:?CI temporary directory required}"
: "${GITHUB_OUTPUT:?CI output file required}"
: "${GITHUB_RUN_NUMBER:?CI run number required}"
: "${GITHUB_RUN_ATTEMPT:?CI attempt number required}"
: "${FILEXPLORER_KEYSTORE_BASE64:?Signing keystore secret missing}"
# main: published release; test: unpublished draft test build. Both share one counter.
export FILEXPLORER_RELEASE_CHANNEL="${FILEXPLORER_RELEASE_CHANNEL:-main}"
python3 - <<'PY'
import base64, os
from pathlib import Path
run, attempt = int(os.environ['GITHUB_RUN_NUMBER']), int(os.environ['GITHUB_RUN_ATTEMPT'])
channel = os.environ['FILEXPLORER_RELEASE_CHANNEL']
if channel not in ('main', 'test'):
    raise SystemExit('Unknown release channel')
if not 1 <= run <= 20_000_000 or not 1 <= attempt <= 99:
    raise SystemExit('Version counter outside supported range')
code = 100_000 + run * 100 + attempt
if code > 2_100_000_000:
    raise SystemExit('Android version code exhausted')
store = Path(os.environ['RUNNER_TEMP']) / 'filexplorer-release.p12'
with store.open('xb') as output:
    output.write(base64.b64decode(os.environ['FILEXPLORER_KEYSTORE_BASE64'], validate=True))
store.chmod(0o600)
with open(os.environ['GITHUB_OUTPUT'], 'a') as out:
    out.write(f'tag={channel}-{code}\nversion_code={code}\nversion_name=0.2.0-{channel}.{code}\n')
PY
