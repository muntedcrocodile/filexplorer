# Native4: test-only source context retention

Implemented native ACTIVE -> RETAINED ownership effect, with a non-evicting
outcome slot and explicit consume ACK. This is not target attach, rejoin, an app
transaction or production shell adoption. No prior proof source/results change.

```bash
# Fresh verified zsh 5.9.2 scratch extraction; never patch old builds.
python3 terminal/tools/zsh-proof/native/apply_patch.py /scratch/native4
python3 terminal/tools/zsh-proof/native2/apply_patch.py /scratch/native4
python3 terminal/tools/zsh-proof/native4/apply_patch.py /scratch/native4
# Configure/select_modules.py/make using the recorded host or Android flags.
python3 -u terminal/tools/zsh-proof/native4/probe.py \
  --zsh /scratch/native4/Src/zsh --scratch /scratch/native4-tests
python3 -u terminal/tools/zsh-proof/native4/regressions.py native2 --zsh /scratch/native4/Src/zsh
python3 -u terminal/tools/zsh-proof/native4/regressions.py native1 --zsh /scratch/native4/Src/zsh
```

Wire version is **5.9.2-native4**. Every native control report token is
`session,epoch,sequence,context,generation,ACTIVE|RETAINED`. Legacy tests run only
through the explicit versioned adapter, which checks real native4 READY, strips
owner fields from legacy message tokens and restores them for legacy CHECK.
The adapter does not authorize new ownership operations.

The effect changes source native owner context/generation and records COMMITTED
at one existing native safe phase. It does not cd, replace a PTY, kill work, write
stdin or wait for a UI acknowledgement. Ordinary input/programs/traps continue
under retained ownership. Both actual source and target PTYs are held before send;
all queued/IME/paste/key/terminal-response bytes retain the original source route.
Any source input intent since enqueue conservatively conflicts with UI commit;
the source remains visible. No fake REJOIN is sent.

31 host cases pass plus 59 unchanged earlier cases through the native4 adapter.
The original native3 27 cases/four counterexamples reproduce unchanged on their
original native2 binary. Context retention does not solve an unread target event
or the two-context app transaction. Host and ARM64 compile-only evidence, exact
slot/wire semantics, pins, FOSS provenance and remaining gates are in the
[findings](../../../../docs/research/zsh-native4-proof.md).

Audit/failure/pressure seams are TEST ONLY. The diagnostic pipe cannot settle a
client outcome, reattach a socket or supply a fake receipt. Lost final report means
client UNKNOWN while native can be COMMITTED; retain both contexts, never replay.
