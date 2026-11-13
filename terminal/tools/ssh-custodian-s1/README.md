# Persistent custodian implementation: first host stage

This is additive authored Apache-2.0 server source, not an installed server package,
APK selection or CUSTODIAN_V2 admission. H1/H2/native7/TERM files and proofs are unchanged.
The accepted ADR0010 subsystem/inner-PTY choice has no pending consent question.

The actual daemon is a sibling of the bridge under the isolated test supervisor. It
owns the original shell fork, PTY master, authenticated native socket and private
journal independently of the bridge. The fixed relay requests no outer PTY/shell/exec/
env and never starts/installs the daemon or injects stdin initialization/navigation.
Native7 owns shell readiness/cwd, and its actual original fork PID+UID are checked on
every datagram. Child PTY bytes stay DATA. Correlation IDs/hashes are not attestation;
local IPC authenticates kernel PID+UID, under the disclosed same-UID/admin/kernel
trust boundary. No isolation from hostile same-UID or sourced parent code is claimed.

The FXC2 header is bounded/directional/typed/contiguous before body reads, with no
resynchronization. Original-source input has 64 fixed records/1MiB; write once, FULL
only for a full actual PTY syscall, otherwise UNKNOWN/no replay. ACK requires exact
known-FULL metadata. All six origins are original-source bound. FULL is not program
consumption, shell idle, cwd or navigation authority. A foreground-ready fixture marker
is used solely to phase the builtin-read test. An earlier test sent response bytes
before establishing that phase and did not observe read completion within its deadline;
that observation is retained in ignored early-input-read-not-yet-established.log and
is not described as proof of lost bytes or a safe-boundary guarantee.

First source fork/input requires a forced START_MAY_HAVE_EFFECT/INPUT_MAY_OCCUR epoch,
including the full future input-ID range. The journal has a private explicit manual
initializer, anchor, fixed bounded checksummed metadata, owner lock and atomic snapshot
replacement. CRC detects corruption, not malicious-write authenticity. Missing/partial/
corrupt initialized state never resets. Same-process store reservation precedes every
owner descriptor. Close is once-only; aux uncertainty keeps the primary unattempted,
and last-close failure stays logical HELD without a kernel-lock claim. Crash/restart
retains historical UNKNOWN source work; neither PID nor empty process listing restores
a PTY or authorizes a fresh replacement. No raw input/output is persisted.

Output queue is 128 bounded frames; combined attached/detached DATA is capped at1MiB.
Detached bytes remain in memory and PTY reads backpressure at capacity, so foreground
output can block. Input/native pumps remain independent. There is no reconstructed
screen or claim of uninterrupted output. Parent exit, native EOF and PTY EOF are
separate observations; no automatic source close/kill/release is implemented.

Implemented/tested here: first-source start, actual native READY, ordinary input/result/
ACK, resize, private epoch, retained source after bridge loss, duplicates/conflicts,
malformed ingress and no restart replay. CD/control/handoff/query/ref-release remain
unimplemented and fail closed. There is no namespace witness, current mapped lease,
server custody receipt, production close/recovery, App owner ingress or AvailableSsh.
This is required implementation progress, not a permanent unsupported-feature waiver.

Next source stages remain mandatory: asynchronous bounded metadata writer for active
source admission/outcomes (no fsync input freeze), native7 typed CD + non-evicting
correlated consume, explicit authenticated attachment handoff/query/retention/recovery,
namespace sampling bound to the ACTUAL custodian source, immutable manual deployment
policy and service-supervisor acceptance. Full SFTP every-client witness/anchor and
Application private graph integration remain independent required gates.

Run the source-built isolated host checks:

```
python3 terminal/tools/ssh-custodian-s1/build_host.py --shell /exact/host/zsh
```

The harness uses a fresh private root and AF_UNIX socket, no TCP/Docker/sshd/device,
records actual PID/start/session identities and bounds resources/deadlines. It tries
ordinary exit then explicitly terminates/reaps ONLY captured test-owned children.
This fixture teardown is not a production close/escaped-work policy. Original source
and all earlier proof artifacts are preserved. Test-private trees are removed only
after exact captured process identities are absent; no broad process matching/kills.

Host compiler/libc fingerprints and input inventory are recorded. Host ELF is NOT
assumed compatible with the pinned Debian2.36 server. The separately approved local-only
OCI/signed snapshot compiler/source/license closure must still build the server overlay
before network/service acceptance; no packages are installed or silently substituted by
this host script. Production immutable policy checks remain required before shipping.
The separate pinned zsh/ncurses/data/compiler runtime notices/source obligations remain;
this new source notice is not blanket clearance of an image or the excluded historical65.
