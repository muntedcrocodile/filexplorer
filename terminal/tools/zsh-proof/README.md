# Zsh host proof — deliberately rejected candidate

This is test-only code. It is not loaded by the Android app. Successful ordinary
navigation scenarios do **not** establish a safe synchronization protocol. The
harness requires the consumed-prefix, vi operator and incremental-search
counterexamples to reproduce, including with the optional KEYS hardening.

Pin: zsh 5.9.2, upstream commit ddee3e7a751a4f03d5a1041fd44bb7af7bc0cebb.
Release tar SHA-256: 36fa734374b44783582cec09bcd67822e2f992c779ec1624ab5596df078d2f81.
Build outside the project from a verified, pristine release extraction. Use Bash:

```bash
# Supply host terminal-library development headers/libraries through CPPFLAGS and
# LIBS when they are not installed in the standard locations.
bash terminal/tools/zsh-proof/build_host.sh /absolute/zsh-5.9.2 /tmp/zsh-proof-host
python3 -u terminal/tools/zsh-proof/probe.py --zsh /tmp/zsh-proof-host/Src/zsh
```

The selected static modules are main, zle, zleparameter, parameter and system.
No optional upstream Functions/Completion files are installed; the fixture clears
fpath. `integration.zsh` is an original candidate startup hook provided via the
fixture's ZDOTDIR, not vendored shell source. `audit_inputs.py` records the exact
selected C inputs, generated-source distinction and notice hashes for review.
It does not generate an automatic license verdict.

Each fixture uses a real controlling PTY and a dedicated Unix SOCK_SEQPACKET
control channel. Requests are bounded hex-encoded path data. The test client
requires kernel SCM_CREDENTIALS matching the actual shell PID and UID on every
report, independent of claimed PIDs, output/OSC text or inherited tokens. External
child messages are rejected. Same-UID hostile processes and arbitrary malicious
code sourced into the parent shell are outside this authentication claim. Children
still inherit the fixture control endpoint; request stealing/denial and descriptor
confidentiality are unresolved, not prevented by peer-PID validation.

The candidate's callback gate is intentionally tested both with and without a
KEYS guard. Counterexample runs are marked in output and must not be removed to
turn this fixture into a falsely passing acceptance suite. A pass on those tests
means the unsafe behavior reproduced. No requestDirectory/SafeBoundary core event
is emitted, and no production code changes are part of this proof.

No navigation command, synthetic Enter or Ctrl+C is sent through terminal input.
Only scripted user commands and program keystrokes enter that stream. SIGSTOP/
SIGCONT is used solely to arrange simultaneous ready descriptors in a host test;
it is not part of the proposed protocol. KEYTIMEOUT is lengthened in the fixture
to make incomplete key-sequence experiments deterministic; it is not a production
keyboard setting. Absence checks are bounded observations, not idle detectors.

The findings document records the test results, source/API gaps, selected-license
review, Android compile-only result and further gates:
[Zsh boundary proof](../../../docs/research/zsh-boundary-proof.md).
