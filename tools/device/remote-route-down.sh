#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Remove only what remote-route-up.sh added: its adb reverse entries, one by one, and its
# forwarder by recorded PID. Safe when nothing is up, and safe to run again while you hold the
# phone. If you released it in between, an entry with one of our ports may be someone else's.
# Never use "adb reverse --remove-all": other work shares the phone's reverse list.
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib.sh
source "$here/lib.sh"
# shellcheck source=route.sh
source "$here/route.sh"

# Only entries that look exactly like ours are removed. The record of a port goes away
# only when a new listing no longer shows its entry, so a failed removal can be repeated.
remove_entries() {
  local listed port recorded left=()
  [[ -s $route_reversed ]] || { rm -f -- "$route_reversed"; return 0; }
  mapfile -t recorded < "$route_reversed"
  listed=$(reverse_list) || return 1
  for port in "${recorded[@]}"; do
    ! is_ours "$listed" "$port" || device reverse --remove "tcp:$port" || true
  done
  listed=$(reverse_list) || return 1
  for port in "${recorded[@]}"; do
    ! is_ours "$listed" "$port" || left+=("$port")
  done
  if (( ${#left[@]} )); then printf '%s\n' "${left[@]}" > "$route_reversed"; return 1; fi
  rm -f -- "$route_reversed"
}

problem=0
remove_entries || problem=1
stop_recorded "$route_pid"
rm -f -- "$route_pid"
(( ! problem )) || die "some reverse entries may still be on the phone; they stay recorded in $route_reversed, so run this again"
"$here/remote-route-check.sh" down
