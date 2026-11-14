# S7 actual native snapshot and continuation boundary

This additive HOST selection sends native7's existing stateless `SNAPSHOT|1|` to
its original credential-checked native control socket. The original native7,
S1–S6, H1/H2 and TERM sources/artifacts remain unchanged. It does not manufacture
READY, SAFE, a namespace witness, a mapped lease, remote termination or rollback.
Manual server deployment, target ABI, actual SSH/controller client composition,
namespace challenge and application admission remain separate implementation gates.

## Actual source versus transport knowledge

ONE actual pending native-query pointer is captured before the ONE `send` call.
Any incomplete/error send is UNKNOWN, including EAGAIN/EINTR. Neither bridge loss,
controller transfer nor a larger sequence floor clears that pointer. No new query
can be sent until the matching actual `CWD_QUERY|1|` arrives through the existing
native PID/UID/session/contiguous-sequence validator. Native control loss retains
an UNKNOWN pending row permanently; absent references/status counters are no proof.
A known old response can remain a historical delivery row while a later query
captures its own genuine response. Fixed positive correlation 1 is solely this
stateless native query, never an allocated/reused CD effect ID. Native7's query
branch precedes effect high-water handling and does not mutate it.

Native7 services the query at its real shell control point; a builtin `read` can
delay it. Ordinary original PTY input remains usable. The snapshot describes raw
native observations at their native sequence, not a prompt or a promise of idle.

A controller transfer disables new navigation reservation/submission until a new
actual native query response has been ordered for THAT original requesting peer
and controller generation. Historical/cached duplicate responses do not anchor.
Original outstanding operation events retain original controller identity. This
ordering fence alone grants no production mapping or application authority.

## Additive wire (FXC2; HELLO capability flags 1015)

All existing frame types remain byte-identical. Type/direction/exact serial and
outer length are checked before body reads/allocation. New types:

| Type | Direction | Body after the existing 120-byte envelope |
| --- | --- | --- |
| 20 SOURCE_SNAPSHOT | client | empty |
| 21 SNAPSHOT_ACK | client | row ID u64 + exact 32-byte nonce |
| 22 SNAPSHOT_QUERY | client | row ID u64; history only |
| 133 CURRENT_SNAPSHOT | server | 96-byte record + 0..20,000 actual raw native bytes |
| 134 HISTORICAL_SNAPSHOT | server | same record; explicitly powerless history |
| 135 PRE_ANCHOR_NATIVE | server | 1..20,000 actual native bytes; no initial READY/admission |
| 136 SNAPSHOT_ACKNOWLEDGED | server | row ID, captured native sequence, original controller generation (3 u64) |

Snapshot prefix offsets: version1 at0; phase at1 (1 pending,2 actual known,3
consumed,4 UNKNOWN); flags at2 (history2, original sendUNKNOWN16); reserved zero3;
row ID4; native stateless correlation12; pre-send native sequence20; captured
native sequence28; input generation36; original controller generation44; nonce52;
raw byte length u32 at84; captured server cursor88. Integers are network order.
An empty pending/UNKNOWN record is facts only, never a native snapshot.

Only initial delivery of the matching actual current query response uses133.
Duplicate request correlations and explicit queries always use134, including on
the same peer, so an old known CWD cannot replace a newer native observation.
After reattachment native observations use135 until the actual current133 is
ordered before subsequent107 native events. No old READY replay is synthesized.

16 rows bound pending/history memory. Only the actual current authenticated peer
that was WHOLE-sent the exact known row may ACK its exact nonce. ACK retirement
waits for all actual native-event and outgoing-packet references. Unknown rows
never evict; no Native outcome or durable consumed-control record is inferred.
Snapshot metadata is process RAM, not keeper-crash recovery or source continuity.
S5's distinct durable outcome/consumed/retirement ledger is reused unchanged.

## Host validation

`python3 -B terminal/tools/ssh-custodian-s7-snapshot/build_host.py --shell /absolute/path/to/verified/native7-shell`

The nine-case source result was completed before the host outage and was NOT
rerun after recovery. Original captured40 PID/start identities were rechecked
absent. The later focused pre-anchor test covers the sole subsequent production
condition addition; the two header tests cover new bounds plus existing vectors.
Their exact source/binary relations and first-failure logs are in
`docs/research/ssh-custodian-s7-snapshot.json`.

`send_fault.c` is TEST LINK ONLY: it calls the actual native send first, then
reports EIO once; the shell is genuinely SIGSTOPped before send. Reattachment
refuses another send until the OLD actual response is captured after SIGCONT.
The marker counts attempted matching sends; successful old response proves the
first actual send had effect. Cleanup explicitly terminates/reaps ONLY captured
original owned test children. Process exit is not production source retirement.

Remaining production work includes the actual strict client/SSH bridge opening
owner, durable application knowledge, namespace/factory admission, configured
manual deployment policy and continuous original-source/server custody. This
host checkpoint does not select CUSTODIAN_V2 or weaken raw PTY+shell mode.
