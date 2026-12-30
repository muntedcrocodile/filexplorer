# 12. Rebuild the application layer around direct backends

Date: 2026-11-14

Status: accepted on 2026-12-21. Supersedes
[ADR-0008](0008-offer-explicit-observed-path-operations.md),
[ADR-0009](0009-permit-explicit-sftp-path-resolution-risk.md) and
[ADR-0011](0011-confirm-operation-scoped-webdav-parent-creation-time-risk.md).

## Context

The first implementation grew a large architecture in which every read and
mutation had to pass identity and durability proofs first. Device testing on
2026-11-14 showed the result was unusable: local paths were refused outright,
copy/rename/delete/create/ save/checksum all failed checks that could not be
met, archives failed to open, the terminal was never connected, and the
interface exposed internal jargon. Connecting to SFTP, SMB and WebDAV servers
was not tested.

## Decision

Replace the application layer with a direct implementation: one `FileSystem`
interface with local (POSIX via `android.system.Os`), document-provider, archive and
remote backends; a durable JSON job journal for copy/move/delete/checksum/archive jobs;
and a Compose UI that follows the selected Wrap design. Reuse only the parts that
worked: the vendored Termux emulator, the PTY approach and the authored terminfo
entry. ([ADR-0029](0029-package-fish-atuin-and-a-small-linux.md) proposes fish instead of zsh.)
The packaged shell is now unmodified upstream zsh; directory synchronisation
uses standard zsh features (a `chpwd` hook and `zle -F` on a private side channel)
instead of zsh patches.

The specification's safety requirements still apply. Require explicit replace,
skip or keep-both decisions. Verify cross-storage moves by SHA-256 read-back
before deleting the source and retain sources that change during a copy.
Copy symlinks as links, confirm deletions, contain archive extraction within its
destination and never inject terminal commands.

The rebuild retires
the separate modes for [observed-path operations](0008-offer-explicit-observed-path-operations.md),
[SFTP path resolution](0009-permit-explicit-sftp-path-resolution-risk.md)
and [WebDAV parent creation-time changes](0011-confirm-operation-scoped-webdav-parent-creation-time-risk.md).
Backends report what they can do and operations act on the address the user chose.
[ADR-0018](0018-bind-identity-where-available-and-recheck-the-chosen-address.md)
refines these identity semantics.

## Consequences

Large parts of the previous code and its research notes were removed. Validate
behaviour with unit tests and tests on an Android phone that follow the [device
testing rules](../../AGENTS.md#device-testing). See the [implementation
status](../specifications/filexplorer-v1.md#implementation-status) for
differences between the rebuilt app and the agreed scope.
