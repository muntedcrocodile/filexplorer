# SPDX-License-Identifier: Apache-2.0
# Native proof fixture: no script callback authorizes changes or emits reports.
zmodload zsh/system || exit 90
fpath=()
setopt no_beep no_nomatch
unsetopt prompt_cr prompt_sp
PS1='ZPROOF> '
PS2='ZCONT> '
KEYTIMEOUT=500
bindkey -e
[[ $FX_MODE = vi ]] && bindkey -v
