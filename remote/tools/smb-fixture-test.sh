#!/bin/bash
# Only this worktree's retained isolated fixtures; trap restores data and removes runtime.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.."
root=/opt/toolchains/filexplorer-20261108
[[ -f $root/READY ]]
export JAVA_HOME="$root/java-17-openjdk-amd64"
export ANDROID_HOME="$root/android-sdk"
export GRADLE_USER_HOME="$root/gradle-user-home"
export PATH="$JAVA_HOME/bin:$PATH"
export FILEXPLORER_FIXTURE_STATE="$PWD/test-fixtures/protocols/.state"
fixture="$PWD/test-fixtures/protocols/fixture.sh"
cleanup() {
    local rc=$?
    trap - EXIT
    "$fixture" scenario reset smb >/dev/null || rc=1
    "$fixture" stop || rc=1
    exit "$rc"
}
trap cleanup EXIT
"$fixture" up
"$fixture" scenario large-directory smb >/dev/null
"$fixture" scenario sparse smb >/dev/null
./gradlew :remote:testDebugUnitTest --tests '*Smb*' --rerun-tasks --console=plain "$@"
