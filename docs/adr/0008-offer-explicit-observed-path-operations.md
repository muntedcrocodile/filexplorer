---
status: superseded by ADR-0012
---

# Offer explicit observed-path operations alongside strong defaults

> **Superseded by [ADR-0012](0012-rebuild-the-application-layer.md).** The rebuild
> removed this separate mode on 2026-11-14, and the owner accepted ADR-0012 on
> 2026-12-21 (issue #1 record). The specification no longer requires this mode. The
> original decision below records the limits of the user's consent.

On 2026-11-11 the user selected “Add explicit observed-path mode” for copy/edit/rename/delete on backends without stable identity evidence, accepting that an operation may affect a replacement at the same path despite rechecks. Keep identity-bound checks as the default and persist the explicitly chosen weaker semantics with exact addresses and available observations; never invent identity/durability tokens, clear a failed strong check, or silently fall back. This mode is separate from ADR-0006 directory identity binding and does not satisfy that stronger contract; automatic move-source deletion retains its required identity/verification/durability gates, including source retention when destination durability is unproved.
