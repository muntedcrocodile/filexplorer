#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
set -euo pipefail
umask 077
work=$(mktemp -d)
cleanup() {
  if declare -p dav >/dev/null 2>&1; then
    "${dav[@]}" -X DELETE https://webdav/smoke-collection/ >/dev/null 2>&1 || true
  fi
  rm -rf "$work"
}
trap cleanup EXIT
mkdir -p /state/results
exec > >(tee /state/results/smoke.log) 2>&1
pass() { printf 'PASS %s\n' "$*"; }
fail() { printf 'FAIL %s\n' "$*" >&2; exit 1; }
expect_rc() {
  local expected=$1 actual=0; shift
  "$@" >"$work/negative.out" 2>"$work/negative.err" || actual=$?
  [[ $actual == "$expected" ]] || { cat "$work/negative.err"; fail "expected status $expected; got $actual"; }
}
ssh_options=(-F /dev/null -o IdentityAgent=none -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes
  -o UserKnownHostsFile=/state/trust/known_hosts.internal -o GlobalKnownHostsFile=/dev/null
  -o ConnectTimeout=3 -o ConnectionAttempts=1 -i /state/secrets/client_key)
sftp_key() { timeout 15 sftp -q "${ssh_options[@]}" -o BatchMode=yes -b - "fixture@$1"; }
# Wait for actual authentication, not just an open TCP socket; 30 bounded attempts.
ready=0
for ((attempt=0; attempt<30; attempt++)); do
  if timeout 4 ssh "${ssh_options[@]}" -o BatchMode=yes fixture@ssh true 2>/dev/null; then ready=1; break; fi
  sleep 1
done
[[ $ready == 1 ]] || fail 'interactive SSH not ready'
for service in ssh sftp-only; do
  printf 'ls -la /data\nget /data/hello.txt %s/hello\nget "/data/space dir/café 雪 🦎.txt" %s/unicode\nput %s/hello /data/smoke-upload.txt\nrename /data/smoke-upload.txt /data/smoke-renamed.txt\nrm /data/smoke-renamed.txt\n' \
    "$work" "$work" "$work" | sftp_key "$service" > "$work/sftp-$service.log"
  cmp "$work/hello" "/state/data/$service/hello.txt"
  cmp "$work/unicode" "/state/data/$service/space dir/café 雪 🦎.txt"
  grep -q '\.hidden' "$work/sftp-$service.log"
  grep -q 'link-file' "$work/sftp-$service.log"
  pass "$service: strict host-key SFTP list/read/write/rename/delete + Unicode/hidden/link listing"
  printf 'get /data/hello.txt %s/password-hello\n' "$work" | timeout 15 \
    sshpass -f /state/secrets/password sftp -q "${ssh_options[@]}" \
      -o PubkeyAuthentication=no -o PreferredAuthentications=password -o BatchMode=no -b - "fixture@$service" >/dev/null
  cmp "$work/password-hello" "/state/data/$service/hello.txt"
  pass "$service: password SFTP authentication"
  encrypted_options=("${ssh_options[@]:0:${#ssh_options[@]}-2}" -i /state/secrets/client_key_encrypted)
  printf 'get /data/hello.txt %s/encrypted-hello\n' "$work" | timeout 15 \
    sshpass -P 'Enter passphrase' -f /state/secrets/key-passphrase \
      sftp -q "${encrypted_options[@]}" -o BatchMode=no -b - "fixture@$service" >/dev/null
  cmp "$work/encrypted-hello" "/state/data/$service/hello.txt"
  pass "$service: passphrase-protected key SFTP authentication"
done
# The Go servers listen on 2022 and serve files from /. They start more slowly than sshd.
for service in sftpgo rclone; do
  ready=0
  for ((attempt=0; attempt<30; attempt++)); do
    if printf 'ls\n' | timeout 4 sftp -q -P 2022 "${ssh_options[@]}" -o BatchMode=yes -o HostKeyAlias="$service" \
      -b - "fixture@$service" >/dev/null 2>&1; then ready=1; break; fi
    sleep 1
  done
  [[ $ready == 1 ]] || fail "$service not ready"
  printf 'get /hello.txt %s/go-hello\nput %s/go-hello /smoke-upload.txt\nrename /smoke-upload.txt /smoke-renamed.txt\nrm /smoke-renamed.txt\n' \
    "$work" "$work" | timeout 15 sftp -q -P 2022 "${ssh_options[@]}" -o BatchMode=yes -o HostKeyAlias="$service" \
      -b - "fixture@$service" >/dev/null
  cmp "$work/go-hello" "/state/data/$service/hello.txt"
  pass "$service: strict host-key SFTP read/write/rename/delete"
done
printf 'deliberately-wrong\n' > "$work/wrong-password"
expect_rc 5 timeout 10 sshpass -f "$work/wrong-password" ssh "${ssh_options[@]}" \
  -o PubkeyAuthentication=no -o PreferredAuthentications=password fixture@ssh true
pass 'SSH wrong password rejected'
# Shell request without a command, followed by multiple stdin writes in one session.
{
  printf 'stty -echo\n'
  printf 'test -t 0 && test -t 1 && test -t 2 && printf "\\nFX_PTY_OK\\n"\n'
  printf 'fixture_state=kept\ncd /data/"space dir"\n'
  printf 'test "$fixture_state" = kept && test "$PWD" = "/data/space dir" && printf "\\nFX_STATE_OK\\n"\n'
  printf 'stty size\nexit\n'
} | timeout 15 ssh -tt "${ssh_options[@]}" -o BatchMode=yes fixture@ssh > "$work/shell.log" 2>&1
tr -d '\r' < "$work/shell.log" > "$work/shell-clean.log"
grep -qx FX_PTY_OK "$work/shell-clean.log"
grep -qx FX_STATE_OK "$work/shell-clean.log"
pass 'SSH requested real interactive shell + PTY, isatty on fd 0/1/2, persistent variable/cwd'
# Exec is available for nopty, but must not be mistaken for terminal capability.
timeout 10 sshpass -f /state/secrets/password ssh "${ssh_options[@]}" \
  -o PubkeyAuthentication=no nopty@ssh 'printf EXEC_OK' | grep -qx EXEC_OK
expect_rc 255 timeout 10 sshpass -f /state/secrets/password ssh -tt "${ssh_options[@]}" \
  -o PubkeyAuthentication=no nopty@ssh 'printf UNEXPECTED'
grep -q 'PTY allocation request failed' "$work/negative.err"
pass 'nopty: exec succeeds; PTY request explicitly rejected'
expect_rc 255 timeout 10 ssh -tt "${ssh_options[@]}" -o BatchMode=yes fixture@sftp-only true
grep -q 'PTY allocation request failed' "$work/negative.err"
expect_rc 1 timeout 10 ssh -T "${ssh_options[@]}" -o BatchMode=yes fixture@sftp-only 'printf UNEXPECTED'
grep -q 'This service allows sftp connections only' "$work/negative.out"
pass 'SFTP-only: SFTP succeeds independently; PTY and command shell rejected'
read -r kind key _ < /state/trust/sftp-only-host.pub
printf 'ssh %s %s\n' "$kind" "$key" > "$work/wrong-hosts"
# Put this override first: OpenSSH uses the first obtained value.
expect_rc 255 timeout 10 ssh -o UserKnownHostsFile="$work/wrong-hosts" "${ssh_options[@]}" -o BatchMode=yes fixture@ssh true
grep -q 'REMOTE HOST IDENTIFICATION HAS CHANGED' "$work/negative.err"
pass 'SSH mismatched pinned host key rejected'
# SMB uses the same pinned client implementation as the server, with SMB3 minimum.
smb=(smbclient //smb/files -A /state/secrets/smb.auth -m SMB3
  '--option=client min protocol=SMB3_00' --client-protection=encrypt -t 10)
timeout 15 "${smb[@]}" -d 3 -c "ls; get hello.txt $work/smb-hello; put $work/smb-hello smoke-upload.txt; rename smoke-upload.txt smoke-renamed.txt; del smoke-renamed.txt" > "$work/smb.log" 2>&1
cmp "$work/smb-hello" /state/data/smb/hello.txt
pass 'SMB3 encrypted authenticated list/read/write/rename/delete'
if timeout 15 smbclient //smb/files -A /state/secrets/smb-wrong.auth -m SMB3 --client-protection=encrypt -c ls > "$work/smb-bad.log" 2>&1; then fail 'SMB accepted bad credentials'; fi
grep -q NT_STATUS_LOGON_FAILURE "$work/smb-bad.log"
pass 'SMB bad credentials rejected'
if timeout 15 smbclient //smb/files -A /state/secrets/smb.auth -m SMB2 \
  '--option=client min protocol=SMB2_02' -c ls > "$work/smb2.log" 2>&1; then fail 'server accepted SMB2'; fi
grep -Eq 'protocol negotiation failed|NT_STATUS_NOT_SUPPORTED' "$work/smb2.log"
pass 'SMB2 negotiation rejected (SMB3 minimum)'
# DAV tests verify TLS chain and hostname without --insecure or global CA installation.
curl_base=(curl --silent --show-error --max-time 15 --noproxy '*')
dav=("${curl_base[@]}" --cacert /state/trust/ca.crt --config /state/secrets/curl.conf)
expect_rc 60 "${curl_base[@]}" https://webdav/hello.txt
pass 'HTTPS untrusted private CA fails certificate validation'
expect_rc 60 "${curl_base[@]}" --cacert /state/trust/ca.crt \
  --connect-to wrong.invalid:443:webdav:443 https://wrong.invalid/hello.txt
grep -qi 'no alternative certificate subject name' "$work/negative.err"
pass 'HTTPS trusted CA with wrong hostname fails certificate validation'
code=$("${curl_base[@]}" --cacert /state/trust/ca.crt -o /dev/null -w '%{http_code}' https://webdav/)
[[ $code == 401 ]] || fail 'DAV anonymous request not 401'
code=$("${curl_base[@]}" --cacert /state/trust/ca.crt --config /state/secrets/curl-wrong.conf -o /dev/null -w '%{http_code}' https://webdav/)
[[ $code == 401 ]] || fail 'DAV wrong password not 401'
pass 'HTTPS anonymous and wrong-password requests rejected with 401'
code=$("${dav[@]}" -X PROPFIND -H 'Depth: 1' -o "$work/propfind.xml" -w '%{http_code}' https://webdav/)
[[ $code == 207 ]] || fail 'DAV PROPFIND not 207'
grep -q '.hidden' "$work/propfind.xml"
"${dav[@]}" --fail https://webdav/space%20dir/caf%C3%A9%20%E9%9B%AA%20%F0%9F%A6%8E.txt > "$work/dav-unicode"
cmp "$work/dav-unicode" '/state/data/webdav/space dir/café 雪 🦎.txt'
code=$("${dav[@]}" -r 0-4095 -o "$work/range" -w '%{http_code}' https://webdav/transfers/payload.bin)
[[ $code == 206 ]] || fail 'DAV range not 206'
head -c 4096 /state/data/webdav/transfers/payload.bin | cmp - "$work/range"
pass 'HTTPS DAV PROPFIND 207, hidden/Unicode GET and byte range 206'
request() {
  local expected=$1; shift
  local code
  code=$("${dav[@]}" -o "$work/response" -w '%{http_code}' "$@")
  [[ $code == "$expected" ]] || fail "DAV expected $expected got $code: $*"
}
request 201 -X MKCOL https://webdav/smoke-collection/
request 201 -T /state/data/webdav/hello.txt https://webdav/smoke-collection/one.txt
request 201 -X COPY -H 'Destination: https://webdav/smoke-collection/two.txt' https://webdav/smoke-collection/one.txt
request 201 -X MOVE -H 'Destination: https://webdav/smoke-collection/three.txt' https://webdav/smoke-collection/two.txt
"${dav[@]}" --fail -D "$work/headers" https://webdav/smoke-collection/one.txt > "$work/one"
etag=$(sed -n 's/^[Ee][Tt][Aa][Gg]: *//p' "$work/headers" | tr -d '\r')
[[ -n $etag ]] || fail 'DAV missing ETag'
printf 'new object with a changed length\n' > "$work/new"
request 204 -T "$work/new" https://webdav/smoke-collection/one.txt
request 412 -H "If-Match: $etag" -T "$work/one" https://webdav/smoke-collection/one.txt
request 204 -X DELETE https://webdav/smoke-collection/
pass 'HTTPS DAV MKCOL/PUT/COPY/MOVE/DELETE and stale If-Match 412'
# Preserve only bounded sanitized evidence, not request credentials or whole wire traces.
cp "$work/propfind.xml" /state/results/propfind.xml
cp "$work/smb.log" /state/results/smb.log
cp "$work/shell-clean.log" /state/results/ssh-shell.log
printf 'All protocol smoke checks passed. These are service tests, not app/backend acceptance.\n'
