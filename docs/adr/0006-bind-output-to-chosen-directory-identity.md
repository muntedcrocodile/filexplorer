# Bind output to the chosen directory identity

Status: accepted; partly superseded by [ADR-0018](0018-bind-identity-where-available-and-recheck-the-chosen-address.md),
which replaces refusal with a re-check when a backend gives no directory identity.

Queued output binds to the selected directory's stable object identity and an ordered identity chain from that chosen anchor to each descendant destination parent. Directory revisions cannot supply this binding because legitimate child creation changes them; pathname equality cannot establish it because another directory can occupy the same address. Explicit caller bindings must match at submission, while legacy callers capture a strong binding at submission only; recovery never silently captures a replacement for unfinished older work. Bound backend primitives must retain and validate the required directories through mutation and namespace synchronization, with no inspect-then-unbound fallback. Unsupported binding refuses before mutation; uncertain post-effect lineage requires reconciliation and source retention. This does not upgrade CHECKED mutations to CONDITIONAL or claim an atomic filesystem snapshot.

The later [observed-path mode](0008-offer-explicit-observed-path-operations.md) was a separate explicit choice. It supplied no directory identity and authorized no automatic fallback. [ADR-0012](0012-rebuild-the-application-layer.md) subsequently removed that mode from the rebuilt application.

[ADR-0018](0018-bind-identity-where-available-and-recheck-the-chosen-address.md) keeps this binding where the backend supplies directory identity. Otherwise operations no longer refuse: they act on the chosen address after the strongest available re-check.
