#!/usr/bin/env bash
set -euo pipefail
umask 077
: "${RUNNER_TEMP:?CI temporary directory required}"
: "${GITHUB_OUTPUT:?CI output file required}"
: "${GITHUB_RUN_NUMBER:?CI run number required}"
: "${GITHUB_RUN_ATTEMPT:?CI attempt number required}"
: "${FILEXPLORER_KEYSTORE_BASE64:?Signing keystore secret missing}"
python3 - <<'PY'
import base64, os
from pathlib import Path
run, attempt = int(os.environ['GITHUB_RUN_NUMBER']), int(os.environ['GITHUB_RUN_ATTEMPT'])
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
    out.write(f'tag=main-{code}\nversion_code={code}\n')
PY
