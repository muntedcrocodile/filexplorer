#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Stall the remote route, or end the stall: pause or resume the forwarder that
# remote-route-up.sh recorded. Connections stay open, but no data moves on any port.
# Usage: remote-route-stall.sh start|end
#        remote-route-stall.sh start --when-backup FOLDER
#        remote-route-stall.sh start --when-told
# --when-backup waits up to 60 seconds until the app has moved an original aside in FOLDER on
# the phone (a file named .fx-backup-*), and stalls at that moment.
# --when-told waits up to 120 seconds for the line "seen" on standard input, and stalls at that moment.
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib.sh
source "$here/lib.sh"
# shellcheck source=route.sh
source "$here/route.sh"
usage='usage: remote-route-stall.sh start|end, or start --when-backup FOLDER, or start --when-told'
case ${1:-} in start) signal=STOP ;; end) signal=CONT ;; *) die "$usage" ;; esac
folder=
told=
if [[ $# -eq 2 && $1 == start && $2 == --when-told ]]; then
  told=no
elif (( $# > 1 )); then
  [[ $1 == start && $2 == --when-backup && $# -eq 3 ]] || die "$usage"
  folder=${3%/}
  [[ $folder =~ ^/sdcard/[A-Za-z0-9._/-]+$ ]] || die 'give a folder under /sdcard, with only letters, digits, dots, dashes and underscores'
fi
recorded_alive "$route_pid" || die 'the recorded forwarder is not running'
read -r pid _ < "$route_pid"
if [[ -n $folder ]]; then
  # The loop runs on the phone, because one adb call per look would be too slow.
  echo "waiting for a backup file in $folder"
  seen=$(ADB_TIMEOUT=75 device shell "[ -d $folder ] || { echo missing; exit; }
    end=\$((SECONDS + 60))
    while [ \$SECONDS -lt \$end ]; do
      for f in $folder/.fx-backup-*; do [ -e \"\$f\" ] && { echo seen; exit; }; done
    done" | tr -d '\r') || die 'cannot watch the folder'
  [[ $seen != missing ]] || die "no folder $folder on the phone"
  [[ $seen == seen ]] || die 'no backup file appeared; nothing was stalled'
fi
if [[ -n $told ]]; then
  read -r -t 120 told || true
  [[ $told == seen ]] || die 'the moment did not come; nothing was stalled'
fi
kill "-$signal" "$pid" || die "cannot signal process $pid"
for _ in {1..50}; do
  if recorded_paused "$route_pid"; then now=STOP; else now=CONT; fi
  if [[ $now == "$signal" ]]; then
    recorded_alive "$route_pid" || die 'the forwarder ended'
    echo "$(date -u +%H:%M:%S.%3N) stall ${1}ed"
    exit
  fi
  sleep 0.1
done
die "process $pid did not react"
