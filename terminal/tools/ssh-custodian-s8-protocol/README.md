# S8 explicit FXC3 protocol selection

S1–S7 are immutable, UNSELECTED host prototypes. Their FXC2 capability masks and
message9..12 allocations differ from the earlier proposed table. They must never
be interpreted as that proposed protocol, ROOT_WITNESS or reference release.
S7 1015 does NOT become an acceptable production-facing capability declaration.

This NEW namespace is magic `FXC3`, header version3, named selection
`FXC3-S8-20261114` (exact16 ASCII bytes). No downgrade/fallback or capability
superset acceptance exists. Header magic/version/type/direction/exact serial/
bounded length are checked BEFORE any advertised body is read/allocated.

Client HELLO body56 = challenge32 + exact selection16 + exact namespace-local
capability mask:u64. Server HELLO body80 after envelope = same challenge32 +
configured policyID16 + exact selection16 + configured policyGeneration:u64
(current host selection1) + exact capabilities:u64. Client validates ALL values
and the unassigned source/attachment/generation/correlation/cursor envelope;
service incarnation must be nonzero. This challenge/value correlation does NOT
attest a remote binary or replace actual SSH authentication/deployment policy.

| Namespace-local bit | Symbol | Exact implemented mechanism |
| --- | --- | --- |
| 0 | NEW_SOURCE | original durable epoch before new source startup |
| 1 | INPUT_RESULT | actual FULL/UNKNOWN original PTY syscall ticket |
| 2 | NATIVE_CD | original typed native CD/outcome/consume protocol; no mapped authority |
| 3 | CONTROLLER_TRANSFER | actual serialized live-controller handoff receipt |
| 4 | SOURCE_QUERY | retained source/control facts; never new membership/current state |
| 5 | BOUNDED_OUTPUT | raw PTY-byte observations, explicit consume,1MiB backpressure |
| 6 | METADATA_RETIREMENT | exact S5 reference-fenced metadata ACK; not source death/release |
| 7 | NATIVE_QUERY | exact S7 single actual pending native query + known/history distinction |
| 8 (reserved, ABSENT) | ROOT_WITNESS | NOT implemented/admitted by this protocol |
| 9 (reserved, ABSENT) | SOURCE_REFERENCE_RELEASE | NOT implemented/admitted by this protocol |

Symbolic definitions are in wire.h and the independent strict Kotlin decoder.
The exact offered/requested mask is255. Any unknown/reserved/legacy mask refuses.
This namespace is DISTINCT from the original proposed FXC2 mask, even where bits
have the same numeric positions. METADATA_RETIREMENT never means reference release
or remote-process-tree closure.

## Complete S8 type allocation

Every server body starts with the existing120-byte envelope; all client types
except HELLO do likewise. Integer byte order/network bounds remain explicit in
wire.c and CustodianS8Wire.kt. No decode is selected by magic or bitmask alone.

| Client type | Meaning | Server type(s) |
| --- | --- | --- |
| 1 | exact S8 HELLO | 101 HELLO_REPLY |
| 2 | OPEN_NEW | 102 OPEN_RESULT |
| 3 | INPUT | 103 INPUT_RESULT |
| 4 | INPUT_ACK (FULL only) | 104 INPUT_CONSUMED |
| 5 | RESIZE | 105 RESIZE_RESULT |
| 6 | RESERVE_CONTROL | 106 CONTROL_ID |
| 7 | native CONTROL | 107 ordered Native,118 CONTROL_SUBMITTED,116 historical outcome |
| 8 | CONTROL_CONSUME | 108 CONTROL_CONSUMED |
| 9 | SOURCE_QUERY | 119 SOURCE_STATUS,120 CONTROL_STATUS |
| 10 | ATTACH | 121 ATTACH_RESULT |
| 11 | ATTACH_CONSUME | 123 ATTACH_CONSUMED |
| 12 | ATTACH_QUERY | 122 ATTACH_STATUS |
| 13 | OUTPUT_QUERY | 126 OUTPUT_RANGE |
| 14 | OUTPUT_CONSUME | 127 OUTPUT_CONSUMED |
| 15 | OUTPUT_RETIRE | 128 OUTPUT_RETIRED |
| 16 | OUTPUT_QUERY_STATE | 129 OUTPUT_STATE |
| 17 | CONTROL_RETIRE | 130 METADATA_RETIRED |
| 18 | ATTACHMENT_RETIRE | 130 METADATA_RETIRED |
| 19 | RETIRE_QUERY | 131 METADATA_RETIRE_STATUS |
| 20 | SOURCE_SNAPSHOT | 133 CURRENT_SNAPSHOT (actual response only) |
| 21 | SNAPSHOT_ACK | 136 SNAPSHOT_ACKNOWLEDGED |
| 22 | SNAPSHOT_QUERY | 134 HISTORICAL_SNAPSHOT |

Other emitted server types:109 raw PTY DATA,111 SOURCE_STATE,112 REFUSED_NO_SEND,
113 UNKNOWN,124 OLD_NATIVE (original operation/controller),125 OLD_INPUT,
135 PRE_ANCHOR_NATIVE. Type110/114/115/117/132 and unknown types are RESERVED and
reject before body allocation. There is no RELEASE_REFERENCE request/result.
S7 native-query and S5 durable-retirement/source-unknown boundaries remain intact.

## Source/client and evidence

The new keeper translation unit references immutable S7 control/attachment/query
handling and immutable S5 owned source/journal/writer/output/retirement code.
New wire.c and bridge.c select ONLY the explicit new namespace. No old source is
patched. Native7, TERM source/compiled data and S6 supervisor remain unchanged.
The server C pure validator emits the deterministic HELLO vector consumed by
CustodianS8WireTest. The Kotlin reader is IO-free to construct, retains its given
stream, detects0/invalid counts/truncation, copies values, permanently latches
framing loss and never closes a shared stream. EOF is pipe knowledge only.

2 NEW actual local AF_UNIX/PTY cases passed: real exact-negotiated original
native/Unicode builtin-read/query; six invalid selections actually disconnected,
then the SAME original keeper accepted a correct selection.14 captured original
PID/start identities absent after explicit owned teardown. No S7 ten-case rerun.
Final C change rejects reserved110, covered by the focused C header test without
repeating the two real scenarios. Kotlin6 pure stream/value methods passed using
the actual C vector. Exact source/binary/test relation and first logs are in
`docs/research/ssh-custodian-s8-protocol.json`.

No actual SSH subsystem/network/auth proof or production selection is claimed.
The strict framing decoder is necessary client code, not yet the actual private
controller/receipt issuer or Application mapping composition. Fixed subsystem
transport opening/custody, current actual controller and native continuation,
per-client namespace witness, manual immutable deployment/target ABI and original
service continuity/recovery remain implementation gates. Public/value facts cannot
construct those authorities. Standard raw SSH PTY+shell remains separate.
