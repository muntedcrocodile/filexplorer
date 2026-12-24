#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Android SDK required}"
: "${FILEXPLORER_VERSION_CODE:?Actual release version required}"
: "${FILEXPLORER_VERSION_NAME:?Actual release version name required}"
repo_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"
apk=app/build/outputs/apk/release/app-release.apk
test -f "$apk"
mkdir -p distribution
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --verbose --print-certs "$apk" > distribution/apk-signature.txt
"$ANDROID_HOME/build-tools/36.0.0/zipalign" -c -P 16 -v 4 "$apk" > distribution/apk-alignment.txt
python3 tools/ci/verify_elf.py "$apk" > distribution/elf-alignment.txt
python3 tools/ci/verify_notices.py "$apk"
"$ANDROID_HOME/build-tools/36.0.0/aapt2" dump badging "$apk" > distribution/apk-badging.txt
python3 - <<'PY'
import hashlib, json, os, re, shutil, zipfile
from pathlib import Path
root=Path('.'); apk=root/'app/build/outputs/apk/release/app-release.apk'
expected=json.loads((root/'distribution-signing.json').read_text())
signature=(root/'distribution/apk-signature.txt').read_text()
actual=re.search(r'Signer #1 certificate SHA-256 digest: ([a-fA-F0-9]+)',signature)
if not actual or actual.group(1).lower()!=expected['certificateSha256'].lower():
    raise SystemExit('Release signing identity mismatch')
badging=(root/'distribution/apk-badging.txt').read_text()
version="versionCode='"+os.environ['FILEXPLORER_VERSION_CODE']+"' versionName='"+os.environ['FILEXPLORER_VERSION_NAME']+"'"
if not badging.startswith("package: name='dev.muntedcrocodile.filexplorer' "+version+' '):
    raise SystemExit('Release package/version mismatch')
with zipfile.ZipFile(apk) as archive:
    libs=[n for n in archive.namelist() if n.startswith('lib/') and n.endswith('.so')]
    if not libs or any(not n.startswith('lib/arm64-v8a/') for n in libs):
        raise SystemExit('Unexpected release ABI')
    names=set(archive.namelist())
    for required in ['lib/arm64-v8a/libfilexplorer_zsh.so','lib/arm64-v8a/libfilexplorer_pty.so',
                     'assets/filexplorer-shell/terminfo/x/xterm-256color','assets/filexplorer-shell/notices/zsh-LICENCE.txt',
                     'assets/filexplorer-shell/notices/ncurses-COPYING.txt','assets/filexplorer-shell/notices/SOURCES.txt']:
        if required not in names: raise SystemExit('Missing packaged shell component: '+required)
destination=root/'distribution/filexplorer-arm64-v8a.apk'
shutil.copyfile(apk, destination)
with destination.open('rb') as src:
    digest=hashlib.file_digest(src, 'sha256').hexdigest()
(root/'distribution/SHA256SUMS').write_text(digest+'  '+destination.name+'\n')
PY
