# S6 explicit independent supervisor boundary

Additive owned AF_UNIX/PTY host slice under the existing full H3S implementation
and isolated owned-process authorization. No TCP/Docker/sshd/system service install,
user-server deployment, native7/TERM mutation or App `CUSTODIAN_V2` selection.

New authored supervisor.c is a manually invoked external lifecycle owner of the
EXACT source-built S5 custodian. It does not initialize missing state, accept SSH
stdin commands, automatically start on bridge connection, restart a dead keeper,
or adopt a PID/file as original authority. The keeper remains the actual parent
and credential-checked native peer of its shell. The supervisor owns its actual
forked child before startup observation and waits only that original child.

The actual bounded opening exists before program/pipe/fork acquisition. Program
O_PATH|NOFOLLOW and exec-error endpoints are retained before operations. Child
setup uses pre-frozen administrative argv/env, a new real session, descriptor
allowlist and execveat of the actual held executable. Setup/exec reports are
lifecycle facts only; pipe EOF can also follow child death and is NOT an exec
acknowledgement. No pipe/status fact claims listener/source/native readiness. Close
failure keeps exact attempted FD/call custody, never retry/isClosed/no-op upgrade.

A TERM/HUP request to the supervisor reports HELD and retains the original child;
it does not signal/close/kill the source custodian or its foreground work. Actual
keeper exit is reaped as that actual child and reported UNKNOWN source custody,
with no automatic replacement. A killed supervisor may be unable to retain its
own in-process references, but the independent keeper must remain the genuine
original Native/PTY/journal actor; this is tested, not assumed from setsid alone.

A separate Python host harness will validate the actual spawned child kernel
parent/session/start identity before effects, then use the unchanged S5 real
bridge/PTY protocol. Cases: actual supervisor death while builtin-read/vars/PTY
survive explicit bridge/controller transfer; live supervisor stop request keeps
same source/child reference and input; actual keeper loss is not a source/escaped
work retirement or automatic restart. Teardown signals/reaps ONLY exact captured
fixture process identities. No process matching/kill or stale PID adoption.

This does not prove systemd/OpenRC/logind/cgroup/logout policy or host reboot/keeper
crash recovery. The source keeper's own death still loses its original kernel
endpoints and leaves historical/UNKNOWN source work. A manually installed service
must specify and demonstrate its real deployment supervision/session policy before
production admission. Namespace/every-client witness/anchor/private-journal/client
resume and actual Application issuer remain separate required integration.
