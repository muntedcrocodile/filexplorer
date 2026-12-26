#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# List every process running as the app's uid, and judge it. Read-only on the phone.
# Usage: app-processes.sh LABEL none|app-only|no-orphans
#   none        no process may exist (after force-stop)
#   app-only    exactly the app's main process (after a shell has exited)
#   no-orphans  anything may run, but nothing re-parented to init (PPID 1)
# Two sources are combined, ps and the Uid lines in /proc, so one missing a process
# doesn't hide it.
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib.sh
source "$here/lib.sh"
need_label "${1:-}"
rule=${2:-}
case $rule in none|app-only|no-orphans) ;; *) die 'choose none, app-only or no-orphans' ;; esac
out=$EVIDENCE_DIR/processes-$1.txt
new_evidence "$out"
uid=$(app_uid)

processes=$(device shell 'ps -A -n -o UID,PID,PPID,S,TIME,NAME,ARGS' | tr -d '\r') || die 'ps failed'
uids=$(device shell 'grep -H "^Uid:" /proc/[0-9]*/status 2>/dev/null; true' | tr -d '\r') || die 'cannot read /proc'
# Both sources must show init, or an empty answer would look like a pass.
awk '$2 == 1 { found = 1 } END { exit !found }' <<< "$processes" || die 'ps does not list other processes'
grep -q '^/proc/1/status:' <<< "$uids" || die '/proc does not show other processes'

mine=$(awk -v uid="$uid" '$1 == uid' <<< "$processes")
pids=$({ awk '{ print $2 }' <<< "$mine"
         awk -v uid="$uid" '{ for (i = 2; i <= 5; i++) if ($i == uid) { split($1, part, "/"); print part[3]; break } }' <<< "$uids"
       } | grep -E '^[0-9]+$' | sort -nu || true)

{
  date -u '+checked %Y-%m-%dT%H:%M:%SZ'
  echo "uid: $uid   rule: $rule"
  echo '--- ps'
  head -n1 <<< "$processes"
  [[ -z $mine ]] || printf '%s\n' "$mine"
} > "$out"

orphans=() helpers=() main=()
for pid in $pids; do
  status=$(device shell "grep -E '^(Name|State|Pid|PPid|Uid|SigPnd|ShdPnd):' /proc/$pid/status 2>/dev/null; echo \"Cmdline: \$(tr '\\0' ' ' < /proc/$pid/cmdline 2>/dev/null)\"; echo \"CPU ticks (user system): \$(cut -d' ' -f14,15 /proc/$pid/stat 2>/dev/null)\"" | tr -d '\r') || die 'device lost while reading a process'
  grep -q '^PPid:' <<< "$status" || { echo "--- $pid ended while it was being read" >> "$out"; continue; }
  printf -- '--- /proc/%s\n%s\n' "$pid" "$status" >> "$out"
  parent=$(awk '$1 == "PPid:" { print $2 }' <<< "$status")
  command=$(sed -n 's/^Cmdline: *//p' <<< "$status")
  if [[ $parent == 1 ]]; then orphans+=("$pid")
  elif [[ ${command%% *} == "$FX_PACKAGE" ]] && ! grep -qx "$parent" <<< "$pids"; then main+=("$pid")
  else helpers+=("$pid"); fi
done

counts="main=${#main[@]} children=${#helpers[@]} orphans=${#orphans[@]}"
ok=1
case $rule in
  none) (( ${#main[@]} + ${#helpers[@]} + ${#orphans[@]} == 0 )) || ok=0 ;;
  app-only) (( ${#main[@]} == 1 && ${#helpers[@]} + ${#orphans[@]} == 0 )) || ok=0 ;;
  no-orphans) (( ${#orphans[@]} == 0 )) || ok=0 ;;
esac
if (( ok )); then verdict=PASS; else verdict=FAIL; fi
echo "$verdict: $rule, $counts${orphans[*]:+, orphan PIDs ${orphans[*]}}" | tee -a "$out"
(( ok ))
