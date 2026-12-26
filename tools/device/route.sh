# SPDX-License-Identifier: AGPL-3.0-or-later
# shellcheck shell=bash disable=SC2034,SC2154
# Shared by the remote-route scripts. Source it after lib.sh, with "here" set to this directory.
# The names and default ports are those of PORTS in runner/run.py.
route_names=(SSH SFTP SMB WEBDAV SFTPGO RCLONE)
route_kinds=(ssh ssh smb https ssh ssh)
route_ports=("${FX_PORT_SSH:-22222}" "${FX_PORT_SFTP:-22223}" "${FX_PORT_SMB:-24445}" "${FX_PORT_WEBDAV:-24443}"
  "${FX_PORT_SFTPGO:-22224}" "${FX_PORT_RCLONE:-22225}")
route_state=$EVIDENCE_DIR/remote-route
route_pid=$route_state/forwarder.pid
# Ports whose reverse entry this run added, or was about to add. A port is written here
# before the entry is added, and removed only when the phone no longer lists the entry.
route_reversed=$route_state/reversed-ports

for port in "${route_ports[@]}"; do
  if ! [[ $port =~ ^[1-9][0-9]{3,4}$ ]] || (( port < 1024 || port > 65535 )); then die "not a usable port: $port"; fi
done
[[ $(printf '%s\n' "${route_ports[@]}" | sort -u | wc -l) -eq ${#route_ports[@]} ]] || die 'the ports must differ'

reverse_list() { device reverse --list | tr -d '\r'; }
# True when list $1 maps phone port $2, whatever it points at.
is_reversed() { awk -v spec="tcp:$2" 'NF >= 2 && $(NF - 1) == spec { found = 1 } END { exit !found }' <<< "$1"; }
# True when list $1 maps phone port $2 to the same port on this machine, as our entries do.
is_ours() { awk -v spec="tcp:$2" 'NF >= 2 && $(NF - 1) == spec && $NF == spec { found = 1 } END { exit !found }' <<< "$1"; }
# True when something on this machine accepts connections on 127.0.0.1:$1.
is_listening() { (exec 3<> "/dev/tcp/127.0.0.1/$1") 2>/dev/null; }
# Ask the server behind 127.0.0.1:$2 for a real answer of kind $1, and print the result.
probe_server() { timeout 30 python3 -I "$here/probe_server.py" "$1" "$2"; }
