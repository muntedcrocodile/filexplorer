#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Runs on the Linux Docker host through fixture.sh; no app journal is involved.
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
mkdir -p .state/results/recovery
work="$PWD/.state/results/recovery"
child=
cleanup() {
  if [[ -n $child ]]; then kill "$child" 2>/dev/null || true; wait "$child" 2>/dev/null || true; fi
  # A failure must not leave an intentionally disconnected fixture behind.
  ./fixture.sh reconnect ssh >/dev/null 2>&1 || true
  ./fixture.sh reconnect webdav >/dev/null 2>&1 || true
}
trap cleanup EXIT
partial_ready() {
  local file=$1
  for ((i=0; i<50; i++)); do
    [[ -f $file && $(stat -c %s "$file") -ge 65536 ]] && return 0
    sleep 0.1
  done
  echo 'Transfer never produced 64 KiB within five seconds.' >&2; return 1
}
ssh_options=(-F /dev/null -o IdentityAgent=none -o IdentitiesOnly=yes -o BatchMode=yes
  -o StrictHostKeyChecking=yes -o UserKnownHostsFile="$PWD/.state/trust/known_hosts"
  -o GlobalKnownHostsFile=/dev/null -o ConnectTimeout=3 -i "$PWD/.state/secrets/client_key" -P 22222)
wait_ssh() {
  for ((i=0; i<20; i++)); do
    if printf 'ls /data\n' | sftp -q "${ssh_options[@]}" -b - fixture@127.0.0.1 >/dev/null 2>&1; then return 0; fi
    sleep 0.2
  done
  return 1
}
wait_dav() {
  for ((i=0; i<20; i++)); do
    if "${dav[@]}" --fail https://localhost:24443/hello.txt >/dev/null 2>&1; then return 0; fi
    sleep 0.2
  done
  return 1
}
# Start from a known payload but use a real network-produced partial destination.
rm -f "$work/sftp.partial" "$work/dav.partial"
printf 'get /data/transfers/payload.bin "%s/sftp.partial"\n' "$work" | \
  timeout 30 sftp -q "${ssh_options[@]}" -l 1024 -b - fixture@127.0.0.1 > "$work/sftp-interrupted.log" 2>&1 &
child=$!
partial_ready "$work/sftp.partial"
./fixture.sh disconnect ssh >/dev/null
rc=0; wait "$child" || rc=$?; child=
[[ $rc -ne 0 && $rc -ne 124 ]] || { echo "Unexpected SFTP interruption status $rc" >&2; exit 1; }
bytes=$(stat -c %s "$work/sftp.partial")
[[ $bytes -gt 0 && $bytes -lt 16777216 ]]
head -c "$bytes" .state/data/ssh/transfers/payload.bin | cmp - "$work/sftp.partial"
./fixture.sh reconnect ssh >/dev/null
wait_ssh
printf 'reget /data/transfers/payload.bin "%s/sftp.partial"\n' "$work" | \
  timeout 20 sftp -q "${ssh_options[@]}" -b - fixture@127.0.0.1 > "$work/sftp-resume.log" 2>&1
cmp "$work/sftp.partial" .state/data/ssh/transfers/payload.bin
printf 'PASS SFTP actual disconnect (exit %s), verified %s-byte partial, reconnect/reget and full byte comparison\n' "$rc" "$bytes"
dav=(curl --silent --show-error --max-time 30 --noproxy '*' --cacert .state/trust/ca.crt --config .state/secrets/curl.conf)
"${dav[@]}" --max-time 15 --fail --limit-rate 128k -o "$work/dav.partial" https://localhost:24443/transfers/payload.bin > "$work/dav-interrupted.log" 2>&1 &
child=$!
partial_ready "$work/dav.partial"
./fixture.sh disconnect webdav >/dev/null
rc=0; wait "$child" || rc=$?; child=
# A buffered localhost response may drain until the client deadline instead of EOF.
[[ $rc -eq 18 || $rc -eq 56 || $rc -eq 28 ]] || { echo "Unexpected HTTPS interruption status $rc" >&2; exit 1; }
bytes=$(stat -c %s "$work/dav.partial")
[[ $bytes -gt 0 && $bytes -lt 16777216 ]]
head -c "$bytes" .state/data/webdav/transfers/payload.bin | cmp - "$work/dav.partial"
./fixture.sh reconnect webdav >/dev/null
wait_dav
"${dav[@]}" --fail -C - -o "$work/dav.partial" https://localhost:24443/transfers/payload.bin
cmp "$work/dav.partial" .state/data/webdav/transfers/payload.bin
printf 'PASS HTTPS actual disconnect (exit %s), verified %s-byte partial, reconnect/range resume and full byte comparison\n' "$rc" "$bytes"
# Capture actual object evidence, mutate on the server, and re-read over the wire.
"${dav[@]}" --fail -D "$work/before.headers" -o "$work/before.txt" https://localhost:24443/changes/object.txt
etag=$(sed -n 's/^[Ee][Tt][Aa][Gg]: *//p' "$work/before.headers" | tr -d '\r')
[[ -n $etag ]]
./fixture.sh scenario mutate webdav > "$work/mutate.log"
code=$("${dav[@]}" -H "If-Match: $etag" -o "$work/changed-response" -w '%{http_code}' https://localhost:24443/changes/object.txt)
[[ $code == 412 ]]
"${dav[@]}" --fail -o "$work/after.txt" https://localhost:24443/changes/object.txt
! cmp -s "$work/before.txt" "$work/after.txt"
# A previously completed/partial destination cannot validate a changed source prefix.
head -c 65536 .state/data/webdav/transfers/payload.bin > "$work/new-prefix"
head -c 65536 "$work/dav.partial" > "$work/old-prefix"
! cmp -s "$work/new-prefix" "$work/old-prefix"
printf 'PASS external same-path source mutation: stale ETag GET 412 and prior transfer prefix fails revalidation\n'
./fixture.sh scenario reset webdav > "$work/reset.log"
printf 'Service reconnect/resume evidence only; no app durability or SMB durable-handle acceptance claim.\n'
