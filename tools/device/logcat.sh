#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Capture logcat for a run.
# Usage: logcat.sh start LABEL   (clears the phone's log buffers first)
#        logcat.sh stop LABEL    (stops only the capture this script started, then
#                                 saves the crash buffer)
# Clearing the buffers is the only change on the phone. The capture's PID is kept in
# $EVIDENCE_DIR/logcat-LABEL.pid.
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib.sh
source "$here/lib.sh"
need_label "${2:-}"
log=$EVIDENCE_DIR/logcat-$2.log
crash=$EVIDENCE_DIR/crash-buffer-$2.log
pidfile=$EVIDENCE_DIR/logcat-$2.pid

case ${1:-} in
  start)
    new_evidence "$log"
    device logcat -b main,system,events,crash -c || die 'cannot clear the log buffers'
    nohup adb -s "$ANDROID_SERIAL" logcat -b main,system,events,crash -v threadtime \
      > "$log" 2> "$log.err" < /dev/null &
    record_process "$!" "$pidfile"
    sleep 1
    recorded_alive "$pidfile" || die "the capture ended at once; see $log.err"
    echo "PASS: capturing to $log, PID $(cut -d' ' -f1 "$pidfile")"
    ;;
  stop)
    [[ -f $pidfile ]] || die "no capture was started with label $2"
    ended=0
    recorded_alive "$pidfile" || ended=1
    stop_recorded "$pidfile"
    [[ -e $crash ]] || device logcat -b crash -d -v threadtime > "$crash" || { rm -f -- "$crash"; die 'cannot read the crash buffer'; }
    if (( ended )); then die 'the capture had already ended, so the log may have a gap'; fi
    rm -f -- "$pidfile"
    echo "PASS: stopped; $(wc -l < "$log") lines, crash buffer in $crash"
    ;;
  *) die 'usage: logcat.sh start|stop LABEL' ;;
esac
