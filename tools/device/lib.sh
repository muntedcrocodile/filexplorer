# SPDX-License-Identifier: AGPL-3.0-or-later
# shellcheck shell=bash
# Shared by the helpers in this directory. Source it; don't run it.
# Exit codes everywhere: 0 pass, 1 fail, 2 could not tell (record "unclear").

die() { printf 'UNCLEAR: %s\n' "$*" >&2; exit 2; }

[[ -n ${ANDROID_SERIAL:-} ]] || die 'set ANDROID_SERIAL to the serial of the phone, from adb devices'
[[ -n ${EVIDENCE_DIR:-} ]] || die 'set EVIDENCE_DIR to a private directory outside the repository'
FX_PACKAGE=${FX_PACKAGE:-dev.muntedcrocodile.filexplorer}
[[ $FX_PACKAGE =~ ^[A-Za-z0-9_.]+$ ]] || die 'FX_PACKAGE is not a package name'
command -v adb >/dev/null || die 'adb is not on PATH'
umask 077
mkdir -p -- "$EVIDENCE_DIR"

# Every adb call names the device and is bounded, so a lost device cannot hang a script.
device() { timeout "${ADB_TIMEOUT:-30}" adb -s "$ANDROID_SERIAL" "$@" </dev/null; }

need_label() {
  [[ ${1:-} =~ ^[A-Za-z0-9][A-Za-z0-9._-]*$ ]] || die 'give a label made of letters, digits, dots, dashes or underscores'
}

# Evidence is never overwritten. Use a new label for a repeat.
new_evidence() {
  [[ ! -e $1 ]] || die "$1 already exists; use a new label"
}

# The app's uid. Match the whole package name: pm filters by substring, and other
# installed packages share this prefix.
app_uid() {
  local listing uid
  listing=$(device shell "pm list packages -U $FX_PACKAGE" | tr -d '\r') || die 'cannot query installed packages'
  uid=$(awk -v name="package:$FX_PACKAGE" '$1 == name { sub(/^uid:/, "", $2); print $2; exit }' <<< "$listing")
  [[ $uid =~ ^[0-9]+$ ]] || die "$FX_PACKAGE is not installed, or its uid is unreadable"
  printf '%s\n' "$uid"
}

# Recorded background processes. "PID START" pins one process: a reused PID has a
# different start time, so a stop can never hit somebody else's process.
# Field $2 of /proc/$1/stat, counted after the parenthesised command name.
process_field() {
  local stat
  stat=$(cat "/proc/$1/stat" 2>/dev/null) || return 1
  awk -v n="$2" '{ print $n }' <<< "${stat##*) }"
}
process_start() { process_field "$1" 20; }
record_process() { printf '%s %s\n' "$1" "$(process_start "$1")" > "$2"; }
recorded_alive() {
  local pid start
  [[ -f $1 ]] || return 1
  read -r pid start < "$1" || return 1
  [[ $pid =~ ^[0-9]+$ && $start =~ ^[0-9]+$ && $(process_start "$pid") == "$start" ]]
}
# True when the recorded process is alive but paused with SIGSTOP.
recorded_paused() {
  local pid
  recorded_alive "$1" || return 1
  read -r pid _ < "$1"
  [[ $(process_field "$pid" 1) == T ]]
}
stop_recorded() {
  local pid
  recorded_alive "$1" || return 0
  read -r pid _ < "$1"
  kill "$pid" 2>/dev/null || true
  kill -CONT "$pid" 2>/dev/null || true   # a paused process ends only once it runs again
  for _ in {1..50}; do
    recorded_alive "$1" || return 0
    sleep 0.1
  done
  die "process $pid did not stop"
}
