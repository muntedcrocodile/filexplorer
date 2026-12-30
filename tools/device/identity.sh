#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Record what the phone, its OS and the installed app are. Read-only on the phone.
# Usage: identity.sh LABEL [APK]
# It always records the SHA-256 of the installed base.apk. With APK: also check that this
# is the SHA-256 of the given one and, if
# apksigner is available, that its signer matches distribution-signing.json.
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib.sh
source "$here/lib.sh"
need_label "${1:-}"
apk=${2:-}
out=$EVIDENCE_DIR/identity-$1.txt
new_evidence "$out"
[[ -z $apk || -f $apk ]] || die 'the APK path is not a file'

prop() { device shell "getprop $1" | tr -d '\r'; }
build=$(prop ro.build.fingerprint) || die 'cannot read device properties'
[[ -n $build ]] || die 'device properties are empty'
package=$(device shell "dumpsys package $FX_PACKAGE" | tr -d '\r') || die 'cannot read the package record'
first() { grep -m1 -oE "$1" <<< "$package" || echo "$2: not reported"; }

{
  echo "model: $(prop ro.product.manufacturer) $(prop ro.product.model) ($(prop ro.product.device))"
  echo "build: $build"
  echo "display: $(prop ro.build.display.id)"
  echo "android: $(prop ro.build.version.release) (SDK $(prop ro.build.version.sdk)), $(prop ro.build.type)"
  echo "security patch: $(prop ro.build.version.security_patch)"
  echo "kernel: $(device shell 'uname -r' | tr -d '\r')"
  echo "abi: $(prop ro.product.cpu.abi)"
  echo "screen: $(device shell 'wm size; wm density' | tr -d '\r' | paste -sd ' ')"
  echo "device time: $(device shell 'date' | tr -d '\r')"
  echo "package: $FX_PACKAGE"
  first '(appId|userId)=[0-9]+' appId
  first 'versionCode=[0-9]+' versionCode
  first 'versionName=[^ ]+' versionName
  first 'firstInstallTime=.*' firstInstallTime
  first 'lastUpdateTime=.*' lastUpdateTime
  first 'signatures=PackageSignatures.*' signatures
  if grep -qE '(pkgFlags|flags)=\[[^]]*DEBUGGABLE' <<< "$package"; then echo 'debuggable: yes'; else echo 'debuggable: no'; fi
} > "$out"

status=0
# Without the app, pm fails. That must end in the UNCLEAR verdict below, not here.
path=$(device shell "pm path $FX_PACKAGE" | tr -d '\r' | sed -n 's/^package:\(.*base\.apk\)$/\1/p' | head -n1) || true
got=$([[ -z $path ]] || device shell "sha256sum '$path'" | cut -d' ' -f1) || true
echo "installed base.apk sha256: ${got:-unreadable}" >> "$out"
if [[ -n $apk ]]; then
  want=$(sha256sum < "$apk" | cut -d' ' -f1)
  echo "apk sha256: $want" >> "$out"
  if [[ ! $got =~ ^[0-9a-f]{64}$ ]]; then status=2
  elif [[ $got != "$want" ]]; then status=1; fi

  record=$here/../../distribution-signing.json
  expected=${FX_CERT_SHA256:-}
  [[ -n $expected || ! -f $record ]] || expected=$(sed -n 's/.*"certificateSha256": *"\([0-9a-f]*\)".*/\1/p' "$record")
  signer=${APKSIGNER:-apksigner}
  if [[ -n $expected ]] && command -v "$signer" >/dev/null; then
    certs=$("$signer" verify --print-certs "$apk" 2>&1 | grep -oE 'certificate SHA-256 digest: [0-9a-f]{64}' | grep -oE '[0-9a-f]{64}' | sort -u) || certs=
    echo "apk signer sha256: ${certs:-unreadable}" >> "$out"
    echo "expected signer sha256: $expected" >> "$out"
    [[ $certs == "$expected" ]] || status=1
  else
    echo 'apk signer: not checked here (no apksigner or no expected value); check it on the coordinating machine' >> "$out"
  fi
fi

cat "$out"
case $status in
  0) echo 'PASS: identity recorded' ;;
  1) echo 'FAIL: the installed APK or its signer is not the expected one' ;;
  2) echo 'UNCLEAR: the app is not installed, or its APK could not be hashed' ;;
esac | tee -a "$out"
exit "$status"
