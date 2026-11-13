# S4 bounded raw output custody

Authored Apache-2.0 additive source revision of `ssh-custodian-s3-attach`.
Prior source, binaries and proofs remain unchanged. This is an independently built
host runtime, not selected by the Android App or `CUSTODIAN_V2`. It adds no namespace,
SAFE, mapped lease, shell admission, display replay or remote deployment authority.

The actual source actor retains every byte it successfully reads from the PTY in
a 1 MiB ring **before** queuing the existing `DATA109` transport copy. The offsets
are raw PTY-read byte positions starting at 1. They do not count decoded characters,
bytes still in the kernel, output never observed by this process, or client display
application. At capacity the actor stops PTY reads; it never overwrites retained
bytes. Input, native control, metadata-child pumping and authenticated peer requests
remain separate actor work. A foreground program may therefore block on its own
output until the actual controller explicitly consumes retained prefixes.

## Source and peer lifetime

The S3 actual source, controlling PTY, native7 session, authenticated AF_UNIX peer,
independent metadata writer and typed native CD/input behavior are retained.
Explicit committed S3 controller transfer remains required after bridge loss.
Querying facts, copying an envelope/nonce or knowing an offset never grants input
or output-consumption membership. An old busy/uncertain peer is not replaced.

HELLO flags247 add output128 to S3 flags119. SOURCE_STATUS format3 changes bytes
68..71 from S3 detached-copy length to **all currently retained raw output bytes**.
Its source/native/input/control observations otherwise retain their ordered meanings.
The S4 oracle explicitly selects format3; no old decoder is silently relabeled.

## Output requests

FXC2 direction/type/length/serial validation occurs before a body read or allocation.
The existing 120-byte envelope remains unchanged. New client types are:

| Type | Body after envelope | Meaning |
| --- | --- | --- |
| 13 OUTPUT_QUERY | start u64, limit u32 | Bounded explicit range query; limit1..16384 |
| 14 OUTPUT_CONSUME | receipt ID u64, nonce32 | Consume only the actual current controller's sent prefix receipt |
| 15 OUTPUT_RETIRE | exact consumed outcome64 | Acknowledge that retained in-memory consumption outcome |
| 16 OUTPUT_QUERY_STATE | receipt ID u64 (0=current) | Read-only bounded observation; no membership |

OUTPUT_RANGE126 and OUTPUT_STATE129 have fixed92-byte metadata, then RANGE may
carry at most16384 raw bytes. The fields are version1/status/flags/reserved,
receipt ID, start, end, retained base, next PTY-read offset, original generation,
current receipt generation and nonce32. All integers use network byte order.
Range status is DATA1, WAIT2, EOF3 or GAP4. WAIT is an empty current tail while PTY
EOF is unknown. EOF requires actual read0/EIO and an empty tail; shell parent exit,
full memory, quiet `read`, writer loss or query timeout cannot manufacture EOF.
GAP means the requested prefix was already explicitly consumed, not overwritten.
Future offsets and invalid bounds refuse. Offsets stop at signed Long.MAX_VALUE;
no wrap, inferred EOF or new read follows exhaustion. Flags identify actual known
EOF1, scoped receipt2, read-only facts4 and offset exhaustion8.

Only a query from the actual current controller for the retained prefix can create
a consumption receipt. Other authenticated queries receive bounded read-only bytes
with no receipt/nonce. One observation row remains indexed until exact outcome
acknowledgement: QUEUED1, SENT2, CONSUMED3. Full AF_UNIX packet-send acknowledgement
establishes SENT; merely queuing a response does not. This is local send knowledge,
not proof that an SSH client displayed or durably stored bytes. Consumption itself
requires the same actual peer incarnation/controller generation plus exact ID/nonce.
The exact known consume is idempotent and never advances the prefix twice.

OUTPUT_CONSUMED127 returns64 bytes: ID8, nonce32, start8, end8 and generation8.
The row cannot be evicted to admit another scoped read until its exact outcome is
acknowledged. OUTPUT_RETIRED128 returns the sequential retired-ID highwater. Only
one row exists, so this output highwater has no holes. An exact old retired query
never includes a newer active row's nonce/range. Older than the last retained
receipt has retired facts only; no outcome or bytes are invented.

After actual bridge loss, raw bytes and pending/known consumption remain in the
same source actor's RAM. A genuinely admitted new controller can explicitly
re-deliver the **same** pending observation row, retaining original generation and
range but issuing a fresh nonce/current generation. Old nonces remain powerless;
16 bounded prior nonces are retained and nonce reuse refuses. An already consumed
row is not consumed again: the new actual controller may acknowledge its exact
known outcome. Queries or historical outcomes do not perform a controller transfer.
Explicit recovery ranges are not instructions to replay bytes into an emulator;
a client must separately handle duplicate display application.

## Host proof and remaining implementation

`build_host.py` builds every executable from these authored sources using the
recorded host compiler, checks ELF NEEDED is libc only, runs five native primitive
checks and all34 real AF_UNIX/bridge/controlling-PTY cases. The five added cases
cover exact bytes and wrong/stale receipts, pending/consumed receipt loss across
actual controller transfer, a real2 MiB foreground output filling the1 MiB window,
and quiet-tail WAIT versus actual PTY EOF. All29 retained S3 native CD/safe-gate,
input, writer, query, transfer and wire-loss cases run against this exact selection.
The C output check covers wrap/no overwrite, sent-before-consume, nonce/generation
refusal, non-eviction,1000 retirement cycles and signed-offset exhaustion. Header
vectors bound new frames before allocation. Exact fixture PID/start/session
identities are deliberately terminated/reaped and proven absent before their
fresh private trees are removed. That teardown is not production retirement.

The output ring/receipt knowledge is RAM-only. It survives bridge loss while the
same actor survives; it does **not** survive actor/host crash. Output acknowledgement
is not a durable transcript commit. The existing control/attachment metadata is
still non-evicting/bounded and requires separate durable-consumed/all-ref-settled,
hole-aware compaction. Active-peer handoff and a genuine independent source keeper
remain necessary; no source continuity is claimed after actor loss. Original
namespace/every-client witness/anchor, pinned server build/manual deployment,
production journal/channel/TerminalEngine owner integration and recovery remain
required before `CUSTODIAN_V2`/SSH synchronization admission. No network, device,
Docker, automatic installation or user-server operation occurs in this host proof.
