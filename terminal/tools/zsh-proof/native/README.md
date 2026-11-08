# Native zsh command-idle proof (test-only)

This patch is for the pinned zsh 5.9.2 release, not FileXplorer production. It
reuses the genuine shell and its line editor. `source-lock.json` records every
changed input's pre/post hash and the patch hash. The original script-only
candidate and its three failing-gate regressions remain unchanged one directory
above. They must still report REJECTED against the unpatched binary.

Use the reference-projects workflow and a scratch extraction of the verified
release tar, separate from the pinned reference checkout. Apply and build:

```bash
python3 terminal/tools/zsh-proof/native/apply_patch.py /absolute/scratch/zsh-5.9.2
# Configure in that scratch release with the same flags/dependencies as the
# original proof; select the five static modules using select_modules.py.
# See docs/research/zsh-native-proof.md for exact validated build inputs.
python3 -u terminal/tools/zsh-proof/native/probe.py --zsh /absolute/scratch/zsh-5.9.2/Src/zsh
```

The native fixture has no authorizing script callback or safe-report function.
The reserved SOCK_SEQPACKET socket is transferred once via FX_NATIVE_FD before
user environment import; the variable is removed, the fd is internal/CLOEXEC and
forked children close it before traps or shell code. The native protocol retains
bounded request IDs, input epochs, cancellation and one pending operation.
Request/reply framing stays independent of terminal stdin/stdout. Kernel
credentials authenticate the launcher and actual parent-shell sender.

This is a narrowly supported experimental gate, not production synchronization.
Unknown tty readiness is never safe. Boundary/CHECK responses are observations
and epoch validations, not permission to switch or destroy an application tab.
The fault-injection variable FX_TEST_TTY_UNKNOWN exists only for this test patch.
The fixture's KEYTIMEOUT and host SIGSTOP scheduling are test arrangements, not
production behavior. No navigation command/newline/Ctrl+C is written to stdin.

Custom watch fds/timed callbacks prevent authorization. Control-origin cd uses
native builtin semantics with -q, suppressing chpwd hooks. The gate does not
supply shell-originated cwd events, broad lifecycle recovery or an app handoff
transaction. Same-UID hostile processes, malicious code sourcing arbitrary native
code into the parent, and all Android runtime/device behavior remain outside the
host evidence. The findings enumerate further limits and notice obligations.
