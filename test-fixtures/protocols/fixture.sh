#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
export FIXTURE_UID FIXTURE_GID
FIXTURE_UID=$(id -u)
FIXTURE_GID=$(id -g)
# Keep separate checkouts from stopping each other's containers/networks.
project="fx-proto-$(printf '%s' "$PWD" | sha256sum | cut -c1-12)"
# The published loopback ports, with the same names and defaults as in compose.yaml.
port_ssh=${FIXTURE_PORT_SSH:-22222}
port_sftp=${FIXTURE_PORT_SFTP:-22223}
port_sftpgo=${FIXTURE_PORT_SFTPGO:-22224}
port_rclone=${FIXTURE_PORT_RCLONE:-22225}
port_smb=${FIXTURE_PORT_SMB:-24445}
port_webdav=${FIXTURE_PORT_WEBDAV:-24443}
compose() { docker compose -p "$project" -f "$PWD/compose.yaml" "$@"; }
need_state() {
  [[ -f .state/initialized ]] || { echo 'Run ./fixture.sh init first.' >&2; exit 1; }
  [[ $(<.state/initialized) == v2 ]] ||
    { echo 'This state lacks the Go SFTP servers. Run ./fixture.sh cleanup, then init.' >&2; exit 1; }
  # Transfers between hosts can relax directory modes; restore the private boundary.
  chmod 700 .state
  find .state/secrets -type d -exec chmod 700 {} +
}
need_docker() {
  command -v docker >/dev/null || { echo 'Docker unavailable; install/start Docker externally, then retry once.' >&2; exit 1; }
  docker compose version >/dev/null
  local version
  version=$(docker info --format '{{.ServerVersion}}') || { echo 'Docker daemon unavailable.' >&2; exit 1; }
  [[ ${version%%.*} -ge 28 ]] || { echo 'Docker >=28 required for localhost port isolation.' >&2; exit 1; }
}
endpoints() {
  need_state
  cat <<INFO
Project: $project
SSH + SFTP: 127.0.0.1:$port_ssh (fixture; shell and SFTP both /data)
SSH PTY denied: 127.0.0.1:$port_ssh (nopty; exec permitted, PTY denied)
SFTP only: 127.0.0.1:$port_sftp (fixture; /data; shell and PTY unavailable)
SFTPGo: 127.0.0.1:$port_sftpgo (fixture; client key only; files at /)
rclone serve sftp: 127.0.0.1:$port_rclone (fixture; client key only; files at /)
SMB 3: 127.0.0.1:$port_smb / files (fixture; domain FIXTURE; signing + encryption required)
HTTPS WebDAV: https://localhost:$port_webdav/ (fixture)
Disposable password file: $PWD/.state/secrets/password
Client private key: $PWD/.state/secrets/client_key
Passphrase-protected client key: $PWD/.state/secrets/client_key_encrypted
Key passphrase file: $PWD/.state/secrets/key-passphrase
SMB authentication file: $PWD/.state/secrets/smb.auth
curl authentication config: $PWD/.state/secrets/curl.conf
Pinned SSH known_hosts: $PWD/.state/trust/known_hosts
Private CA certificate (public): $PWD/.state/trust/ca.crt
Server certificate (public): $PWD/.state/trust/server.crt
INFO
  ssh-keygen -lf .state/trust/ssh-host.pub
  ssh-keygen -lf .state/trust/sftp-only-host.pub
  ssh-keygen -lf .state/trust/sftpgo-host.pub
  ssh-keygen -lf .state/trust/rclone-host.pub
  openssl x509 -in .state/trust/ca.crt -noout -fingerprint -sha256 -dates
  openssl x509 -in .state/trust/server.crt -noout -fingerprint -sha256 -dates
}
case "${1:-help}" in
  doctor)
    for tool in docker bash sha256sum ssh-keygen openssl curl ssh sftp timeout; do command -v "$tool" || true; done
    need_docker
    docker compose version
    docker info --format 'Docker server {{.ServerVersion}} ({{.OSType}}/{{.Architecture}})'
    ;;
  build) need_docker; timeout 600 docker compose -p "$project" -f "$PWD/compose.yaml" build ssh ;;
  init)
    need_docker
    [[ $FIXTURE_UID -ne 0 && $FIXTURE_GID -ne 0 ]] || { echo 'Run as an ordinary non-root user.' >&2; exit 1; }
    [[ ! -e .state/initialized ]] || { echo 'Already initialized.'; exit 0; }
    mkdir -p .state
    chmod 700 .state
    timeout 600 docker compose -p "$project" -f "$PWD/compose.yaml" build ssh
    compose run --rm --no-deps setup
    endpoints
    ;;
  up)
    need_docker; need_state
    compose up -d --no-build ssh sftp-only sftpgo rclone smb webdav
    # The smoke check is bounded; up alone does not assert protocol health.
    compose ps
    ;;
  status) need_docker; compose ps --all ;;
  endpoints) endpoints ;;
  smoke)
    need_docker; need_state
    compose run --rm --no-deps client
    # Also cross the actual host-published boundaries (not just container DNS).
    # known_hosts names the default ports, so look the keys up under those names.
    for service in "$port_ssh 22222 /data" "$port_sftp 22223 /data" "$port_sftpgo 22224 ." "$port_rclone 22225 ."; do
      read -r port known_port folder <<< "$service"
      printf 'ls %s\nquit\n' "$folder" | timeout 15 sftp -q -b - -P "$port" \
        -F /dev/null -i .state/secrets/client_key \
        -o HostKeyAlias="[127.0.0.1]:$known_port" \
        -o IdentityAgent=none -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes \
        -o UserKnownHostsFile="$PWD/.state/trust/known_hosts" \
        -o GlobalKnownHostsFile=/dev/null -o BatchMode=yes fixture@127.0.0.1 >/dev/null
    done
    curl --silent --show-error --fail --max-time 15 --noproxy '*' \
      --cacert .state/trust/ca.crt --config .state/secrets/curl.conf \
      "https://localhost:$port_webdav/hello.txt" | cmp - .state/data/webdav/hello.txt
    if [[ $(uname -s) == Linux ]]; then
      docker run --rm --network host \
        --mount "type=bind,src=$PWD/.state/secrets/smb.auth,dst=/auth,readonly" \
        --entrypoint /usr/bin/timeout \
        "local/filexplorer-protocols:v2-$FIXTURE_UID-$FIXTURE_GID" \
        15 smbclient //127.0.0.1/files -p "$port_smb" -A /auth -m SMB3 \
        "--option=client min protocol=SMB3_00" --client-protection=encrypt -c ls >/dev/null
      printf 'PASS host-published SMB3 encrypted authentication\n'
    else
      printf 'SKIP host-published SMB check: Linux host networking required; container-network SMB was tested\n'
    fi
    printf 'PASS host-published SFTP x4 and trusted HTTPS GET\n'
    ;;
  recovery-smoke) need_docker; need_state; /bin/bash scripts/recovery-smoke.sh ;;
  scenario)
    need_docker; need_state
    compose run --rm --no-deps --entrypoint /bin/bash setup /opt/fixture/scripts/scenario.sh "${@:2}"
    ;;
  disconnect|reconnect)
    need_docker; need_state
    service=${2:-}
    case "$service" in ssh|sftp-only|sftpgo|rclone|smb|webdav) ;; *) echo 'Choose ssh, sftp-only, sftpgo, rclone, smb or webdav.' >&2; exit 2;; esac
    if [[ $1 == disconnect ]]; then compose stop -t 2 "$service"; else compose up -d --no-build "$service"; fi
    ;;
  stop) need_docker; compose down --timeout 3 --remove-orphans ;;
  cleanup)
    need_docker
    compose down --timeout 3 --remove-orphans
    # All files live in this exact ignored state directory; no named data volumes.
    if [[ -d .state ]]; then
      compose run --rm --no-deps --entrypoint /bin/bash setup -c 'find /state -mindepth 1 -delete'
      compose down --timeout 3 --remove-orphans
      rmdir .state
    fi
    printf 'Removed disposable data, credentials and trust. Image/build cache retained.\n'
    ;;
  logs) need_docker; compose logs --tail 60 "${@:2}" ;;
  *)
    echo 'Usage: ./fixture.sh doctor|build|init|up|status|endpoints|smoke|recovery-smoke|stop|cleanup'
    echo '       ./fixture.sh scenario reset|mutate|replace|sparse|large-directory [service]'
    echo '       ./fixture.sh disconnect|reconnect ssh|sftp-only|sftpgo|rclone|smb|webdav'
    ;;
esac
