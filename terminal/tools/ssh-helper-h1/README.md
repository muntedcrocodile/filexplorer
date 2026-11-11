# H1 genuine helper boundary: bounded host proof

2026-11-11. Approved additive host implementation of unadopted subsystem mode B.
See [wire/input/custody semantics](PROTOCOL.md) and the
[reviewed admission/deployment proposal](../../ssh/HELPER-ADMISSION-PROPOSAL.md).
Standard raw SSH PTY+shell, production local owner, native7/proofs, original TERM
artifacts, app/core/workspace/Connections/SftpIo and build graph are unchanged.
No namespace witness, actual prepared-issuer integration, mapped availability,
initial attachment or synchronized tab commit is implemented here.

## What runs

`remote/SshHelperSubsystem` is a narrow independently authenticated fixed-name
subsystem port. It reuses unchanged SshPtySecurity/OwnedSshSocket, drains stdout and
extended data independently, bounds frame writes and retains output revocation,
write-failure monitor and sticky uncertain close. Open result is subsystem acceptance
only; Unknown records stage and whether subsystem creation may have happened.
Some request/auth failures are conservatively UNKNOWN, not invented native shell
rejection. Constructor/create does not connect. There is no raw/helper fallback.

`helper.c` owns one real controlling PTY and credential-checked native7 parent.
Child PTY data is framed separately from native reports. Typed INPUT_RESULT records
actual original PTY write, not SSH flush. CD is a separate native data operation with
an actual prior-input barrier. No native protocol/C patch was made. Its private
records, frame queues and bytes are bounded; it is not a multi-account server daemon.

`HelperFrames`, `HelperProofClient` and `HelperProofTest` live ONLY in terminal test
source. The proof has private canonical intent/operation membership, original
session routing, metadata journal barriers and native receipt correlation. It
issues no shared capability. Missing/wrong issuer/witness always refuses mapping;
a matching `/data` in a fixture is not proof of an SFTP namespace. All-origin tests
exercise registered origin tags/FIFO custody; real Engine/View/IME integration for
this new helper path remains future production work.

## Reproducible server-compatible source build

The host is glibc2.41/GCC14.2; the controlled server is glibc2.36. No host-linked shell
or helper was copied into that server. The approved builder uses only the existing
verified cached fixture image and signed Debian Snapshot20250224T000000Z. Exact top
packages: gcc-12 12.2.0-14, libc6-dev 2.36-9+deb12u9, make4.3-4.1, patch2.7.6-7. It
resolves/verifies all86 selected binary/deb/license packages and50 source package
identities/checksums BEFORE compilation; unsupported signature/version/source stops.
It records existing Python/mawk/configure tool and transitive runtime dependencies.

Docker29 reports the cached image's OCI INDEX as `.Id`58d908d9..., not its config.
Two initial invalid registry-reference resolutions stopped without installing or
importing another base. The final build uses an explicitly approved local-only save:

- Original index: `58d908d9de906eac6025c2d1eaa96334969163dadf4e3f92570ff124d3645e64`.
- Selected amd64 manifest: `dfa0662fbb45d9aacc0bbf9b56aac0ac8a1746eaa207b3332c1f2cb1b1ea3e71`.
- Actual config: `a96f6c8774594600ea5badfa8b1f4b3b4498142b0070acffc86c60eec349fca3`.

`build_fixture.py` verifies all exported blob sizes/digests and each compressed layer
plus uncompressed rootfs diff ID against the config AND Docker inspect. Both stages
use the selected immutable named OCI context, with no registry substitute or mutable
baseline tag. The five original rootfs layers remain the final image's exact prefix.
No Docker daemon/global setting changed. All outputs are ignored under
`terminal/build/ssh-helper-h1`; original image/tag/config/manifests remain untouched.

Source inputs: original SHA-verified zsh5.9.2 archive36fa7343... and locked native
1/2/4/5/6/7 patches; original ncurses6.6 archive355b4cbb...; unchanged seven static
modules/56 compiled zsh C inputs, no upstream Functions. Native fx_control.c remains
921fd5865181d3221c10fc900164e7d3594006187cf8fb03fa6ac4da0dace124. Authored source
f8fcf41e... and compiled terminfo8958... stay exact; original65 are not newly selected.
No new external app dependency or build graph edge. Host compile only, no ARM64/Android
build or execution needed for this Linux-only gate; previous ARM64 artifacts unchanged.

The builder replaces terminfo data before generation, source-builds tic and authored
static libtinfo, then zsh/helper against the Debian2.36 sysroot. Final runtime stage
copies only owned runtime/source/notices from builder; `/opt/.../bin` contains helper
and zsh, no compiler. ELF version check refuses GLIBC requirements above2.36 or extra
NEEDED libraries. Actual NEEDED: helper libc.so.6; zsh libm.so.6 + libc.so.6.

Final immutable proof image:
`local/filexplorer-h1:5ebcdb295b67cb0e`, index
`aff533720f66dbdd821d8c1aff702783ddf5b3ec9fc9cdc0aeb396e8b53310bd`.

- Helper ELF SHA256: `e35a06e4d499a32746d16c9abdcf8b39110cd40994fba58b835e992051779375`.
- Zsh ELF SHA256: `71e2df03ca0a45eac216cab41b2582e12fa762b307af21100bd93c2aae66a5ca`.

Build command (reviewed Docker/snapshot prerequisites required):

```bash
python3 terminal/tools/ssh-helper-h1/build_fixture.py
```

The image includes321 selected-source files/headers/generators/patches plus exact
license texts and toolchain/source/deb checksum manifests under `/opt/filexplorer-h1`.
Fresh rebuilding uses the repository recipes AND the original pinned release archives,
not the selected-source directory as an independently complete upstream release.
Source archive identities are recorded; the selected86-package audit records source
archive metadata rather than downloading every upstream archive. New original source
is Apache-2.0. Zsh/ncurses/per-file obligations, glibc LGPL, GCC Runtime Library Exception,
Linux header exceptions and selected GPL builder-tool notices are retained. Compiler
GPL tooling stays builder-only. This is not a corresponding-source offer or blanket
clearance to redistribute the entire pre-existing Debian protocol-service image.
Existing server database contents/program capabilities are not newly cleared or
claimed universally compatible; this gate uses the verified authored entry explicitly.

## Narrow actual evidence

Final16 H1 test methods PASS/0skip:3 pure framing/journal methods and13 real methods
covering18 actual helper/PTY contexts. Three narrow adapter preconnect/bounds/before-
and-after-native-close methods also PASS on unchanged relevant adapter source. See
`evidence/validation.json` for exact commands/source/image/runtime hashes and selected
method names; logs retain successful checks and baseline verification.

Cases include real persistent variables/function/job, builtin read, literal newline/
Unicode path CD, foreground raw NUL/control/non-BMP bytes, actual inner-PTY SIGWINCH/
resize, all-origin prior/unencoded/FIFO barrier and original-context routing, native
prefix/vi-delete-operator/empty-search counterexamples, unknown readiness, cancel
before send/while queued/after effect, failed CD, non-evicting native slot pressure,
historical duplicate/conflict versus newer CWD, dropped input/final/consume reports,
actual partial PTY backpressure UNKNOWN without replay, kernel wrong-sender and
child-FD rejection, malformed framing, wrong outer context, missing/wrong mapping
issuer and journal corruption/UNKNOWN refusal. Some cases use multiple actual sessions.

The first expanded run passed15/16 and exposed legitimate native UNKNOWN-readiness
handling missing from the test actor. It was fixed to retain pending readiness, not
SAFE/final or lost channel, then targeted and final tests passed. No gate heuristic
or native7 change was introduced to obtain that result. Final strict quality/reason
validation preserves unknown logical mapping and historical/current separation.

This is not a rerun of all116 native proofs through a new adapter. Original proofs
remain immutable; this exact selection reruns the decisive safe-gate cases and the
new relay-boundary cases named above. Not individually established: helper-level
PS2/heredoc/macros/paste variations, all optional relay faults, startup-report loss,
network-cancellation/recovery permutations or full server process escape accounting.
Existing raw/local evidence cannot be relabeled as those new-path cases.

Run only the owned project after explicit fixture reservation:

```bash
export FILEXPLORER_H1_IMAGE=local/filexplorer-h1:5ebcdb295b67cb0e
terminal/tools/ssh-helper-h1/run-fixture.sh \
  :terminal:testDebugUnitTest --tests '*HelperProofTest'
```

The override selects only the ssh image/config/entrypoint. Standard raw/SFTP/nopty
configuration and the other three services retain the original behavior. The script
prechecks ports/project, never initializes/regenerates private state, and finally
stops the owned project BEFORE reset, verifies all four original hashes AND exact
regular-file sets, removes its network and checks four listeners absent. Private
trust/auth stays ignored0700/0600; no secrets are logged or bundled. Fixture source/
base config/tag are not overwritten. Explicit cleanup checks original PID/start
identities/session membership and waits for actual absence including reap; uncertain
survivors refuse cleanup rather than claiming production close. Parent notified of
port handback. No broad app/package/lint/full suite or device run.

## Required next gates

H2 remains coordinated work: ACTUAL prepared issuer/current account revision/route
membership; cooperative witness on each actual SFTP client; namespace policy
validation without strengthening SFTP content/durable identity or dropping read
tokens. No witness => PATH_UNMAPPED. No SftpIo/Connections/core/route change here.

Mode A needs exact authenticated outer-shell/control pairing. Mode B still needs a
separate explicit adoption decision; this proof does not alter the normative standard
PTY/shell checklist. Production owner/Engine/driver/core/app integration follows only
those decisions and actual issuer capabilities. No production default changed.

Private journal here is a prototype, not durable app admission/recovery. Tombstones
are bounded/non-compacting; no general close/rejoin/saga, service ownership or server
custodian exists. Remote loss may HUP/strand work; no survival, rollback or remote
process-tree death claim. No closed-channel query, PID/channel resurrection, command
replay, automatic remote install or unrelated shell fallback. Android/runtime/full
application acceptance and production source-offer/packaging gates remain explicit.
