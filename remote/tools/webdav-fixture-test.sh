#!/bin/bash
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.."
root=/opt/toolchains/filexplorer-20261108
[[ -f $root/READY ]] || { echo 'Toolchain is not READY.' >&2; exit 1; }
export JAVA_HOME="$root/java-17-openjdk-amd64" ANDROID_HOME="$root/android-sdk" GRADLE_USER_HOME="$root/gradle-user-home"
export PATH="$JAVA_HOME/bin:$PATH"
export FILEXPLORER_FIXTURE_STATE="$PWD/test-fixtures/protocols/.state"
fixture="$PWD/test-fixtures/protocols/fixture.sh"
[[ -f $FILEXPLORER_FIXTURE_STATE/initialized ]] || { echo 'Initialize the owned protocol fixtures first.' >&2; exit 1; }
cleanup() {
    local rc=$?
    trap - EXIT
    "$fixture" scenario reset webdav >/dev/null || rc=1
    "$fixture" stop || rc=1
    exit "$rc"
}
trap cleanup EXIT
"$fixture" up
"$fixture" scenario large-directory webdav >/dev/null
./gradlew :remote:testDebugUnitTest --tests '*WebDav*' --rerun-tasks --console=plain "$@"
