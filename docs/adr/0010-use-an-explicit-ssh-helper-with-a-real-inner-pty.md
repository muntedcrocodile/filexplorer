# Use an explicit SSH helper with a real inner PTY

Status: accepted; not implemented.

On 2026-11-12 a manually installed FOSS helper, reached through an authenticated SSH subsystem, was approved for synchronized SSH terminals. The helper must run a real inner PTY and integrated zsh; this replaces the earlier outer SSH PTY-plus-shell-request requirement for this explicit synchronized mode. Raw SSH remains a separate persistent PTY/shell session, and FileXplorer must not automatically install the helper, upgrade an existing raw channel, or substitute repeated command requests.

Host helper/namespace proofs do not establish production authority or completion. Actual prepared-account/route membership, per-client namespace mapping, reviewed deployment and trust, durable ownership and uncertain-outcome recovery, server-side process ownership, direct input ordering, and Android/runtime acceptance remain required before a synchronized terminal becomes available. The historical [SFTP path-resolution choice](0009-permit-explicit-sftp-path-resolution-risk.md) granted none of that authority. [ADR-0012](0012-rebuild-the-application-layer.md) removed that choice. The [current SSH transport](../../terminal/README.md#ssh-sessions) uses a remote PTY. The synchronized helper remains a separate requirement.
