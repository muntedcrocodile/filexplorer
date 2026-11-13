# Actual original actor/writer/reference integration

S5 adds HELLO flag256 (total503) and three bounded FXC2 requests. Exact direction,
length and serial checks precede a body read/allocation. The original source/session,
native7 channel/credentials/safe gate, raw input epochs, output ring and real
controller transfer remain selected; no original native7 or TERM change occurs.

| Client type | Body after the existing envelope | Behavior |
| --- | --- | --- |
| 17 CONTROL_RETIRE | native ID8 + exact original final (1..14000B) | Fence/retire only the same actual durably consumed control record |
| 18 ATTACHMENT_RETIRE | exact original receipt256 | Fence/retire only the same actual durably consumed controller-transfer record |
| 19 RETIRE_QUERY | kind1 + ID8 | Read-only historical retirement facts (control1, attachment2) |

METADATA_RETIRED130 and METADATA_RETIRE_STATUS131 have fixed36-byte bodies:
version1/kind/status/reserved0, ID8, contiguous highwater8, hole mask8, issued8.
Status0 means no retirement attempt/known retirement,1 is pending joint settlement,
2 is known joint retirement,3 is retained UNKNOWN. For attachments ID is the
transfer serial (new controller generation minus1), not shell context/generation.
These responses contain no original native final, SAFE/current cwd/readiness,
input permit or session-reconstruction authority. A compacted final cannot be
queried as though its native outcome remained retained. A historical query cannot
acquire controller membership. Direct duplicate mutation after record removal
refuses; the separate query reports known historical metadata only.

Mutation requires the actual authenticated current peer/controller and exact
service/source/attachment binding. The actor captures an actual retirement call
on the original record before any writer operation. It fences new record producers.
Actual native-event objects retain the original control pointer. Outgoing packets
pin the actual control/attachment slots whose metadata they contain, including a
control query made under a different query correlation and overview snapshots.
Actual metadata-writer rows retain original IDs/bodies. These objects must settle
before the independent retirement work can start. Empty maps alone are not used
as a syscall-completion proof: all producer/receive/send work is serialized by the
same actor, the native/writer/packet references are examined individually, and no
retirement runs inside an outstanding actor syscall. A queued packet's reference
ends only after whole-datagram send acknowledgement or actual transport detach;
uncertain peer close prevents another controller from taking custody.

The independent actual metadata child then validates its own actual original row,
forces the bounded hole-aware checkpoint, closes the actual auxiliary, replaces/
forces the directory, deletes only its known committed names and forces again.
The source actor never waits/locks across that filesystem work. Its call stays
indexed while the child works. Only a real ordered authenticated child ACK can
advance to physically-known settlement. Even then, later actual read-only response
references must drain before the SAME original record is cleared and the actor's
retired ledger advances. A partial/failed/lost writer acknowledgement retains the
original call/record/final/consumed knowledge as UNKNOWN; on-disk absence, an existing
checkpoint, process exit or a retry cannot manufacture joint success. Known native
finals are not downgraded by retirement uncertainty.

Native IDs remain monotonic. The64 lifetime restriction was in the old authored
custodian arrays, not native7. S5 uses the fixed64 hole-aware window plus16 actual
live actor records; no ID reuse/reset or native protocol expansion occurs. Missing
old correlations cannot reserve a new native ID. Genuine fixed-slot no-send
refusal occurs before a new writer producer and does not consume a native ID.
Unknown/unconsumed rows remain non-evicting and block further capacity honestly.
Controller generations likewise remain monotonic while positively retired rows
can release actual slots. Unexpected native CD results for compacted IDs revoke
native delivery rather than fabricating a fresh outcome. Original SAFE/input
barriers and source state remain independent of metadata-retirement facts.

## Actual selected host evidence

The source-built actor passes40 real AF_UNIX/bridge/controlling-PTY cases, including
all34 S4 cases under this exact new runtime. Six new cases prove:

- 96 genuine APPLIED/native-CONSUMED/same-shell CD/metadata-retire cycles (beyond64),
 original variables and PID preserved, final-only/stale-correlation refusal;
- an unresolved first record plus63 later retirements, fixed-window refusal before
 allocation and real progress only after the exact first retirement folds the holes;
- 32 actual committed controller transfers/consumes/retirements (beyond16), same
 original builtin-read/variables/PTY/PID and authenticated current input route;
- an actual captured control-status datagram held at a test-linked EAGAIN boundary:
 retirement does not start while its reference remains, the original actor/input
 stays live, and actual whole send then writer ACK permits retirement;
- actual checkpoint/deletion/force completion followed by bridge loss BEFORE child
 ACK: facts remain pending/old final retained until that actual ACK, then explicit
 controller transfer restores same-source input without native replay;
- actual metadata-child death after physical retirement but before ACK: original
 final/consumed row remains UNKNOWN, no retry/no-op/file-absence upgrade, raw input live.

The queued-send and child-pause wrappers are test-linked executables only. The
production custodian contains no environment-driven fault switch. All exact owned
fixture PID/start/session identities are explicitly terminated/reaped and absent
before fresh private trees are removed. This teardown never claims production
retirement. The journal checks separately include actual before/after-effect close,
unlink and force faults; actor lifetime and journal fault evidence are distinct.

This remains a standalone host runtime. RAM output does not survive actor crash,
the keeper/supervisor split is still necessary, and source custody/escaped work on
actual daemon loss remains unresolved. Pinned server ABI/build/manual deployment,
production channel/private journal/owner integration, every-client namespace witness
and original Application issuer/anchor gates remain. No TCP/SSH, Docker, Android,
user-server deployment, mapping/Available/tab commit or `CUSTODIAN_V2` admission is
claimed. A bounded metadata retirement proof does not clear those remaining gates.
