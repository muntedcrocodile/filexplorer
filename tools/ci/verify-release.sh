#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Android SDK required}"
: "${FILEXPLORER_VERSION_CODE:?Actual release version required}"
repo_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"
apk=app/build/outputs/apk/release/app-release.apk
test -f "$apk"
mkdir -p distribution
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --verbose --print-certs "$apk" > distribution/apk-signature.txt
"$ANDROID_HOME/build-tools/36.0.0/zipalign" -c -P 16 -v 4 "$apk" > distribution/apk-alignment.txt
"$ANDROID_HOME/build-tools/36.0.0/aapt2" dump badging "$apk" > distribution/apk-badging.txt
python3 - <<'PY'
import hashlib, json, os, re, zipfile
from pathlib import Path
root=Path('.'); apk=root/'app/build/outputs/apk/release/app-release.apk'
expected=json.loads((root/'distribution-signing.json').read_text())
signature=(root/'distribution/apk-signature.txt').read_text()
actual=re.search(r'Signer #1 certificate SHA-256 digest: ([a-fA-F0-9]+)',signature)
if not actual or actual.group(1).lower()!=expected['certificateSha256'].lower():
    raise SystemExit('Release signing identity mismatch')
badging=(root/'distribution/apk-badging.txt').read_text()
if not re.search(r"package: name='dev\.muntedcrocodile\.filexplorer' versionCode='"+os.environ['FILEXPLORER_VERSION_CODE']+"'",badging):
    raise SystemExit('Release package/version mismatch')
with zipfile.ZipFile(apk) as archive:
    libs=[n for n in archive.namelist() if n.startswith('lib/') and n.endswith('.so')]
    if not libs or any(not n.startswith('lib/arm64-v8a/') for n in libs):
        raise SystemExit('Unexpected release ABI')
    for required in ['lib/arm64-v8a/libfilexplorer_zsh.so','assets/filexplorer-shell/selected-source.tar','assets/filexplorer-shell/inventory.json']:
        if required not in archive.namelist(): raise SystemExit('Missing packaged shell/source evidence: '+required)
    inventory=json.loads(archive.read('assets/filexplorer-shell/inventory.json'))
    if hashlib.sha256(archive.read('lib/arm64-v8a/libfilexplorer_zsh.so')).hexdigest()!=inventory['binary_sha256']:
        raise SystemExit('Packaged shell inventory mismatch')
destination=root/'distribution/filexplorer-arm64-v8a.apk'
destination.write_bytes(apk.read_bytes())
(root/'distribution/SHA256SUMS').write_text(hashlib.sha256(destination.read_bytes()).hexdigest()+'  '+destination.name+'\n')
PY
