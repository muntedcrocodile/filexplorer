# H2 bounded namespace witness — host proof only

This additive implementation follows section8 of
[the reviewed proposal](../../ssh/H2-NAMESPACE-PROPOSAL.md). It changes no production
SFTP/Connections/route/core/app source, dependency, native7 protocol, normative
checklist or raw PTY+shell mode. It issues **no production mapped capability**.
Mode B remains unadopted. The user has separately approved ADR0009's disclosed
regular-file path-resolution risk; that decision grants no H2/helper authority.
The current strict/refusing SFTP ports remain unchanged in this proof.

The exact request137/report213-byte SFTP framing, full0xff mask and fixed policy
are described in the proposal. The helper prefix is `FXW2`, u32 length96 and the
same request payload; response is `FXW2`, u32 length208 and the report body without
SFTP type/request ID. A fresh unchanged H1 HELLO follows on that same channel.
No guessed cwd, prompt/OSC parsing, injected environment/command/initializer or
automatic installation is used. The proxy never executes a requested user command.

`PINNED_EXEC_FORK_INHERITANCE` is explicitly a method contract: root/ns descriptors
held at fork, exact audited unchanged child ELF/fixed argv, cleared environment,
no-new-privs and fd0..2 allowlist (exec-error fd3 is CLOEXEC), direct child/pidfd live
at sample. This is **not independent postexec inspection or binary attestation**.
The installed sftp-server remains byte-identical and retains its dumpability policy.
The helper audit includes wrapper→H1 and H1→native7 zsh. Reports are startup
observations, not proof that future shell commands/admin reconfiguration cannot change
state. A production custodian must invalidate/drain/revalidate the actual lifetime.

The immutable witness slot stores one exact request/report; duplicate wire bytes
return historical sequence1, never a new observation. New/conflicting challenges
refuse. Initial witness after ordinary traffic refuses. A retained historical report
does not authorize a new client or prove a dead child live. Root/ns descriptors are
held through this client lifetime; missing evidence refuses. `sampler-fault-test.c`
injects ENOSYS, missing MNT_ID and NS ioctl EPERM into the identical sampler code;
these are injected syscall-result tests, **not a privileged/chroot kernel test**.

Proxy queues are fixed16×16KiB per direction, a512-byte prefix and one217-byte reply
slot. Ordinary input length is limited to the pinned server's256KiB input maximum,
then streamed without whole-packet allocation. Ordinary/unknown extension bodies,
INIT and VERSION pass unchanged. Child output has no input-size cap: only its u32
packet remaining count is tracked to insert witness replies between packets. stderr
uses the inherited SSH stderr pipe/channel's bounded backpressure, not the control
decoder or an unbounded spool. This differs from the proposal's optional extra userspace
stderr queue; no extra allocation/merging is needed. EOF/partial framing has no resync
or fake file result. Partial writes advance only known unsent bytes of that same stream.

`packet-oracle.py` compares deterministic bytes from two real pinned children,
direct versus proxy, including opaque handles, unknown EXTENDED, fragmented large
WRITE, pipelining and delayed consumption/backpressure. It is **not** a same-child
syscall trace. The source audit separately establishes unchanged forwarding to the
same child. The pinned server clamps READ to261120; its largest tested response is
261129 bytes. No >256KiB server-output coverage is claimed from this selection.

Private Kotlin test sources under `remote/src/test/.../namespaceh2` implement actual
public SessionFactory→Session→Subsystem delegation. Expected first witness requestID1
and immutable payload exist BEFORE SFTPEngine/PacketReader construction. VERSION≤4096
and witness≤512 are checked before body allocation/returning a header to SSHJ;
nested VERSION TLVs, exact type/ID/nonces/policy/method/mask/sequence are validated.
No user operation escapes before issuer admission. The next read waits for admission;
only then is the original stream released to unchanged legacy reading without a generic
file-packet cap. No reflection/forked SSHJ. Failure is sticky; mark/reset/skip cannot
bypass it. Unknown/STATUS-only startup refuses, with no legacy fallback.

The **test-only** issuer bounds8 helpers/8 client records/128 reports, retains closed
records rather than evicting authority and binds the actual guarded engine/subsystem
once. Copied/foreign members/reports refuse. Fixture teardown explicitly invalidates
helper claims before socket-first retirement; it does not implement production
concurrent EOF/custodian monitoring, durable PreparedSshAuthority/route membership,
or recovery. No plaintext input/transcript is persisted by a production path here.

## Reproduction and custody

Use the existing verified cached H1 image only. Build with:

```bash
python3 terminal/tools/ssh-helper-h2/build_fixture.py
```

The builder verifies original H1 index, amd64 manifest, config, each compressed layer,
diffID/rootfs and pre/post local image identity. Local OCI import is from those bytes,
`--pull=false`, no registry fallback. Same signed20250224 snapshot, exact GCC12,
libc-dev, make and patch, and the identical86-package/50-source closure are verified
BEFORE compiling the new wrappers. Nothing host-glibc-linked is inserted. Final
stage derives from exact H1 with no compiler addition. Runtime metadata/source/notices
are extracted into ignored versioned `terminal/build/ssh-helper-h2/runtime-<recipe>`;
earlier H1/native/TERM inputs/artifacts are not rewritten.

The builder prints a recipe-tagged `FILEXPLORER_H2_IMAGE`. Export that exact tag, then:

```bash
FILEXPLORER_H2_TOOLS=1 terminal/tools/ssh-helper-h2/test-fixture.sh \
  --tests '*namespaceh2.StartupGateTest' --tests '*namespaceh2.H2FixtureTest' \
  --tests '*namespaceh2.H2NativeEnvelopeFixtureTest' \
  --tests '*namespaceh2.H2GenerationFixtureTest'
terminal/tools/ssh-helper-h2/test-fixture.sh --foreign \
  --tests '*namespaceh2.H2ForeignFixtureTest'
```

ONLY project `fx-proto-c7fc00511cba` and this worktree's private initialized `.state`.
Runner checks all4 listeners/project empty, starts the additive overlay and explicitly
terminates only its containers/init/children on exit, restores all4 baseline manifests
AND exact file sets through the existing reviewed reset script, checks project/network
and all4 listeners empty. No main/other worker state copied. Generation test replaces
only the ephemeral root-owned H2 policy snapshot, restores generation1 in finally,
and never rewrites the retained old helper report. Foreign phase changes only the
existing sftp-only service overlay; it is a genuine **foreign endpoint/container
negative**, NOT a same-endpoint chroot transition. That chroot case remains unrun:
no extra privileges/mounts were granted. Explicit fixture termination is not general
safe remote close, escaped-work reaping or process-tree-death evidence.

## Source and legal boundary

New C/Python/Kotlin/shell code and policy recipe are authored Apache2 (SPDX headers,
full license bundled). Exact unchanged OpenSSH9.2p1 Debian u5 ELF/source/packaging
checksums and inspected files are in `terminal/ssh/h2-source-audit.json`; exact .dsc,
orig tar+signature, Debian patches and Debian copyright are included in the host image
selected-source/notices. Preserve the upstream per-file BSD/OpenSSH/ISC notices;
this is not blanket whole-image licensing clearance. H1's source/7module/56C/native7/
authored terminfo/licenses remain in the immutable lower layer. The identical compiler
closure and libc/GCC runtime/common-license notices are copied too (libc LGPL,
GCC runtime exception). Only libc is a new wrapper's NEEDED library, GLIBC≤2.36.
Build-tool source identities/checksums come from signed Sources; all50 archives were
not downloaded, so this metadata is not a GPL corresponding-source offer. No proprietary
new dependency or runtime package is added, no new Android runtime artifact is shipped.

## Exact next gates

Actual PreparedConnection/holder/revision membership, every per-operation SFTP client,
helper/channel/namespace policy lifetime, explicit SFTP namespace mapping and owner
durability/close/escaped-work custody remain coordinated production work. Namespace
compatibility never upgrades content/durable object identity or drops an expected read
token. Shared Terminal Available/tab commit is unavailable here. Mode A outer PTY+shell
plus separate control versus mode B subsystem+innerPTY needs its own adoption decision;
this proof does not amend the literal required raw SSH PTY+shell checklist. Android,
SSH app routing, server administration/deployment and same-endpoint root transition
runtime acceptance remain unrun/unimplemented.
