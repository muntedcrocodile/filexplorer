# Native6 bounded lifecycle proof

Native6 allows ATTACHED -> RETAINED via RETAIN_CONTEXT (next navigation) or
DETACH_CONTEXT (explicit compensation). REJOIN_CONTEXT still requires RETAINED
and conditionally makes ACTIVE. All native5 expected-session/owner/generation/
epoch/mapping/safe-phase and non-evicting slot/consume/unknown rules remain.
Operation kind is part of duplicate identity. READY is 5.9.2-native6.

Apply native1, native2, native4, native5, native6 patches to a NEW verified zsh
5.9.2 extraction, configure/select the same five modules, then build. Never
apply to an old proof tree. Host commands:

```bash
python3 -u terminal/tools/zsh-proof/native6/probe.py --zsh /scratch/native6/Src/zsh --scratch /scratch/tests
python3 -u terminal/tools/zsh-proof/native6/regressions.py native5 --zsh /scratch/native6/Src/zsh --scratch /scratch/tests
python3 -u terminal/tools/zsh-proof/native6/regressions.py native4 --zsh /scratch/native6/Src/zsh --scratch /scratch/tests
python3 -u terminal/tools/zsh-proof/native6/regressions.py native2 --zsh /scratch/native6/Src/zsh
python3 -u terminal/tools/zsh-proof/native6/regressions.py native1 --zsh /scratch/native6/Src/zsh
```

12 new actual host cases + 104 preserved scenarios pass. The Linux test executor
releases explicitly registered logical refs, holds unresolved operations/input,
reaps its actual direct child, and closes only with no live session members.
Detach/EOF is not termination or process death. Deliberate confirmed termination
uses pidfds separately and does not fabricate an operation result. Session scans
are not a production daemon/cgroup ownership solution.

The pinned ncurses6.6 dependency and native6 ARM64 API35/NDK29 were rebuilt in
separate scratch roots. See [findings](../../../../docs/research/zsh-native6-proof.md)
for exact pins, 16KiB ELF, source inventory, policy limits and packaging gates.
No production/JNI/shared/UI or normative adoption.
