#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
case ${1:-} in
 ssh|sftp-only)
  password=$(cat /secrets/password)
  printf 'fixture:%s\nnopty:%s\n' "$password" "$password" | chpasswd
  unset password
  usermod -d /data fixture
  config=/opt/filexplorer-h2/sshd.conf
  [[ $1 != sftp-only ]] || config=/opt/filexplorer-h2/sftp-only-proxy.conf
  /usr/sbin/sshd -t -f "$config"
  exec /usr/sbin/sshd -D -e -f "$config"
  ;;
 *) echo 'H2 container entrypoint requires an owned SSH fixture mode' >&2; exit 2;;
esac
