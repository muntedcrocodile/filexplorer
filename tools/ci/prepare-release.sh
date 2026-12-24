#!/usr/bin/env bash
# Choose the version, write the release notes and unpack the signing key.
# Run from the repository root, in a full clone with tags.
set -euo pipefail
umask 077
: "${RUNNER_TEMP:?CI temporary directory required}"
: "${GITHUB_OUTPUT:?CI output file required}"
: "${FILEXPLORER_KEYSTORE_BASE64:?Signing keystore secret missing}"
: "${FILEXPLORER_RELEASE_CHANNEL:?release or test required}"
tools="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# The caller has written the output of gh api --paginate .../releases here.
releases="$RUNNER_TEMP/releases.json"
case "$FILEXPLORER_RELEASE_CHANNEL" in
  release) # published from a vX.Y.Z tag
    : "${GITHUB_REF_NAME:?CI tag name required}"
    version="$(python3 "$tools/release_version_guard.py" release "$GITHUB_REF_NAME" "$releases")"
    python3 "$tools/release_notes.py" "$GITHUB_REF_NAME" "$(git rev-parse HEAD)" > "$RUNNER_TEMP/release-notes.md"
    ;;
  test) # draft test build, never published
    : "${GITHUB_RUN_NUMBER:?CI run number required}"
    : "${GITHUB_RUN_ATTEMPT:?CI attempt number required}"
    version="$(python3 "$tools/release_version_guard.py" test "$GITHUB_RUN_NUMBER" "$GITHUB_RUN_ATTEMPT" "$releases")"
    ;;
  *)
    echo 'Unknown release channel' >&2
    exit 1
    ;;
esac
python3 - <<'PY'
import base64, os
from pathlib import Path
store = Path(os.environ['RUNNER_TEMP']) / 'filexplorer-release.p12'
with store.open('xb') as output:
    output.write(base64.b64decode(os.environ['FILEXPLORER_KEYSTORE_BASE64'], validate=True))
store.chmod(0o600)
PY
printf '%s\n' "$version" >> "$GITHUB_OUTPUT"
