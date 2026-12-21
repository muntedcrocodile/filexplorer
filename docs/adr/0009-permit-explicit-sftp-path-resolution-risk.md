---
status: superseded by ADR-0012
---

# Permit explicitly disclosed SFTP path resolution for regular-file IO

> **Superseded by [ADR-0012](0012-rebuild-the-application-layer.md).** The rebuild
> removed this separate mode on 2026-11-14, and the owner accepted ADR-0012 on
> 2026-12-21 (issue #1 record). The specification no longer requires this mode. The
> original decision below records the limits of the user's consent.

On 2026-11-11 the user selected “Allow explicitly disclosed path resolution” for SFTP regular-file reads and writes: a path component may become a symlink between rechecking and opening, so the operation may reach a different target. Offer this as a separately persisted, explicit observed-path choice; strong no-follow behavior remains the default, every available original observation remains checked, and a failed strong expectation never silently switches modes. This decision does not authorize recursive effects or directory-replacement deletion, establish namespace mapping or stable identity, prove durability, or permit automatic move-source deletion without its existing proof gates.

Implementation consequence: SFTP v3 has no atomic regular-file-only OPEN. Even a nontruncating OPEN can touch or block on a raced nonregular target before FSTAT; disclose that residual rather than claiming a no-follow or regular-only open. Known links/nonregular prechecks refuse, and actual positive regular-file handle/type and original-fact checks gate all payload reads, writes and truncation. Client timeout/abort does not prove remote work termination. This is the project's recorded implementation interpretation of the accepted path-resolution choice, not a separate user grant for nonregular payload IO or destructive directory operations.
