#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Exact owned host fixture only; explicit test teardown is not production close.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../.."
[[ ${FILEXPLORER_H2_IMAGE:-} == local/filexplorer-h2:* ]]
root=/opt/toolchains/filexplorer-20261108
[[ -f $root/READY ]]
export JAVA_HOME="$root/java-17-openjdk-amd64" ANDROID_HOME="$root/android-sdk" GRADLE_USER_HOME="$root/gradle-user-home"
export PATH="$JAVA_HOME/bin:$PATH"
export FILEXPLORER_FIXTURE_STATE="$PWD/test-fixtures/protocols/.state"
project=fx-proto-c7fc00511cba
[[ -f $FILEXPLORER_FIXTURE_STATE/initialized ]]
[[ -z $(ss -H -ltn '( sport = :22222 or sport = :22223 or sport = :24445 or sport = :24443 )') ]]
[[ -z $(docker ps -a --filter "label=com.docker.compose.project=$project" --format '{{.ID}}') ]]
compose=(docker compose -p "$project" -f test-fixtures/protocols/compose.yaml -f terminal/tools/ssh-helper-h2/compose.h2.yaml)
if [[ ${1:-} == --foreign ]]; then
 compose+=(-f terminal/tools/ssh-helper-h2/compose.h2-foreign.yaml);shift
fi
cleanup(){
 local rc=$?;trap - EXIT
 # Explicit termination of ONLY the four owned fixture containers, init reaps children.
 "${compose[@]}" down --remove-orphans || rc=1
 terminal/tools/ssh/fixture-test.sh --cleanup-only || rc=1
 exit "$rc"
}
trap cleanup EXIT
"${compose[@]}" up -d --no-build
for attempt in {1..40}; do
 if [[ $("${compose[@]}" ps --format json | python3 -c 'import json,sys; a=[json.loads(l) for l in sys.stdin if l.strip()];print(sum(x.get("Health")=="healthy" for x in a))') == 4 ]];then break;fi
 sleep .25
done
if [[ ${FILEXPLORER_H2_TOOLS:-0} == 1 ]];then
 container=$("${compose[@]}" ps -q ssh)
 [[ $container =~ ^[0-9a-f]{64}$ ]]
 [[ $(docker inspect "$container" --format '{{index .Config.Labels "com.docker.compose.project"}}') == "$project" ]]
 docker exec -u 1000 "$container" /opt/filexplorer-h2/tests/sampler-fault-test
 timeout 30 docker exec -i -u 1000 "$container" python3 - < terminal/tools/ssh-helper-h2/packet-oracle.py
fi
./gradlew :remote:testDebugUnitTest "$@" --console=plain
