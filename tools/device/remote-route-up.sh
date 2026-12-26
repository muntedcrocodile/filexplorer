#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Bring up the device host's half of the remote fixture route:
#   phone 127.0.0.1:PORT -> adb reverse -> this machine 127.0.0.1:PORT -> FX_FIXTURE_HOST:PORT
# Run it only while you have the phone to yourself, and after the coordinating machine has exposed
# the fixture ports on a private network, such as a VPN. On the phone it only adds adb
# reverse entries.
# Environment: FX_FIXTURE_HOST (required), FX_PORT_SSH, FX_PORT_SFTP, FX_PORT_SMB, FX_PORT_WEBDAV,
#   FX_PORT_SFTPGO, FX_PORT_RCLONE, FX_ROUTE_MB (the most MB in a second, for servers that are near).
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib.sh
source "$here/lib.sh"
# shellcheck source=route.sh
source "$here/route.sh"
[[ -n ${FX_FIXTURE_HOST:-} ]] || die 'set FX_FIXTURE_HOST to the coordinating machine'
command -v python3 >/dev/null || die 'python3 is needed for the forwarder'
[[ ${FX_ROUTE_MB:-1} =~ ^[1-9][0-9]*$ ]] || die 'FX_ROUTE_MB must be a whole number, 1 or more'
[[ ! -e $route_pid && ! -s $route_reversed ]] || die 'a route is already recorded; run remote-route-down.sh first'

# Refuse ports that are in use. Those entries belong to someone else.
listed=$(reverse_list) || die 'cannot list adb reverse entries'
for port in "${route_ports[@]}"; do
  ! is_reversed "$listed" "$port" || die "the phone already has a reverse entry for port $port"
  ! is_listening "$port" || die "port $port is already in use on this machine"
done

mkdir -p -- "$route_state"
: > "$route_reversed"
clean_up() {
  # The terminal or output pipe may be gone. A failed message must not stop the cleanup.
  set +e
  trap '' PIPE
  echo 'The route did not come up; removing what was added.' >&2
  # A signal can arrive before the forwarder was recorded, or while its record was being written.
  [[ -z ${!:-} ]] || recorded_alive "$route_pid" || record_process "$!" "$route_pid"
  "$here/remote-route-down.sh" >&2 || true
}
trap clean_up EXIT
# Without these, a signal would leave a running adb behind that can still add its entry
# after the cleanup. With them, bash waits for the current command first.
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM
nohup python3 -I "$here/tcp_forward.py" "${route_ports[@]}" \
  >> "$route_state/forwarder.log" 2>&1 < /dev/null &
record_process "$!" "$route_pid"
for _ in {1..50}; do
  is_listening "${route_ports[-1]}" && break  # the forwarder opens them in this order
  recorded_alive "$route_pid" || die "the forwarder ended; see $route_state/forwarder.log"
  sleep 0.1
done

for port in "${route_ports[@]}"; do
  # Recorded first: adb can add the entry and still fail or be stopped before it returns.
  echo "$port" >> "$route_reversed"
  if ! error=$(device reverse --no-rebind "tcp:$port" "tcp:$port" 2>&1 >/dev/null); then
    # Someone else added this port since the check above, so the entry is not ours to remove.
    [[ $error != *'cannot rebind'* ]] || sed -i "/^$port\$/d" "$route_reversed"
    die "adb reverse failed for port $port: ${error:-no message, perhaps a timeout}"
  fi
done
"$here/remote-route-check.sh" up
trap - EXIT
