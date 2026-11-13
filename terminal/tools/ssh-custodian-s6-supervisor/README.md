# S6 independent supervisor / original keeper boundary

Original authored Apache-2.0 source; local host selection only. No new dependency,
server installation, system service change, SSH/TCP/Docker/device operation or App
admission flag. S1..S5, native7/H1/H2/TERM sources, original binaries and proofs stay
unchanged. The build verifies and copies only the exact S5 custodian/bridge binaries
from the40-case source inventory; it does not relabel old cases as new supervision
coverage or alter the source that owns the native peer/PTY.

The manually invoked supervisor receives bounded administrative argv, not SSH stdin,
profile/environment commands or client executable paths. Its actual opening exists
before executable/pipe/fork acquisition. The actual executable is held O_PATH with
NOFOLLOW and fstat checks; `execveat` uses that same descriptor. Child argv/env are
frozen before fork, stdio is actual `/dev/null`, and unrelated inherited descriptors
are closed before exec. A failed close/setup prevents that child exec; no fallback
pathname/interpreter or source retry occurs. The host-owned executable acceptance
is not a production root-admin deployment-policy proof or binary attestation.

The supervisor captures its actual kernel-forked child before closing endpoints or
publishing lifecycle observations. The child creates an independent session and
executes the unchanged S5 keeper; that keeper remains the actual launcher/parent
and credential-checked native peer of its original shell. The supervisor never
opens the keeper journal/PTY/native endpoints, so it cannot replace their original
ownership by sharing descriptors or announcing a PID. It waits/reaps only its own
actual original child. A PID/status line selects no production capability. The
host harness independently checks the real kernel child/parent/start/session and
executable relationship before connecting to the existing real service protocol.

Exec-pipe EOF is explicitly **not** exec/source readiness: child death can also close
that pipe. Only the actual keeper/native/PTY protocol establishes its own observations.
Partial/error/timeout pipe facts remain separate. Output loss or a lifecycle status
never starts/replaces/replays a source. The supervisor does not initialize missing
state or automatically restart a keeper. An actual keeper exit is reported as
`CHILD_EXIT_SOURCE_UNKNOWN`; that is not escaped-work retirement or death proof.

TERM/HUP to a live supervisor records `STOP_HELD` and keeps the original child
reference. It does not forward signals, close the keeper's endpoints, kill a shell/
foreground job or claim successful source shutdown. Forced supervisor death can lose
its own in-process references; the actual independent keeper must then demonstrably
survive and retain its original endpoints. This is verified by real loss/input tests,
not inferred merely from `setsid`, ignoring HUP, a background process or a PID file.

Each captured supervisor descriptor closes at most once. Before/after-effect close
failure retains that exact reference/attempt and reports HELD; the loop never retries
or uses `isClosed`/a later no-op to upgrade it. A failed exec-observation close disables
future reads of that attempted descriptor. There is no library flush/descriptor-reuse
cleanup. Actual keeper retirement remains UNKNOWN even if the supervisor reaps its
own child; no successful all-reference/source-close receipt is emitted.

## Actual host evidence

`build_host.py --shell <exact-native7-host-zsh> --s5-binaries <verified-S5-output>`
compiles the supervisor with recorded compiler/source hashes and ELF libc-only
NEEDED evidence, verifies unchanged S5 binaries, and runs11 actual local cases:

1. Kill/reap the real supervisor while the SAME keeper/native parent/PTY/shell,
   variable and builtin-read survive. Kill the original bridge, explicitly commit
   a new controller attachment, then send genuine input to that original read.
2. TERM then HUP to a live supervisor returns HELD, keeps its actual child and
   allows real input on the same source; no automatic foreground termination.
3. Kill the actual keeper: the original supervisor reaps it and reports UNKNOWN,
   performs no restart, and a real owned foreground Python remains alive. The
   original durable source epoch is unchanged; only explicit fixture teardown ends it.
4. Eight test-linked close faults: before/after actual close of each of the four
   supervisor-held descriptors. Exact original references remain HELD and have one
   attempt even after repeated stop signals; the same actual source/input stays live.

Fault environment/wrappers are in a separate test-linked executable only; they are
not linked into the normal supervisor or S5 keeper/bridge. Every exact captured
PID/start/session is deliberately terminated/reaped/absent before private-root
removal. Test teardown is not a production source/escaped-work retirement policy.
No original40 S5 cases are rerun or claimed as proof of this new process boundary.

## Remaining deployment / ownership gates

The host's actual supervision/session behavior does not prove a production
systemd/OpenRC/logind/cgroup/logout/stop policy, reboot survival or recovery after
the keeper itself dies. The real deployment supervisor must live outside sshd
session lifetime and its exact kill/stop behavior must be audited and exercised.
Returning HELD cannot prevent an external service manager/admin/kernel from killing
an entire cgroup. No auto service install/configuration is provided here.

Pinned server compiler/sysroot/source/license selection, actual installation policy,
source-keeper namespace/every-client SFTP witness/anchor, authenticated client resume,
original private journals/controller/TerminalEngine owner and Application issuer
composition still remain. This code does not clear `CUSTODIAN_V2`, mapping/Available,
SAFE/current cwd, recovery-adoption or source-death authority. It is a concrete
external-lifetime boundary, not full-v1 SSH completion.
