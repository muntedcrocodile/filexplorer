# 18. Bind identity where available and re-check the chosen address

Date: 2026-12-21

Status: accepted. Refines the identity semantics of
[ADR-0012](0012-rebuild-the-application-layer.md).

## Context

[ADR-0012](0012-rebuild-the-application-layer.md) has operations act on the
address the user chose. The specification still required strong identity
binding and an SFTP no-follow guarantee by default. Many backends cannot supply
stable identity or a no-follow open, so those requirements would make them
refuse ordinary operations. Refusing on such backends is what made the first
implementation unusable in the device test described in ADR-0012. Connecting to
SFTP, SMB and WebDAV servers was not tested then.

The guiding principle is that backends do the safest thing they can. ADR-0012 was
accepted on 2026-12-21. On the strength of that, it was then decided separately, on
the same day, that the specification adopts ADR-0012's address semantics as set
out below.

## Decision

- Bind an operation to object identity wherever the backend gives evidence of
  it, such as an inode or file ID, an ETag or endpoint identity. This includes
  [directory identity binding](0006-bind-output-to-chosen-directory-identity.md)
  where the backend supplies directory identity.
- Otherwise act on the chosen address, with the strongest re-check the backend
  offers immediately before the effect: type, size, and modification time or
  ETag.
- Never silently overwrite. Every other safety rule stays: no invented identity
  or durability, no permission or capability bypass, no silent fallback after
  a failed strong check, the proof required before a move deletes its source, and no blind replay of
  ambiguous mutations.
- SFTP refuses known symlinks and non-regular files at the pre-check. SFTP v3
  has no no-follow or regular-file-only open, so a path component can still
  change between the re-check and the open. Disclose this residual race in
  place of a no-follow guarantee. Changes of mode, owner and time also refuse
  known symlinks. They use `lsetstat@openssh.com`, which does not follow one
  that appears after the check. Where a server lacks it, or cannot make the
  change that way, the same race remains. Links in parent folders are followed
  in either case. This keeps the disclosure from
  [ADR-0009](0009-permit-explicit-sftp-path-resolution-risk.md) without its
  consent mode.

## Consequences

- Backends without identity evidence work by default instead of refusing.
  A replacement object at the same address can be affected if it matches every
  available re-check.
- No separate consent mode is offered or needed. Choosing an address grants no
  additional consent.
- Where a backend reports identity, a mismatch still stops the operation.
