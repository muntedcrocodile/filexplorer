#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Record the app state that adb can see, and compare it before and after a release update.
# That is an install over an older version with the same signing key (adb install -r).
# A fresh install or a restored backup is a new installation, so there compare must fail.
# Usage: app-state.sh snapshot LABEL
#        app-state.sh compare BEFORE AFTER
# Read-only on the phone. Tabs, bookmarks, connections, view settings, drafts and jobs
# live in private storage. The release build isn't debuggable and opts out of backup, so
# adb can't read them; check those in the app. The snapshot records that finding.
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib.sh
source "$here/lib.sh"

value() { sed -n "s/^$1=//p" "$EVIDENCE_DIR/app-state-$2.txt"; }

case ${1:-} in
  snapshot)
    need_label "${2:-}"
    out=$EVIDENCE_DIR/app-state-$2.txt
    new_evidence "$out"
    uid=$(app_uid)
    package=$(device shell "dumpsys package $FX_PACKAGE" | tr -d '\r') || die 'cannot read the package record'
    first() { sed -nE "s/.*$1.*/\\1/p" <<< "$package" | head -n1; }
    ops=$(device shell "appops get $FX_PACKAGE MANAGE_EXTERNAL_STORAGE" 2>&1 | tr -d '\r' | sed 's/;.*//' | paste -sd ';') || true
    # The part cut off above is the time of last use, which differs in every snapshot.
    probe=$(device shell "run-as $FX_PACKAGE ls files 2>&1; echo \"exit \$?\"" | tr -d '\r' | paste -sd ';') || true
    grants=$(device shell 'dumpsys activity permissions' 2>/dev/null | tr -d '\r' |
      awk -v uid="$uid" '/\* UID [0-9]+ holds:/ { mine = ($3 == uid) } mine') || true
    {
      echo "uid=$uid"
      echo "versionCode=$(first 'versionCode=([0-9]+)')"
      echo "firstInstallTime=$(first 'firstInstallTime=(.*)$')"
      echo "dataDir=$(first '[^a-zA-Z]dataDir=([^ ]+)')"
      echo "signer=$(first 'signatures=PackageSignatures\{.*signatures:\[([^]]*)\].*past')"
      echo "notifications=$(first 'POST_NOTIFICATIONS: granted=([a-z]+)')"
      echo "allFilesAccess=$ops"
      echo "runAs=$probe"
      echo '--- document grants adb can see (empty may mean unavailable)'
      printf '%s\n' "$grants"
    } > "$out"
    cat "$out"
    if [[ $probe == *'exit 0' ]]; then
      echo 'NOTE: run-as worked, so this is a debuggable build and not the release APK' | tee -a "$out"
    else
      echo 'NOTE: private app state is not readable through adb; use the app' | tee -a "$out"
    fi
    ;;
  compare)
    need_label "${2:-}"; need_label "${3:-}"
    for label in "$2" "$3"; do [[ -f $EVIDENCE_DIR/app-state-$label.txt ]] || die "no snapshot $label"; done
    out=$EVIDENCE_DIR/app-state-compare-$2-$3.txt
    new_evidence "$out"
    status=0
    say() { echo "$*" | tee -a "$out"; }
    for key in uid firstInstallTime dataDir signer notifications allFilesAccess; do
      before=$(value "$key" "$2") after=$(value "$key" "$3")
      if [[ -z $before || -z $after ]]; then say "unclear $key: not reported"; (( status == 1 )) || status=2
      elif [[ $before == "$after" ]]; then say "same    $key"
      else say "CHANGED $key: $before -> $after"; status=1; fi
    done
    before=$(value versionCode "$2") after=$(value versionCode "$3")
    if [[ ! $before =~ ^[0-9]+$ || ! $after =~ ^[0-9]+$ ]]; then say 'unclear versionCode'; (( status == 1 )) || status=2
    elif (( after > before )); then say "newer   versionCode: $before -> $after"
    else say "FAIL    versionCode did not increase: $before -> $after"; status=1; fi
    case $status in
      0) say 'PASS: same installation, newer version' ;;
      1) say 'FAIL: the installation changed or the version did not increase' ;;
      2) say 'UNCLEAR: some fields were not reported' ;;
    esac
    exit "$status"
    ;;
  *) die 'usage: app-state.sh snapshot LABEL | compare BEFORE AFTER' ;;
esac
