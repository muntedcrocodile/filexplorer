#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# HOST PROOF ONLY. Explicit test teardown is not production remote custody.
set -euo pipefail
if [[ ${1:-} == ssh ]]; then
 password=$(cat /secrets/password)
 printf 'fixture:%s\nnopty:%s\n' "$password" "$password" | chpasswd
 unset password
 usermod -d /data fixture
 /usr/sbin/sshd -t -f /opt/filexplorer-h1/sshd.conf
 exec /usr/sbin/sshd -D -e -f /opt/filexplorer-h1/sshd.conf
fi
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../.."
[[ ${FILEXPLORER_H1_IMAGE:-} == local/filexplorer-h1:* ]]
root=/opt/toolchains/filexplorer-20261108
[[ -f $root/READY ]]
export JAVA_HOME="$root/java-17-openjdk-amd64" ANDROID_HOME="$root/android-sdk" GRADLE_USER_HOME="$root/gradle-user-home"
export PATH="$JAVA_HOME/bin:$PATH"
export FILEXPLORER_FIXTURE_STATE="$PWD/test-fixtures/protocols/.state"
project=fx-proto-c7fc00511cba
[[ -z $(ss -H -ltn '( sport = :22222 or sport = :22223 or sport = :24445 or sport = :24443 )') ]]
[[ -z $(docker ps -a --filter "label=com.docker.compose.project=$project" --format '{{.ID}}') ]]
compose=(docker compose -p "$project" -f test-fixtures/protocols/compose.yaml -f terminal/tools/ssh-helper-h1/compose.h1.yaml)
cleanup(){
 local rc=$?;trap - EXIT
 "${compose[@]}" down --remove-orphans || rc=1
 # Existing reviewed reset/hash/exact-file/port check; it never initializes trust.
 terminal/tools/ssh/fixture-test.sh --cleanup-only || rc=1
 exit "$rc"
}
trap cleanup EXIT
"${compose[@]}" up -d --no-build
./gradlew "$@" -x :shell-runtime:preparePackagedShell --console=plain
