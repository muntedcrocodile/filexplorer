#!/bin/bash
# Runs only this repository's isolated fixtures, not phones or system services.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.."
root=/opt/toolchains/filexplorer-20261108
[[ -f $root/READY ]] || { echo 'Host-tooling toolchain transfer is not READY.' >&2; exit 1; }
export JAVA_HOME="$root/java-17-openjdk-amd64"
export ANDROID_HOME="$root/android-sdk"
export GRADLE_USER_HOME="$root/gradle-user-home"
export PATH="$JAVA_HOME/bin:$PATH"
export FILEXPLORER_FIXTURE_STATE="$PWD/test-fixtures/protocols/.state"
fixture="$PWD/test-fixtures/protocols/fixture.sh"
[[ -f $FILEXPLORER_FIXTURE_STATE/initialized ]] || { echo 'Initialize fixtures first; see test-fixtures/protocols/README.md.' >&2; exit 1; }
cleanup() {
    local rc=$?
    trap - EXIT
    "$fixture" scenario reset ssh >/dev/null || rc=1
    "$fixture" scenario reset sftp-only >/dev/null || rc=1
    "$fixture" scenario reset webdav >/dev/null || rc=1
    "$fixture" scenario reset smb >/dev/null || rc=1
    "$fixture" stop || rc=1
    exit "$rc"
}
trap cleanup EXIT
"$fixture" up
"$fixture" scenario large-directory sftp-only >/dev/null
"$fixture" scenario large-directory webdav >/dev/null
"$fixture" scenario large-directory smb >/dev/null
"$fixture" scenario sparse smb >/dev/null
./gradlew :remote:testDebugUnitTest --rerun-tasks --console=plain "$@"
