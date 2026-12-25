#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
set -euo pipefail
umask 077
source /opt/fixture/scripts/data.sh
[[ ! -e /state/initialized ]] || { echo 'Already initialized; use cleanup to generate new trust.' >&2; exit 1; }
[[ ! -e /state/secrets ]] || { echo 'Incomplete setup; cleanup before retrying.' >&2; exit 1; }
mkdir -p /state/{secrets,trust,data,results}
for service in ssh sftp-only sftpgo rclone smb webdav; do
  mkdir -p "/state/secrets/$service"
  seed_tree "/state/data/$service"
  (cd "/state/data/$service"; find . -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum) > "/state/results/baseline-$service.sha256"
done
# Client encrypted key and an unencrypted automation-only key, never an agent/user key.
openssl rand -hex 24 > /state/secrets/password
openssl rand -hex 24 > /state/secrets/key-passphrase
ssh-keygen -q -t ed25519 -N '' -C filexplorer-smoke -f /state/secrets/client_key
ssh-keygen -q -t ed25519 -N "$(cat /state/secrets/key-passphrase)" -C filexplorer-encrypted -f /state/secrets/client_key_encrypted
for service in ssh sftp-only sftpgo rclone; do
  ssh-keygen -q -t ed25519 -N '' -C "filexplorer-$service" -f "/state/secrets/$service/host_ed25519"
  cat /state/secrets/client_key{,_encrypted}.pub > "/state/secrets/$service/authorized_keys"
  cp /state/secrets/password "/state/secrets/$service/password"
  cp "/state/secrets/$service/host_ed25519.pub" "/state/trust/$service-host.pub"
done
cp /state/secrets/password /state/secrets/smb/password
# Credentials supplied via files, not command arguments or environment diagnostics.
{
  printf 'username = fixture\npassword = '; cat /state/secrets/password
  printf 'domain = FIXTURE\n'
} > /state/secrets/smb.auth
printf 'user = "fixture:%s"\n' "$(cat /state/secrets/password)" > /state/secrets/curl.conf
printf 'user = "fixture:deliberately-wrong"\n' > /state/secrets/curl-wrong.conf
printf 'username = fixture\npassword = deliberately-wrong\ndomain = FIXTURE\n' > /state/secrets/smb-wrong.auth
openssl req -x509 -newkey rsa:3072 -nodes -sha256 -days 3650 \
  -subj '/CN=FileXplorer disposable fixture CA' \
  -addext 'basicConstraints=critical,CA:TRUE' -addext 'keyUsage=critical,keyCertSign,cRLSign' \
  -keyout /state/secrets/ca.key -out /state/trust/ca.crt 2>/dev/null
openssl req -new -newkey rsa:3072 -nodes -sha256 -subj '/CN=localhost' \
  -keyout /state/secrets/webdav/server.key -out /state/secrets/server.csr 2>/dev/null
cat > /state/secrets/server.ext <<'EXT'
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=DNS:localhost,DNS:webdav,IP:127.0.0.1,IP:10.0.2.2
EXT
openssl x509 -req -sha256 -days 825 -set_serial 2 -in /state/secrets/server.csr \
  -CA /state/trust/ca.crt -CAkey /state/secrets/ca.key -extfile /state/secrets/server.ext \
  -out /state/secrets/webdav/server.crt 2>/dev/null
cp /state/secrets/webdav/server.crt /state/trust/server.crt
htpasswd -i -B -c /state/secrets/webdav/htpasswd fixture < /state/secrets/password >/dev/null 2>&1
# Trust derived from generated keys, never trust-on-first-use ssh-keyscan output.
for pair in 'ssh 22222' 'sftp-only 22223' 'sftpgo 22224' 'rclone 22225'; do
  read -r service port <<< "$pair"
  read -r kind key _ < "/state/trust/$service-host.pub"
  printf '[127.0.0.1]:%s,[localhost]:%s %s %s\n' "$port" "$port" "$kind" "$key" >> /state/trust/known_hosts
  printf '%s %s %s\n' "$service" "$kind" "$key" >> /state/trust/known_hosts.internal
done
cp /fixture-packages.txt /state/results/packages.txt
# Public trust artifacts may be exported; private state remains behind a 0700 root.
chmod -R u=rwX,go= /state
chmod 644 /state/trust/*
find /state/data -type d -exec chmod 755 {} +
find /state/data -type f -exec chmod 644 {} +
# sshd StrictModes requires authorized_keys not be writable by others.
chown -R fixture:fixture /state
printf 'v2\n' > /state/initialized
chown fixture:fixture /state/initialized
printf 'Initialized disposable data and trust; no credentials printed.\n'
