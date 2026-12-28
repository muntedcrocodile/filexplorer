#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Check the signed APK against the known certificate and the unsigned APK, then fill distribution/.
#   verify-signed-release.sh UNSIGNED_DIRECTORY SIGNED_DIRECTORY APKSIGNER_JAR
# This runs in the job that can write to the repository, so it reads the APKs only with
# Java and Python, not with native Android tools.
set -euo pipefail
: "${UNSIGNED_SHA256:?SHA-256 from the build job required}"
: "${SIGNED_SHA256:?SHA-256 from the sign job required}"
: "${SOURCES_SHA256:?SHA-256 of the source archive from the build job required}"
unsigned="$(realpath -- "${1:?Unsigned directory required}")"
signed="$(realpath -- "${2:?Signed directory required}")/filexplorer-arm64-v8a.apk"
apksigner="$(realpath -- "${3:?apksigner.jar required}")"
java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
cd "$(dirname -- "${BASH_SOURCE[0]}")/../.."
fail() { echo "::error::$1 Nothing was published."; exit 1; }
[[ "$(sha256sum < "$unsigned/filexplorer-arm64-v8a-unsigned.apk")" == "$UNSIGNED_SHA256  -" ]] ||
  fail 'The unsigned APK is not the one that was built.'
[[ "$(sha256sum < "$signed")" == "$SIGNED_SHA256  -" ]] || fail 'The signed APK is not the one from the sign job.'
sources=filexplorer-terminal-sources.tar
[[ "$(sha256sum < "$unsigned/$sources")" == "$SOURCES_SHA256  -" ]] || fail 'The source archive is not the one that was packed.'
mkdir distribution
"$java" -jar "$apksigner" verify --verbose --print-certs --min-sdk-version 35 "$signed" > distribution/apk-signature.txt ||
  fail 'The signature is not valid.'
certificate="$(python3 -c 'import json; print(json.load(open("distribution-signing.json"))["certificateSha256"])')"
# One line for each signer, so a second signer fails too.
signers="$(sed -n 's/^Signer.* certificate SHA-256 digest: //p' distribution/apk-signature.txt)"
[[ -n "$certificate" && "$signers" == "$certificate" ]] || fail 'The APK is not signed with the release certificate.'
python3 tools/ci/verify_signing_block.py "$signed"
python3 tools/ci/verify_signed_contents.py "$unsigned/filexplorer-arm64-v8a-unsigned.apk" "$signed"
# Every other release file is made here from the checked APK. draft-release.sh has the list.
cp -- "$signed" distribution/filexplorer-arm64-v8a.apk
cp -- "$unsigned/$sources" "distribution/$sources"
(cd distribution && sha256sum filexplorer-arm64-v8a.apk "$sources" > SHA256SUMS)
