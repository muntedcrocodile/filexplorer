# SPDX-License-Identifier: Apache-2.0
# HOST EXPERIMENT ONLY. This candidate is not a proven navigation implementation.
# Requests and reports use a socket, NEVER the terminal command input stream.
zmodload zsh/system || exit 90
zmodload zsh/parameter || exit 90
zmodload zsh/zle || exit 90
setopt no_beep no_nomatch
unsetopt prompt_cr prompt_sp
fpath=() # No optional upstream shell functions/completions in this proof.
PS1='ZPROOF> '
PS2='ZCONT> '
KEYTIMEOUT=500
bindkey -e
[[ $FX_MODE = vi ]] && bindkey -v
integer fx_high=0 fx_pending=0 fx_count=0
fx_target=''
fx_reply() {
    # One bounded SOCK_SEQPACKET message, sent by the shell PID, not a helper.
    syswrite -o $FX_CONTROL -- "$1" || exit 91
}
fx_state() {
    REPLY="${#BUFFER},${#PREBUFFER},$CONTEXT,$PENDING,$KEYS_QUEUED_COUNT,$ZLE_RECURSIVE,$KEYMAP,${#KEYS}"
}
fx_try() {
    (( fx_pending )) || return
    # Optional hardening under test: KEYS is the consumed key-sequence buffer.
    [[ $WIDGET = fx_control && $FX_KEY_GUARD = 1 && -n $KEYS ]] && return
    fx_state
    # Candidate under test. Known capability gate is host Linux; PENDING alone
    # is never safety. Counterexamples must reject this candidate as a whole.
    if [[ -z $BUFFER && -z $PREBUFFER && $CONTEXT = start ]] &&
        (( PENDING == 0 && KEYS_QUEUED_COUNT == 0 && ZLE_RECURSIVE == 0 )); then
        local id=$fx_pending before=$PWD observed=$REPLY
        fx_pending=0
        if builtin cd -- "$fx_target" 2>/dev/null; then
            fx_reply "APPLIED|$id|$observed|$PWD"
            zle reset-prompt
        else
            fx_reply "FAILED|$id|$observed|$PWD"
            [[ $PWD = $before ]] || exit 92
        fi
    fi
}
fx_control() {
    local packet op id encoded rest byte escaped value
    integer processed=0
    # Drain already queued cancellations before applying a request. A bounded
    # pass prevents starving tty input; still-readable control gets another turn.
    while (( processed++ < 64 )) && sysread -i $FX_CONTROL -s 8192 -t 0 packet; do
        op=${packet%%|*}; rest=${packet#*|}; id=${rest%%|*}; encoded=${rest#*|}
        if [[ $id != <1-999999> ]]; then
            fx_reply 'INVALID|0||'
            continue
        fi
        case $op in
            NAV)
                if (( id <= fx_high )); then fx_reply "STALE|$id||"; continue; fi
                fx_high=$id
                if [[ ${#encoded} -gt 4096 || $encoded = *[^0-9a-f]* || $(( ${#encoded} % 2 )) != 0 || -z $encoded ]]; then
                    fx_reply "INVALID|$id||"; continue
                fi
                escaped=''
                while [[ -n $encoded ]]; do
                    byte=${encoded[1,2]}; encoded=${encoded[3,-1]}
                    [[ $byte = 00 ]] && break
                    escaped+="\\x$byte"
                done
                if [[ $byte = 00 ]]; then fx_reply "INVALID|$id||"; continue; fi
                printf -v value '%b' "$escaped"
                if [[ $value != /* ]]; then fx_reply "INVALID|$id||"; continue; fi
                if (( fx_pending )); then fx_reply "SUPERSEDED|$fx_pending||"; fi
                fx_target=$value; fx_pending=$id
                fx_state; fx_reply "QUEUED|$id|$REPLY|"
                ;;
            CANCEL)
                if (( fx_pending == id )); then
                    fx_pending=0; fx_reply "CANCELLED|$id||"
                else fx_reply "NOT_PENDING|$id||"; fi
                ;;
            STATE) fx_state; fx_reply "STATE|$id|$REPLY|$PWD" ;;
            *) fx_reply "INVALID|$id||" ;;
        esac
    done
    if (( processed >= 65 )); then
        # Explicitly fail the experiment rather than apply ahead of unprocessed
        # cancellation/control frames. No silent unbounded control starvation.
        (( fx_pending )) && fx_reply "OVERFLOW|$fx_pending||"
        fx_pending=0
        return
    fi
    fx_try
}
zle -N fx_control
zle -F -w $FX_CONTROL fx_control
zle -N zle-line-pre-redraw fx_try
zle -N zle-line-init fx_try
fx_reply "READY|0||$ZSH_VERSION"
