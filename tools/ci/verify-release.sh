#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Check the unsigned release APK that Gradle built, then copy it to a new directory.
#   verify-release.sh OUTPUT_DIRECTORY
# Everything that can be checked without a signature is checked here. The sign job checks the
# identity and version again, because a build dependency could interfere with this job.
set -euo pipefail
: "${ANDROID_HOME:?Android SDK required}"
: "${FILEXPLORER_VERSION_CODE:?Release version code required}"
: "${FILEXPLORER_VERSION_NAME:?Release version name required}"
output="$(realpath -m -- "${1:?Output directory required}")"
repo_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"
apk=app/build/outputs/apk/release/app-release-unsigned.apk
tools="$ANDROID_HOME/build-tools/36.0.0"
test -f "$apk"
mkdir -- "$output"
"$tools/zipalign" -c -P 16 -v 4 "$apk"
python3 tools/ci/verify_elf.py "$apk"
python3 tools/ci/verify_notices.py "$apk"
python3 tools/ci/verify_sora_numbers.py "$apk"
python3 tools/ci/verify_bouncy_castle.py "$apk"
badging="$("$tools/aapt2" dump badging "$apk")"
expected="package: name='dev.muntedcrocodile.filexplorer' versionCode='$FILEXPLORER_VERSION_CODE' versionName='$FILEXPLORER_VERSION_NAME' "
if [[ "$badging" != "$expected"* ]]; then
  echo "::error::The APK is not version $FILEXPLORER_VERSION_NAME ($FILEXPLORER_VERSION_CODE)."
  exit 1
fi
python3 - "$apk" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as archive:
    names = set(archive.namelist())
libs = [n for n in names if n.startswith('lib/') and n.endswith('.so')]
if not libs or any(not n.startswith('lib/arm64-v8a/') for n in libs):
    raise SystemExit('Unexpected release ABI')
required = ['lib/arm64-v8a/libfilexplorer_' + name + '.so' for name in ('pty', 'fish', 'atuin', 'proot', 'proot_loader')]
required += ['assets/' + name for name in (
    'filexplorer-shell/terminfo/x/xterm-256color', 'filexplorer-terminal/filexplorer.fish', 'filexplorer-atuin/atuin.fish',
    'filexplorer-linux/system.tar', 'filexplorer-linux/version', 'filexplorer-linux/notices/SOURCES.txt',
    'filexplorer-linux/notices/system-licences.txt', 'filexplorer-linux/notices/proot-COPYING.txt',
    'filexplorer-fish/notices/fish-licence.txt', 'filexplorer-atuin/notices/atuin-licence.txt')]
for name in required:
    if name not in names:
        raise SystemExit('Missing packaged shell component: ' + name)
PY
cp -- "$apk" "$output/filexplorer-arm64-v8a-unsigned.apk"
sum="$(sha256sum < "$output/filexplorer-arm64-v8a-unsigned.apk")"
echo "apk_sha256=${sum%% *}" >> "${GITHUB_OUTPUT:-/dev/stdout}"
