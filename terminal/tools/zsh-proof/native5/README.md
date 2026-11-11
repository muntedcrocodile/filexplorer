# Native5 test-only semantics

Authenticated confirmed location means the last ordered native observation or
ownership receipt, identified by session, context, generation and sequence/epoch.
It never means instantaneous UI/kernel equality despite future unread signals.

ATTACH_CONTEXT conditionally changes ACTIVE target ownership to ATTACHED;
REJOIN_CONTEXT conditionally changes RETAINED source ownership to ACTIVE. Both
use the native4 safe phase, expected session/owner/generation/epoch/mapping and
readiness checks, the same non-evicting slot, exact duplicate identity, explicit
consume ACK and loss semantics. No cd, stdin injection or input reservation.
A target change before attach rejects; after attach it is an ordered observation
of the ATTACHED owner. A busy retained source can be viewed/routed immediately
without pretending native rejoin succeeded. Genuine rejoin stays pending until a
safe phase; intervening input can stale its expected epoch.

Both actual PTYs remain held through unknowns. Source intents since retain enqueue
conflict with switching, and all queued/key/IME/paste/CPR writes keep their original
session route. The local saga changes tab/address/input-route references together
only after correlated successful receipts and a local intent check. It does not
atomically lock two shells or erase unread events with a second CHECK/CAS.

This is a bounded host proof, not production/JNI/shared-contract/UI adoption.
