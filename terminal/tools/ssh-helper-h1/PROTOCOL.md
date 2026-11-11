# H1 framed helper protocol — HOST PROOF ONLY

This is unadopted subsystem mode B from the reviewed
[proposal](../../ssh/HELPER-ADMISSION-PROPOSAL.md). It does not satisfy or replace
v1's literal standard SSH PTY + interactive shell-request checklist. The existing
raw transport is unchanged. No mapping capability, Available(Ssh), shared owner
attachment or tab commit is emitted by this proof.

The manually configured fixed `filexplorer-helper-v1` subsystem runs the installed
fixture helper. No SSH PTY/shell/exec/env request, downloaded executable, shell
initialization text, cd/newline/interrupt injection or raw-session upgrade occurs.
The helper allocates the actual INNER controlling PTY and launches the unchanged
native7 zsh with `-d -f -i`. Literal commands in tests are explicit fixture user input.

## Trust and identity

SSH uses the existing strict SshPtySecurity pin/auth policy, independently of SFTP.
Positive subsystem response is not native READY or shell binary attestation. The
helper is trusted as manually deployed server code; announced versions/hashes are
not remote attestation. Hostile server/admin/kernel or same-UID/sourced-parent code
is outside the proof's isolation claim.

An actual SOCK_SEQPACKET endpoint carries native reports. Helper recvmsg checks
SCM_CREDENTIALS against its exact forked shell PID + UID on EVERY packet, rejects
truncation/rights/foreign credentials, and validates native incarnation, sequence,
epoch and unchanged context1/generation1/ACTIVE. Native verifies its actual launcher
peer. Child only gets PTY0/1/2 and its private native endpoint at startup; native7
removes that endpoint in fork/subshell/exec descendants. The helper's subsystem
framing endpoints never reach shell children. A separate deliberately forged-holder
fixture flag tests kernel-credential rejection, not isolation inferred from a PID string.

Public native IDs are scoped by this actual SSH/helper handle and random256-bit
incarnation. An Intent's original client identity is also checked against the actual
identity ledger; equal numeric IDs across two clients cannot route input. A copied
nonce alone does not establish a PreparedSshAuthority or namespace claim. The test
client issues no core SessionLease, ObservationToken or NavigationCommitToken.

## Framing

Network-order header is exactly20 bytes: `FXH1` (4), version u16=1, type u16,
payloadBytes u32, directionalSerial u64. Directional serial is contiguous, nonreused;
test client accepts1..999999999 and refuses exhaustion/gaps. Native counters retain
their own independent bounded contiguous order. There is NO resync scan after loss.
Global payload cap32768; type-specific checks precede variable client allocation.
The C ingress buffer is a fixed32788 bytes. Only DATA payload enters terminal data;
a child printing an entire valid-looking CONTROL frame cannot become control ingress.

| Client type | Payload |
| --- | --- |
| 1 HELLO | clientNonce[32], fixtureFaultFlags u32 |
| 2 START | serverIncarnation[32], rows/columns/pixelWidth/pixelHeight u16 each |
| 3 INPUT | incarnation[32], original ticket ID u64, 1..16384 unchanged PTY bytes |
| 4 CONTROL | incarnation[32], prior-input generation barrier u64, 1..14000 ASCII native request bytes |
| 5 RESIZE | incarnation[32], rows/columns/pixelWidth/pixelHeight u16 each |
| 6 INPUT_ACK | incarnation[32], ticket ID u64 |
| 7 TEST_CONTROL_LOSS | incarnation[32]; explicit host fixture fault only |

| Server type | Payload / meaning |
| --- | --- |
| 101 HELLO_REPLY | echoed clientNonce[32], fresh serverIncarnation[32]; no native readiness claim |
| 102 DATA | 1..16384 bytes from actual PTY, never parsed as native reports |
| 103 NATIVE | 1..20000 unchanged actual credential-validated native7 report bytes |
| 104 INPUT_RESULT | incarnation[32], ticket ID u64, status u8:1 full PTY write,2 UNKNOWN |
| 105 ERROR | bounded fixed diagnostic, never library/banner/input text |
| 106 EXIT | incarnation[32], status/signal discriminator u8, code u32; PARENT observation only |
| 107 RESIZE_RESULT | incarnation[32], ioctl-success u8; not foreground resize acknowledgment |
| 108 CONTROL_RESULT | incarnation[32], native ID u64, fixed local no-send reason |
| 109 START_RESULT | incarnation[32], helperPID/shellPID u32, helperStartTicks/shellStartTicks u64 |
| 110 INPUT_CONSUMED | incarnation[32], ticket ID u64; original FULL result retained until ACK |
| 111 CONTROL_LOST | bounded fixed reason; native authority lost, surviving DATA/INPUT still work |

START_RESULT PID/start metadata is ONLY an exact-owned-fixture teardown seam.
It is not a reconnect, recovery, namespace or process-death authority. A repeated
identical START reports the same historical creation; conflicting START refuses.
No automatic START retry exists in the client.

CONTROL allowlist is CD_REQUEST, CD_CANCEL, CD_QUERY, CD_ACK and SNAPSHOT. All native
paths remain bounded strict UTF8 hex DATA, never parser commands. H1 excludes native
ownership/saga operations; it does not change native7 C or its wire protocol. Requests
with a foreign native session or outer incarnation cannot target another context.

## Input and native CD linearization

The client registers all six InputOrigin tags BEFORE encoding and bounds membership,
count and bytes before owned copy. This is a test-only FIFO/intent registry; it does
not compose TerminalEngine/View/IME into the H1 path. Those existing engine paths
remain validated by the separate raw/local implementations, not claimed here.

SSHJ write+flush establishes only frame transport submission. The helper queues each
admitted INPUT in the original PTY's FIFO and performs ONE nonblocking write when
ready. Full return yields INPUT_RESULT FULL; short/error yields UNKNOWN, no retry.
Duplicate ID+identical retained bytes returns historical result without another PTY
write; conflicting/stale IDs refuse. At most128 helper input records and1MiB original
bytes survive until exact ACK; no pending/UNKNOWN eviction. ACK is accepted for FULL
only, wipes retained bytes, and consumed IDs stay stale via the monotonic high-water.

Client separately holds64 input records/1MiB (a deliberately smaller proof admission
bound),16 CD operations and an explicit in-flight record. A transport-submitted ticket
remains pending until real INPUT_RESULT. Missing receipt times out to UNKNOWN without
replaying input. Later ordinary input can still use the SAME surviving data channel;
prior UNKNOWN blocks directory dispatch. FULL is PTY submission, not foreground read.

CD captures its actual prior-intent generation and immutable native source position/
logical/physical paths. It waits off Main for prior unencoded, queued and in-flight
input to be abandoned or have FULL evidence. No lock is held across that wait, no UI
roundtrip or ordinary-input freeze. The helper also holds a forwarded CD until all
prior accepted input frames were fully written; pending UNKNOWN produces explicit
LOCAL_PRIOR_INPUT_UNKNOWN_NO_SEND, never a native receipt. Cancels/ordered ingress
drain before forwarding a pending CD. Cancel-before-send cannot be sent ahead of a
REQUEST that is then sent afterward. The native gate retains final input/control
ordering at actual safe effect.

Native7 admission and safe-phase effect positions are distinct: input epochs may
advance during foreground read/raw input. Mapping revision is cwd/owner mapping,
not directory ctime/content. The genuine empty outer PS1 gate still excludes parser/
PS2/heredoc, prefix, operator, search, recursive widget, paste/macro/typeahead and
unknown tty readiness. Native UNKNOWN readiness is a PENDING observation, not SAFE,
final failure or control-channel loss. Queued CD may be cancelled without forcing
any line/newline/interrupt. Actual quiet native bin_cd preserves the same shell's
variables/functions/jobs; return code is not errno and user chpwd hooks are skipped
as the already reviewed native7 operation specifies.

The client checks kind/reason pairing, original request owner/epoch/sequence/target,
admission/effect fields, native return code and address quality. First effect report
must follow its exact native effect position; historical duplicate/query/late-cancel
keeps old body without replacing newer ordered CWD. CWD can arrive before final and
cannot settle it. A lost final stays UNKNOWN even with actual target CWD visible.
A known final survives later channel loss. No second CHECK/CAS or instantaneous
kernel/UI equality claim is made.

## Journal and lifetime limits

The client is TEST SOURCE only, reusing unchanged OwnerJournal for private bounded
metadata: admitted before START/input/CD send; final before delivery/ACK; consumed
before retirement to a final tombstone. No raw input, input hash, transcript, password
or key is stored. Incarnations are correlation metadata, not resurrectable handles.
Missing/corrupt/unfinished journal blocks; no reset. Records/tombstones are non-evicting
and capped128/4MiB. Long-lived compaction/transfer is NOT implemented; eventually full
refuses admission. Cancellation of a subscriber does not cancel the actor's work.

Lost effect report/ACK or partial write never means rollback/retry/failure of the
original effect. No query after a closed native channel or replay after SSH loss.
Local socket retirement retains e59b7a0's irrevocable output gate/single-attempt sticky
failure; original admitted raw IO remains UNKNOWN. Native-only loss keeps data live.
Full outer loss retires framing endpoints/control authority, retains the helper's PTY
while its parent lives and does not intentionally kill that shell. This is NOT a
production daemon/custodian or a guarantee that sshd/OS/admin won't end remote work.

Only explicit test teardown validates original helper/shell PID+start ticks and exact
controlled session members, terminates those test-owned members, verifies absence
including reap, then releases local IO/journal. No broad process-name kill or unknown
survivor is accepted. Natural parent exit/PTY EOF and test fixture teardown are not
production whole-process-tree close, durable custody or recovery proofs.

## Deliberate fixture faults (not production negotiation)

HELLO flag bits:1 drop first INPUT_RESULT;2 drop first CD_RESULT in relay;4 small
native send buffer;8 native tty-readiness UNKNOWN;16 native CD_RESULT send failure;
32 real wrong-PID holder of the native socket;64 drop first CD_CONSUMED;128 drop
first INPUT_CONSUMED. They are host-test controls only, never app authority. Not all
flags have individual real-fixture coverage; README/evidence names the actual cases.
