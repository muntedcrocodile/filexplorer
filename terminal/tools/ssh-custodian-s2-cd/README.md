# Custodian S2 CD: actual native directory/outcome actor

Separate authored Apache-2.0 revision; original S1/S2 source, binaries and evidence
remain unchanged. Host implementation only, unselected by App/CUSTODIAN_V2. No
network/deployment/Android proof or namespace mapping permission is claimed.

The original source/PTY/native socket remains owned by the daemon independently of
the bridge. The original kernel PID/UID-checked native7 reports are separate from
PTY DATA. The metadata child owns forced admission/request/final/consume records;
fsync never runs in the source/input actor. Original source FD allowlisting, raw
streaming/resize/input ownership and explicit fixture teardown remain intact.

A reserved nonreused native ID precedes submission. A directory request freezes
its exact typed ASCII packet and original source-input generation in the bounded
ledger, forces its metadata, then waits for every prior actual queued write to
settle FULL. The FULL ticket may already have been consumed; the monotonic generation
and first UNKNOWN survive that memory retirement. A prior UNKNOWN blocks control.
Later ordinary input is independent. No navigation command/newline/interrupt is
written to stdin. The native7 quiet data CD alone owns mapping/owner validation and
safe-phase effect. Epoch may naturally advance while input/foreground work completes.

Native reports remain contiguous through an independent bounded64 observation queue.
Finals and native consume results are forced before forwarding; later native reports
wait behind them, while ordinary input/output keep running. A report before its final
(e.g. actual new CWD) is an observation, not a confirmed operation. Writer failure
retains pending outcome UNKNOWN and stops new control authority, never replays or
rolls back the effect. The actual source/raw lane survives. Previously delivered
final knowledge stays known even if later consume acknowledgement becomes unknown.

Exact live duplicates never resend CD. Conflicting payload/barrier refuses. The
correlated final is non-evicting; native ACK is sent only after the exact final
consume intent is forced. Duplicate known consume returns retained metadata, not a
second native ACK. No pending/unknown record evicts for another mutation. This
checkpoint retains16 source operation records and64 lifetime IDs; explicit durable
retirement/compaction and attachment query/recovery are required next, not silently
claimed unbounded. There is no automatic source close/kill or PID resurrection.

Cancellation before native send latches locally, waits for actual metadata state,
and persists `LOCAL_NO_SEND,CANCELLED_BEFORE_NATIVE_CONTROL`. It never sends CANCEL
ahead of an unsent REQUEST or invents a native CANCELLED receipt. Cancellation after
send goes to the actual native slot, which decides before-effect/too-late. Native
refusals and local no-send receipts remain distinct from APPLIED/FAILED outcomes.
Failed CD carries the native return code, not an invented errno/rollback.

## Wire additions within this separate revision

- HELLO mask23: complete NEW_SOURCE/INPUT_RESULT/NATIVE_CD/DURABLE_EPOCH only. It
  advertises no root witness, handoff, snapshot or release. Advisory bits do not
  attest a binary or authorize mapping.
- CONTROL's first8 bytes are the actual prior source-input generation, followed by
  a typed CD_REQUEST/CD_CANCEL/CD_QUERY packet with the assigned native ID.
- CONTROL_CONSUME contains the exact original full authenticated native final
  packet (or explicit local no-send receipt). CONTROL_CONSUMED returns assigned
  nativeID8 plus that exact historical final; it is not current CWD.
- Server-only116 HISTORICAL: original attachment32 + kind:u16 + correlation:u64 +
  nativeID:u64 + original final1..14000. It never advances native observation state.
- Server-only118 CONTROL_SUBMITTED: nativeID:u64 + prior-input-generation:u64.
  This acknowledges only a full actual native datagram send after durable admission;
  it is **not** native acceptance/QUEUED, effect, SAFE or mapping authority. A builtin
  read may defer native request parsing until user input completes.
- Reason18 identifies LOCAL_CANCELLED_BEFORE_NATIVE_CONTROL. It is a local no-send
  fact, never a native successful cancellation or custody-retirement oracle.

All type/direction/length/serial bounds apply before a body is read; there is no
resync. Metadata records are fixed-bound immutable/checksummed files with explicit
phase validation and original private anchor. CRC detects corruption, not attacker
attestation. Raw keystrokes/transcripts are not persisted. Aggregate allocations,
queues, disk IDs and original holder references are bounded.

## Real host checks and limits

`build_host.py` source-builds host artifacts and records exact input/compiler/ELF
fingerprints. It executes wire/privateFS/close-fault/writer primitives and17 actual
AF_UNIX/bridge/controlling-PTY cases: earlier5 regressions, same-shell3 CD cycles,
failed CD, conflicting/duplicate/historical/consume, local pre-send cancel, native
cancel, raw NUL/escape/response bytes and trailing old-cwd command list, prior actual
PTY short/error UNKNOWN, writer loss after effect before final, known final and unknown consume after
writer loss/newer user CWD, and all3 original unsafe-empty-state counterexamples
(consumed key prefix, vi delete operator, emacs incremental search), plus actual parent exec/native-control loss with original
foreground PTY input live. Consume-intent loss is tested before native ACK; loss of
the final consume receipt after native ACK still needs an exact phase/fault case.

Test development caught two harness mistakes: waiting for native QUEUED while a
builtin read legitimately defers parsing, and treating LF inside a printed path as
unchanged despite PTY ONLCR. Neither changed native/source safety. The multi-keymap
fixture explicitly returns vi command mode to insert before typing its next mode
command. Initial logs remain in ignored scratch; no earlier proof is rewritten.
Two actual accepted-peer close faults (before/after raw close) also prove logical
custody never upgrades from kernel closed/no-op: no replacement controller is
accepted while the original peer close is uncertain, and original source remains.
The close-fault wrapper is linked only into a separate TEST binary; normal runtime
has no environment fault switch. Every exact captured fixture PID/start/session is deliberately terminated/reaped and
absent before private-root removal. That is test cleanup, not production release.

Mandatory next gates: authenticated attachment/controller ownership handoff/query
and explicit release/retirement/compaction; actual original-source namespace sampler
and every-client SFTP anchor; immutable manual deployment/policy/supervision/server
ABI closure; production client adapter/private durable owner composition; full
Application graph and Android/runtime acceptance. No unavailable promised feature
is described as a permanent waiver. H1/H2/native7/TERM source/proofs remain immutable.
