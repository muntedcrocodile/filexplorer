#!/usr/bin/env bash
set -euo pipefail
: "${ANDROID_HOME:?Android SDK required}"
: "${FILEXPLORER_VERSION_CODE:?Actual release version required}"
repo_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"
app=distribution/filexplorer-arm64-v8a.apk
test_apk=app/build/outputs/apk/androidTest/release/app-release-androidTest.apk
test -f "$app"
test -f "$test_apk"
mkdir -p instrumentation
for variant in application instrumentation; do
  if [[ "$variant" == application ]]; then candidate="$app"; else candidate="$test_apk"; fi
  "$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --verbose --print-certs "$candidate" > "instrumentation/$variant-signature.txt"
  "$ANDROID_HOME/build-tools/36.0.0/zipalign" -c -P 16 -v 4 "$candidate" > "instrumentation/$variant-alignment.txt"
  "$ANDROID_HOME/build-tools/36.0.0/aapt2" dump badging "$candidate" > "instrumentation/$variant-badging.txt"
done
"$ANDROID_HOME/build-tools/36.0.0/aapt2" dump xmltree "$test_apk" --file AndroidManifest.xml > instrumentation/test-manifest.txt
python3 - <<'PY'
import hashlib, json, os, re, shutil, subprocess
from pathlib import Path

out = Path('instrumentation')
identity = json.loads(Path('distribution-signing.json').read_text())
package = 'dev.muntedcrocodile.filexplorer'
expected_certificate = identity['certificateSha256'].lower()
for kind, expected_package in [('application', package), ('instrumentation', package + '.test')]:
    signature = (out / (kind + '-signature.txt')).read_text()
    certificates = re.findall(r'Signer #\d+ certificate SHA-256 digest: ([a-fA-F0-9]+)', signature)
    if [c.lower() for c in certificates] != [expected_certificate]:
        raise SystemExit(kind + ' signing identity mismatch')
    badging = (out / (kind + '-badging.txt')).read_text()
    actual = re.search(r"^package: name='([^']+)' versionCode='([^']*)'", badging, re.M)
    if not actual or actual.group(1) != expected_package:
        raise SystemExit(kind + ' package mismatch')
    if kind == 'application' and actual.group(2) != os.environ['FILEXPLORER_VERSION_CODE']:
        raise SystemExit('Application version mismatch')
from tools.ci.verify_instrumentation_manifest import read_instrumentation
instrumentation = read_instrumentation((out / 'test-manifest.txt').read_text())
if instrumentation != ('android.test.InstrumentationTestRunner', package):
    raise SystemExit('Instrumentation runner/target mismatch')
sources = [
    (Path('distribution/filexplorer-arm64-v8a.apk'), 'filexplorer-arm64-v8a.apk'),
    (Path('app/build/outputs/apk/androidTest/release/app-release-androidTest.apk'), 'filexplorer-release-androidTest.apk'),
]
checksums = []
for source, name in sources:
    shutil.copyfile(source, out / name)
    checksums.append(hashlib.sha256((out / name).read_bytes()).hexdigest() + '  ' + name)
(out / 'SHA256SUMS').write_text('\n'.join(checksums) + '\n')
revision = os.environ.get('GITHUB_SHA') or subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip()
(out / 'pair.json').write_text(json.dumps({
    'source': revision, 'applicationPackage': package,
    'versionCode': int(os.environ['FILEXPLORER_VERSION_CODE']),
    'certificateSha256': expected_certificate,
    'runner': instrumentation[0], 'targetPackage': instrumentation[1],
    'androidExecution': False,
}, indent=2) + '\n')
PY
