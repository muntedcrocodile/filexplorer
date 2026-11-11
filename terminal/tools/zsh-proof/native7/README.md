# Native7 same-shell CD proof

Pinned zsh5.9.2 archive/commit and native1/2/4/5/6 chain are unchanged. Apply
`apply_patch.py` only to the exact locked native6 source in a NEW source/build
root. It verifies the native6 preimage, native7 patch and resulting C postimage.
Never patch old source trees or binaries. New code is FileXplorer Apache2; zsh/
ncurses/per-file obligations and authored-only terminfo selection remain.

Reproduce from original source, not an opaque binary:

1. Rebuild the authored-only candidate dependency/baseline through
   `shell-candidate/tools/build.py` and `host_boundary.py` in a separate checkout's
   ignored build root, preserving existing artifacts first. These SHA-verify
   original zsh/ncurses archives and build the pinned source/selected static tinfo.
2. Copy that configured source-built zsh tree to a distinct host/ARM64 scratch
   root; apply native7. Or freshly extract the verified original zsh archive,
   apply native1/2/4/5/6/7 in order, configure with the same five static modules
   and authored source-built libtinfow.a paths as the candidate recipe. No new
   upstream Functions, code/data dependencies or fallback database is selected.
3. `make -j4` builds host or ARM64 according to that root's configuration. ARM64
   uses API35/NDK29 and the candidate's 16KiB linker flags; NEVER execute it here.
4. Run `python3 -u terminal/tools/zsh-proof/native7/probe.py --zsh /host/Src/zsh --scratch /new/tests`.
5. Preserved scenarios: `regressions.py native6|native5|native4 --zsh ... --scratch ...`,
   then `regressions.py native2|native1 --zsh ...` (these two accept no scratch arg).
   Adapter asserts ACTUAL native7 READY, preserves original scenario files and
   only adjusts legacy CHECK token shape for native1/2. Original proofs/results
   remain immutable. It does not translate native7 CD outcomes into old results.
6. `inventory.py --host /host --android /arm64 --out /new/evidence` records all
   51 actual compiled zsh C input hashes, patch/selected static dependency/data,
   compiler and ELF 16KiB evidence. Its dependency paths reference the candidate
   source-built fixtures; adapt scratch path selection explicitly when rerooting.

Native7 is a separate host/Python typed actor proof plus ARM64 compile, not a
Java/JNI/D8 production CD bridge. Candidate APK still contains native6; original
and typed-checkpoint APKs/evidence are separate preserved snapshots. A later
coordinated production packaging target must include native7 and its full source/
notices in the actual integrated APK and verify it again.

Protocol and exact shared API proposal:
`docs/research/zsh-native7-proof.md` and
`docs/research/terminal-production-bridge-contract.md`.
Native7 retains legacy NAV/RESULT commands only for preserved host regressions;
the new typed CD writer never sends them or uses their evicting history as CD
authority. Production must expose only its admitted typed operation allowlist.
