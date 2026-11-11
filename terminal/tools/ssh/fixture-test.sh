#!/bin/bash
# Exact existing-worktree project only. Credentials/trust are ignored and never printed.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../.."
root=/opt/toolchains/filexplorer-20261108
[[ -f $root/READY ]]
export JAVA_HOME="$root/java-17-openjdk-amd64" ANDROID_HOME="$root/android-sdk" GRADLE_USER_HOME="$root/gradle-user-home"
export PATH="$JAVA_HOME/bin:$PATH"
export FILEXPLORER_FIXTURE_STATE="$PWD/test-fixtures/protocols/.state"
fixture="$PWD/test-fixtures/protocols/fixture.sh"
[[ -f $FILEXPLORER_FIXTURE_STATE/initialized ]]
cleanup(){
 local rc=$?;trap - EXIT
 # Stop live login shells BEFORE reset so a late HISTFILE write cannot dirty baseline.
 "$fixture" stop || rc=1
 "$fixture" scenario reset > /tmp/test.log 2>&1 || rc=1
 for service in ssh sftp-only smb webdav;do
  (cd "$FILEXPLORER_FIXTURE_STATE/data/$service";sha256sum -c "$FILEXPLORER_FIXTURE_STATE/results/baseline-$service.sha256" >/dev/null) || rc=1
 done
 "$fixture" stop || rc=1
 python3 - "$FILEXPLORER_FIXTURE_STATE" <<'PYVERIFY' || rc=1
import hashlib,json,sys
from pathlib import Path
state=Path(sys.argv[1]);result={}
for service in ['ssh','sftp-only','smb','webdav']:
 manifest=state/'results'/f'baseline-{service}.sha256'
 expected={line[66:] for line in manifest.read_text().splitlines()}
 actual={'./'+str(p.relative_to(state/'data'/service)) for p in (state/'data'/service).rglob('*') if p.is_file() and not p.is_symlink()}
 assert actual==expected,('Unexpected fixture files',service)
 result[service]=dict(manifest_sha256=hashlib.sha256(manifest.read_bytes()).hexdigest(),files=len(actual))
print('Verified all four original baseline manifests and exact regular-file sets:',json.dumps(result,sort_keys=True))
PYVERIFY
 local project
 project="fx-proto-$(printf '%s' "$PWD/test-fixtures/protocols" | sha256sum | cut -c1-12)"
 [[ -z $(docker ps -a --filter "label=com.docker.compose.project=$project" --format '{{.ID}}') ]] || rc=1
 [[ -z $(docker network ls --filter "label=com.docker.compose.project=$project" --format '{{.ID}}') ]] || rc=1
 [[ -z $(ss -H -ltn '( sport = :22222 or sport = :22223 or sport = :24445 or sport = :24443 )') ]] || rc=1
 exit "$rc"
}
trap cleanup EXIT
if [[ ${1:-} == --cleanup-only ]]; then exit 0; fi
"$fixture" up
# Only requested changed-code cases; caller may target remote or terminal SSH tests.
./gradlew "$@" -x :shell-runtime:preparePackagedShell --console=plain
