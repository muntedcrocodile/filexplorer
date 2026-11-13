# S3 actual original-source controller transfer

Authored Apache-2.0 additive source revision. Prior S1/S2/CD/query source, binaries
and result files remain immutable. This standalone host runtime is not selected by
App/CUSTODIAN_V2 and does not supply namespace/Available/tab authority.

HELLO119 adds controller transfer64 to prior QUERY32+base23. SOURCE_STATUS format2
adds an actual source request-ID highwater to format1; it also flags a durable
prior source epoch without a current actual source as UNKNOWN, never proof of death.

ATTACH10 is exact envelope+nonce32. The actual kernel-authenticated new peer must
name this live service/source and exact prior controller attachment+generation.
The original peer must already have detached with confirmed local socket closure;
a busy/rejected/uncertain original peer is not silently replaced. Capacity, expected
owner, nonce and original operation identity are checked before metadata effects.

The original actor reserves a non-evicting actual operation BEFORE metadata IO. Its
independent actual metadata child forces immutable intent9. On that actual ACK,
one actor step changes only controller attachment/generation: SAME PTY master,
native socket/session, parent process, variables, functions/jobs and source. Queued
old input stays pinned to the same source FD and its original input generation;
it is not dropped/replayed, rerouted or waited on as a safety reservation. Actual
source/input/output remain independent of fsync. Effect fields are captured at
this linearization, receipt10 is forced, and only after its real ACK does the SAME
requesting actual peer incarnation acquire input membership. No UI roundtrip,
cd/newline/interrupt injection, parent replacement, foreground kill or idle claim.
Controller generation is distinct from the native shell context/generation.

ATTACH_RESULT121 contains stage+fixed256-byte receipt. ATTACH_QUERY12 returns
ATTACH_STATUS122 for retained actual operation identity; later sockets receive
historical knowledge only. Exact duplicate original payload returns retained status
without a second mutation or membership transfer. Conflicting/stale IDs refuse.
ATTACH_CONSUME11 names the exact full committed receipt; forced consume11 precedes
ATTACH_CONSUMED123. A later actual peer can explicitly acknowledge historical
metadata without becoming an input controller. The notification peer is separate
from the original membership peer. Loss never upgrades pending/unknown by looking
at files, a PID, isClosed or a repeated no-op. Final/consume knowledge remains known.

The fixed receipt records original service/source/old+new attachments, old+new
controller generations, original nonce/correlation, admission input/output positions
and input-ID highwater, then effect input/output/native-sequence/cursor positions.
It carries no raw input/transcript and no SAFE or current cwd assertion. Source
signals/input may follow linearization before receipt delivery. The last ordered
observations and old historical outcomes remain separate; no instantaneous UI/kernel
equality is claimed. OLD_NATIVE124 and OLD_INPUT125 explicitly retain their
original controller identity so later routing cannot mistake them for new input or
a new navigation result. Native7 alone still decides CD mapping/readiness/effect.

Bounded16 attachment records never evict unconsumed/unknown knowledge. Further
mutation refuses until the previous actual record is positively consumed; consumed
historical records remain retained, bounded16 per service. Compaction/release is
still required, not a permanent capacity waiver. Restart with an old source epoch
cannot spawn/reconstruct it from PID/files; original source continuity exists only
inside the actual surviving custodian. Hostile same-UID code is outside isolation;
framed PTY bytes and ordinary descendants do not possess the actual control channel.

## Actual host evidence and exact limitations

Four source-built native primitive checks +27 actual AF_UNIX/bridge/controlling-PTY
cases passed in /tmp/test.log: all23 query/CD/safe-gate
cases under this exact runtime selection, plus four transfer cases: builtin-read
state/input and old FULL tickets; consumer-delivery loss/idempotency/slot pressure;
gen1->2->3 same-source input; stopped/killed writer UNKNOWN.

Two additional targeted actual wire-loss cases passed in
/tmp/test.log and
/tmp/test.log. A separate TEST-ONLY linked
send wrapper pauses the original metadata child after force/close/directory ACK but
before its real writer ACK. The original bridge is killed before final/consume
wire delivery. Queries report pending until that actual ACK arrives, then historical
COMMITTED/CONSUMED. Explicit consume followed by a NEW generation3 transfer restores
genuine input on the SAME source. No production fault switch is linked. Runtime
C/header/include inputs are unchanged from the27-case run; only this test wrapper,
harness cases and documentation were added. First stale wire-bound assertion log is
preserved in /tmp/test.log.

All exact fixture PID/start/session children were deliberately terminated/reaped
and absent before private-root removal. This is owned test teardown, not production
source retirement or escaped-work accounting. No TCP/SSH/Docker/device or server
installation. Exact compiler/source/ELF/result inventories accompany the evidence.

Required next implementation: active-old-peer handoff with explicit revocation and
retained refs; old queued native outcome reconciliation across transfer; explicit
bounded retained-output read/consume (offline1MiB output currently remains held,
can backpressure a long-detached source); attachment/control metadata compaction
and reference release; source custody/supervision on actual daemon loss; original
namespace sampler/every-SFTP-client anchor; pinned server ABI/manual deployment;
production private journal/channel/TerminalEngine owner recovery and mapped admission.
Those gates still prevent CUSTODIAN_V2/SSH synchronization selection. No copied facts,
SourceObject, public interface or advertised feature bits clear them.
