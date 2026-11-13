# S5 consumed metadata retirement

Original authored Apache-2.0 additive source. The first checkpoint implemented the bounded ledger and actual private-filesystem
journal operations. The additive actor integration now connects those operations
to actual native-event, writer and queued-response reference fences. It enables
metadata retirement in this standalone host selection, without source continuity
after actor death, `CUSTODIAN_V2`, namespace admission or an App feature. Prior S1/S2/S3/S4/H1/H2,
native7, TERM, binaries and evidence are unchanged.

`retirement.c` maintains an issued ID, contiguous retired highwater and64-bit
later-retirement mask. New IDs are monotonic and may be at most64 beyond the
contiguous highwater. Retiring a later ID never jumps over an unresolved earlier
identity. Capacity refusal precedes allocation. The fixed136-byte checkpoint
contains kind, original anchor/service/source, issued/highwater/hole mask, CRC and
reserved zero bytes. CRC detects corruption, not hostile-write attestation. Pure
decoding returns historical facts only; no native final, consumed receipt, SAFE,
controller, live session or issuer membership can be constructed from it.

The additive journal keeps exact bounded ID/phase/step rows. Control retirement
requires its actual durable consumed phase and exact original final bytes;
attachment retirement requires its actual consumed row and exact full original
receipt. Final-only, consume-intent-only, mismatched, foreign/copied-store and
historically reopened rows refuse. A private actual process-owner identity and an
epoch successfully initialized in this same process are required. Reopening a
prior epoch remains historical/UNKNOWN and cannot start a replacement source or
allocate controls under copied prior identities.

The trusted source actor must independently settle every original native-event,
metadata-writer and queued-response reference before invoking retirement. This
checkpoint does not infer that from phase, no references found in a caller DTO,
no effect count, files, source PID or a client-supplied boolean. The actor integration described in ACTOR.md supplies that separate proof; the
journal calls alone are not it.

For a valid retirement the original journal reads and validates the actual final
record, publishes/forces/closes/atomically replaces the bounded retirement
checkpoint, forces the directory, removes only its exact committed record names,
then forces the directory again. Only those acknowledgements allow the SAME live
row to be cleared and reused. Actual auxiliaries are captured before operations.
Any uncertain close, rename, unlink or force poisons/retains the original owner,
row and exclusion reference, even when the checkpoint already exists or the native
operation actually completed. No retry, absent-file inference, `isClosed`, no-op
success, descriptor reuse or later physical fact upgrades that failure. AUX
uncertainty prevents intentional primary release. A directory-close failure also
retains the exact attempted descriptor reference; final lock-close uncertainty is
logical HELD and makes no claim that the kernel still holds a lock.

The actual metadata writer executes these operations outside the source actor,
and acknowledges only the whole sequence. Pending/UNKNOWN/unconsumed entries never
evict. A successful historical checkpoint cannot reconstruct a dead source or
supply old native outcomes. No transcript or input bytes are recorded.

## Narrow host evidence

`build_host.py` builds five libc-only host executables from exact recorded inputs:

- Pure ledger/codec: unresolved first identity with63 later retired identities,
  window refusal, exact highwater folding,10000 cycles and exhaustion/corruption.
- Actual private journal initialization/reopen/duplicate-before-FD lock protection.
- Six actual AUX/directory/primary before/after-close faults: sticky once-only refs,
  duplicate refusal and no logical-release upgrade after the test's direct cleanup.
- Actual retirement journal:2000 control and1000 attachment cycles with fixed file
  counts; durable consumed required; exact bytes; delayed first ID holds capacity
  before any new file; known future rows do not fill a hole; restart cannot replay.
- Ten actual AUX-close/unlink/directory-force before/after-effect faults: same row
  and owner remain HELD, another process still conflicts on the original owner lock,
  repeated calls do not retry, and exact forked test children are reaped.

Journal state transitions in these tests are scripted trusted boundary inputs.
They do not prove actual source-actor reference settlement, native CD or client
wire behavior. Faults are test-link wrappers only, never production switches.
Owned fresh private roots and exact captured descriptors are deliberately cleaned
up by the tests; such teardown does not issue a successful production retirement.
These five journal checks execute no shell/AF_UNIX service. The separate actor
checks in ACTOR.md execute40 actual service cases against this new selection;
S4 evidence is not substituted for them. No TCP, Docker, device, user server or
target ABI execution occurs in either host selection.
