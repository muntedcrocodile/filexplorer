#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Check the route and save the result as evidence. Changes nothing.
# Usage: remote-route-check.sh up|down
#   up    every port has our reverse entry, and the right kind of server answers on it
#   down  no port has a reverse entry or a listener on this machine
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib.sh
source "$here/lib.sh"
# shellcheck source=route.sh
source "$here/route.sh"
want=${1:-}
case $want in up|down) ;; *) die 'usage: remote-route-check.sh up|down' ;; esac
listed=$(reverse_list) || die 'cannot list adb reverse entries'
out=$EVIDENCE_DIR/remote-route-$want-$(date -u +%Y%m%dT%H%M%SZ)-$$.txt

status=0
silent=
if [[ $want == up ]]; then
  command -v python3 >/dev/null || die 'python3 is needed to check the servers'
  if recorded_paused "$route_pid"; then silent='not asked, the forwarder is paused; run remote-route-stall.sh end'
  elif [[ -e $route_pid ]] && ! recorded_alive "$route_pid"; then silent='not asked, the forwarder is not running'; fi
fi
for i in "${!route_ports[@]}"; do
  port=${route_ports[i]}
  if is_ours "$listed" "$port"; then reverse=present
  elif is_reversed "$listed" "$port"; then reverse='of something else'
  else reverse=absent; fi
  if [[ $want == up ]]; then
    if [[ -n $silent ]]; then server=$silent; status=1
    else server=$(probe_server "${route_kinds[i]}" "$port") || status=1; fi
    server="${route_kinds[i]} server: ${server:-gave no result}"
    [[ $reverse == present ]] || status=1
  else
    if is_listening "$port"; then server='local port still listening'; else server='local port closed'; fi
    [[ $reverse == absent && $server == 'local port closed' ]] || status=1
  fi
  echo "${route_names[i]} $port: reverse entry $reverse, $server"
done > "$out"
if (( status )); then echo "FAIL: the route is not $want" >> "$out"; else echo "PASS: the route is $want" >> "$out"; fi
cat "$out"
exit "$status"
