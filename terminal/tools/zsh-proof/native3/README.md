# Native3 controller proof: ownership handoff remains unsolved

Additive, host-only Python controller experiments using the **unchanged native2
shell**. No native3 C patch, new shell protocol, production adoption, shared
contract, Android build or app transaction is implemented.

```bash
python3 -u terminal/tools/zsh-proof/native3/probe.py \
  --zsh /scratch/zsh-native2-host --scratch /scratch/native3
python3 terminal/tools/zsh-proof/native3/verify.py \
  --host /scratch/zsh-native2-host --arm64 /scratch/zsh-native2-arm64
```

`probe.py` runs 27 actual host PTY cases, retaining four counterexamples. The
source's signal-driven cd/chpwd or read after VALID, and an unread target change,
defeat a naive local generation/CAS predicate even after CHECK. `commit()` always
refuses: there is no native context ownership operation to authorize it. This
does **not** satisfy full application synchronization.

`controller.py` models authenticated/versioned/session/contiguous-sequence native2
reports through the preserved native2 kernel-credential client. CWD is an
observation, unknown logical/physical mapping cannot construct a binding,
historical RESULT cannot replace current cwd, and lost unfinished outcomes stay
unknown. Both contexts are retained through a pending/uncertain proposal; no
automatic close or command replay occurs. Explicit fixture disposal of an
unreferenced probe is separate from context transfer.

Every post-attachment fixture tty write is owned by its original context and
journaled before enqueue/write, including IME fragments, paste and terminal
responses. This is synthetic test input, **not a production input logger**. A
controlled partial write reaches the real PTY and then fails; its unknown intent
is retired without replay, and subsequent explicit user input remains live.

Paused delivery really leaves the native control socket unread. Linux /proc cwd
checks and a blocked-read scheduling oracle are independent host test evidence,
not production idle predicates. No fixture injects navigation text or interrupt
keys: commands/Enter and one line-clear action are explicit test-user actions.

[Findings and minimal proposed ownership operation](../../../../docs/research/zsh-native3-proof.md)
distinguish implemented refusal from the unimplemented design. Original native2
29 + native1-adapted 30 regressions reproduce unchanged; earlier native1/rejected20
inputs are pinned by `evidence-lock.json`. Previous ARM64 compilation/alignment
evidence is verified by hash only, not rebuilt or executed in this slice.
