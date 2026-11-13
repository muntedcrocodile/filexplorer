# Original-source query stage of controller recovery

Separate authored Apache-2.0 source revision from immutable S2-CD. New HELLO mask55
adds only read-only QUERY32 to prior23. No attach, witness, SAFE, mapped lease or
CUSTODIAN_V2 authority is advertised. No App or native7 source is changed.

SOURCE_QUERY9 is an exact120-byte envelope + nativeID8. Zero nativeID returns
SOURCE_STATUS119: format1/flags, actual native session/last authenticated native
sequence+epoch, source input generation and last input ID, native ID highwater,
output offset+retained-byte count, first unknown input, original controller
generation, and at most16 bounded control summaries. Nonzero nativeID selects
only the original daemon's actual retained control record; CONTROL_STATUS120 carries
original attachment+generation/nativeID/correlation, separate known-final and
known-consumed flags, stage, exact full historical final if known. Pending/UNKNOWN
cannot manufacture a final/no-effect/rollback. New wire lengths/types/directions
are bounded before body read, with no allocation/resync from an unvalidated length.

The single source actor serializes queries with its actual input/control events;
these are last ordered observations, not instantaneous kernel/UI equality. READY,
CWD or a historical final does not prove command-idle. New user input/signals can
follow any query. Queries do no native send, stdin write, filesystem IO, consume,
START or controller mutation. The original source continues independently of the
bridge. A new actual authenticated bridge can inspect the same live daemon/source
without a replacement shell. Copying those genuine facts cannot make it an input
controller: actual owns_source membership remains absent. Existing exact kernel
PID/UID native and AF_UNIX checks, bounded queues, nonreplayed UNKNOWN and original
source/fd lifecycle are preserved. This is not isolation from hostile same-UID code.

Actual attachment/ownership handoff with durable intent/effect/receipt and explicit
old/new controller retention is the next implementation stage. This stage supplies
its original-source/outcome query rather than claiming a second CHECK solves it.
Unknown old channels, source changes, old pending input/outcomes and lost consume
ACK must be retained through that next stage. Neither PID resurrection, automatic
retry/reconnect/install nor source termination is implemented or inferred here.
Server namespace/every-client witness, compiled manual deployment/supervision and
production client/App authority still require their actual independent gates.

Host build/harness uses the same pinned selected native7 shell and authored TERM
asset and exact owned AF_UNIX/PID-start fixture lifecycle. No TCP/SSH/Docker/device
or deployment. All earlier S1/S2/CD files/binaries/results remain unchanged.

Validation: source-built host binaries and exact inputs are recorded in
`terminal/ssh/h3s-s3-query-evidence.json`. Four native primitive checks and23 actual
AF_UNIX/bridge/controlling-PTY cases passed in
`/tmp/test.log`: all17 retained S2-CD cases under the exact
new source/framing selection plus6 query cases (absent/noSTART; builtin-read input
and shell state live; same original source after outer loss; exact historical final
versus newer cwd and explicit separate consume; UNKNOWN after writer loss; copied
query facts refused as input authority). Exact owned PID/start/session children
were terminated/reaped and absent before private-root removal. This deliberate
fixture teardown is not production source-release or escaped-work accounting.
