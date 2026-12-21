---
status: superseded by ADR-0012
---

# Confirm operation-scoped WebDAV parent creation-time risk

> **Superseded by [ADR-0012](0012-rebuild-the-application-layer.md).** The rebuild
> removed this separate mode on 2026-11-14, and the owner accepted ADR-0012 on
> 2026-12-21 (issue #1 record). The specification no longer requires this mode. The
> original decision below records the limits of the user's consent.

Some WebDAV servers report a collection creation time derived from filesystem ctime,
which can change when an acknowledged child is created; without stable parent identity,
that change cannot prove continuity or exclude parent substitution. The user explicitly
approved a separate per-operation consent allowing one-file Create/Copy to finish under
this disclosed risk, retaining original and post-effect facts and requiring actual child
acknowledgement and final byte verification.

The default remains original-fact validation. This choice grants no stable identity,
recursive effect, source deletion, existing-target replacement or reusable batch parent
authority. Changed/lost supplied identity and other invariant facts remain failures.
The choice must be frozen and persisted before effects; old records acquire none of it.
Encoding a choice is not evidence that its execution or native UI is implemented.
