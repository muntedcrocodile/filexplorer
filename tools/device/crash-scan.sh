#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Find the app's crashes and ANRs in a finished capture. Never touches the phone.
# Usage: crash-scan.sh LABEL
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib.sh
source "$here/lib.sh"
need_label "${1:-}"
log=$EVIDENCE_DIR/logcat-$1.log
crash=$EVIDENCE_DIR/crash-buffer-$1.log
out=$EVIDENCE_DIR/crash-scan-$1.txt
[[ -s $log ]] || die "$log is missing or empty"
[[ -f $crash ]] || die "$crash is missing; run logcat.sh stop first"
[[ ! -e $EVIDENCE_DIR/logcat-$1.pid ]] || die 'the capture is still running or ended early'

name=${FX_PACKAGE//./\\.}
short=${FX_PACKAGE: -15}      # the kernel keeps the last 15 characters of the process name
short=${short//./\\.}
end='([^A-Za-z0-9_.]|$)'      # other installed packages share this package's prefix
bad="Process: $name$end|ANR in $name$end|am_(crash|anr): .*[,\[]$name$end"
bad+="|Fatal signal .*\($short\)|>>> .*($name|libfilexplorer_[a-z]+\.so).* <<<|>>> -?(fish|sh) .*<<<"
info="(am_kill|am_proc_died|am_low_memory|lowmemorykiller).*$name$end|(FXTerminal|FXJobs|FXWorkspace|FXEditor)"

found=$(grep -HnE -- "$bad" "$log" "$crash" || [[ $? -eq 1 ]]) || die 'the logs could not be searched'
{
  echo '--- crashes and ANRs'
  if [[ -n $found ]]; then printf '%s\n' "$found"; else echo none; fi
  echo '--- context, not failures by themselves (kills, app warnings)'
  grep -nE -- "$info" "$log" | tail -n 200 || true
  echo "--- crash buffer: $(wc -l < "$crash") lines"
} > "$out"
if [[ -n $found ]]; then
  cat "$out"
  # Read the surrounding stack traces in the logs before writing the report.
  echo "FAIL: $(wc -l <<< "$found") matching lines" | tee -a "$out"
  exit 1
fi
echo "PASS: no crash or ANR for $FX_PACKAGE in $(wc -l < "$log") lines" | tee -a "$out"
