# Packaged local terminal owner

`:terminal` now uses the source-built native7 zsh executable from `:shell-runtime`
under ADR0007. The executable is launched directly from the installer's
`nativeLibraryDir`; no writable-home executable, system-shell fallback, command
injection or automatic replay is supplied. This is a compilable production bridge,
not full v1 acceptance. App/Workspace consumer integration is coordinated separately.

## Application lifetime and integration

Keep `LocalTerminalSessions.get(applicationContext)` for the Application lifetime,
independent of file-runtime configuration reopen/shutdown. Construction does no
filesystem IO. `inspectRecovery()`/`openLease()` perform worker-thread journal IO.
The private journal is `noBackupFilesDir/terminal-owner` (0700 directory/0600 files,
exclusive separate lock); it accepts no user Location/root. Missing, corrupt,
interrupted or uncertain initialized state is refused, never reset. Historical
metadata does not reconstruct PID, channel, capability or command execution.

Open `openLease(binding,size)`, get `session(lease)` and its retained `engine(id)`.
For initial attachment, await `initialAttachment(tab,lease,exactLocation)` then call
`TerminalNavigationIngress(actualOwner,actualOwner).attached(tab,token)`. Only an
actual registered issuer/tab/lease/current READY mapping may attach; absent/starting
only, no pending/replacement, active/attached owner, BUSY rather than SAFE. Public
facts and caller-created/foreign marker objects grant no authority. Persistent tab
claims deliberately refuse implicit replacement; explicit recovery/replacement is
not implemented yet.

The owner authenticates the shell PID/UID and native7 framing/session/contiguous
sequence, bounds ingress/handles/outcomes/input, and validates complete successful
receipt kind/payload/from/to/generation/epoch/mapping against its immutable request
ledger. Exclusive authenticated launcher writing and nonreused IDs are trust
assumptions, not cryptographic payload attestation or isolation from hostile code
sourced into the parent shell/same UID. Child fork/exec closes the reserved channel.
CWD is a last ordered observation, never SAFE or instantaneous kernel/UI equality.
Unknown mappings and historical receipts cannot authorize current navigation.

For same-shell CD use `latest(lease)`, `nextNativeId(lease)`, typed `enqueue`, then
observe/resolve `DirectoryStatus`. Sent/Queued are pending. Final carries an issuer
receipt token; resolve with the actual authority. `directoryCommit(tab,operation)`
creates a currently applicable token for `TerminalNavigationIngress.confirmed`.
Do not manufacture Live, DirectoryConfirmed or SafeBoundaryAcknowledged facts.
The old unscoped reducer confirmation paths cannot commit. Native quiet CD waits
for the native safe phase while builtin read/raw foreground input remains live,
preserving shell variables/functions/jobs. Epoch changes from ordinary input do
not invalidate queued CD; actual mapping/owner changes do. Return code is not errno.

Admission is journalled before send, final before delivery/consume, acknowledged
consume before retire. Final tombstones retain delivered knowledge; no pending or
UNKNOWN eviction. Loss retains unknown effect, never replay/rollback/query through
a closed socket. The journal is bounded metadata, no raw input/transcripts. It does
not yet implement a process-death recovery/replacement UI or service custody.

Every key/IME/paste/extra-key/emulator-response writer registers intent before
encoding, queues bounded FIFO tickets pinned to the original session/PTY, and
writes off Main. Retain changes labels, not ticket destination. Partial/error writes
are UNKNOWN and never retried; future ordinary input stays live. The retained engine
is the sole raw-output consumer; View detach removes only screen subscriptions.

`release(lease)`/legacy `release(id)` release a reference and return/retain Held;
they do not terminate or dispose PTYs. `shutdownDisposition()` is an explicit
Application-owner request, never file-runtime shutdown: it refuses replacement and
returns Held while contexts/uncertain or historical work remain. Parent exit,
control EOF and PTY HUP do not prove escaped descendants absent. General
member-aware close/user-confirmed termination/reap and recovery transitions remain
unimplemented. Android-test-only exited fixture cleanup is not production close.

## Packaging handoff

`:terminal` transitively depends on `:shell-runtime`, which fetches/verifies original
zsh5.9.2/ncurses6.6, applies immutable native1/2/4/5/6/7 patches, and builds ARM64 API35
with NDK29. Generated JNI executable is `libfilexplorer_zsh.so`; assets namespace is
`filexplorer-shell` with selected source, notices, inventories and data exclusions.
Parent must add app manifest `android:extractNativeLibs="true"` and Gradle
`packaging.jniLibs.useLegacyPackaging = true` plus
`keepDebugSymbols += "**/libfilexplorer_zsh.so"`. Verify final app APK independently.
Installed-path/package UID/digest checks are production checks; the host fixture
constructor is an explicitly trusted test seam, not installed-path proof.

The production completion variant adds audited `zsh/compctl` and `zsh/complete`
to the original five modules. Basic filename, quoted-space/Unicode, PATH-command
and builtin completion plus default interactive history are host-tested under
`-d -f -i`; no optional Functions, compinit, command-specific completion suite or
database is shipped. Original five-module proofs/artifacts remain immutable.
TERM is the one authored Apache2 `filexplorer-candidate` entry, not full xterm/TUI/
SSH compatibility. All65 historical entries remain excluded and uncleared.
See `THIRD_PARTY.md`, packaged notices and source obligations.

## Unfinished integration and acceptance

Low-level RETAIN/ATTACH/DETACH/REJOIN are typed, but **cross-context navigation is
unsupported**. The next coordinator must distinguish original admitted source from
current held source owner/generation, authorize retained-tab CWD/input after RETAIN,
and preserve pending original-source correlation through receipts. Updating only
Live.owner breaks that correlation. Native4/5 signal/input-between-receipts proofs
must drive this dependent core/coordinator seam. No second CHECK/CAS solves it.
Target attach/rejoin saga, durable reference routing, explicit recovery/close,
SSH engine/helper admission/mapping and app constructor/UI wiring remain gates.
SFTP availability is not SSH terminal proof. No automatic remote installation.

## Validation

Use the documented JDK17/SDK37/NDK29 toolchain. Build host JNI with
`python3 terminal/tools/production_host.py --shell <verified-native7-host>` then:

```bash
./gradlew :core:test :workspace:compileDebugKotlin :terminal:testDebugUnitTest \
  :terminal:assembleDebug :terminal:assembleDebugAndroidTest :terminal:lintDebug \
  -PterminalHostOwner=true --console=plain
python3 terminal/tools/verify_runtime_artifacts.py
```

Host tests use real PTY/control events, journal reconstruction/corruption/capacity,
issuer/bootstrap authority, same-shell state preservation, live read+pending CD,
multiple sessions both context1, pre-retain input tickets, async encoding FIFO,
all four ownership operations/cancel and control-loss UNKNOWN with raw input live.
They do not prove Android execution. Instrumented View tests retain composing
selection/deletion/Unicode and input-buffer rejection/modifier retry; real PTY tests
assert installed executable and native7 behavior. Instrumentation is compiled/D8
only. No phone/ADB/emulator or target execution is authorized here. Final app,
GrapheneOS, IME/rotation/accessibility, TUI compatibility, recovery/close and signed
release acceptance remain required.

## Workspace same-shell follow-on

`resumeAttachment(tab,lease,expected)` reissues a bootstrap token only for the exact
surviving issuer claim/lease/tab/current mapping and original active/attached owner,
without pending/UNKNOWN/input-unknown state. Old bootstrap tokens are invalidated;
changed owner/generation requires explicit recovery. No new claim/PID restoration.
Workspace's optional SameShellWorkspaceDriver now supplies actual local navigation;
see workspace/README.md for the five-callback Application singleton constructor.
App/Workspace composition remains parent-owned; no cross-context saga was added.

CD now captures prior input generation at durable admission and dispatches only after
all prior unencoded/queued/in-flight intents settle. InputActor serialization covers
actual syscall completion rather than empty ticket maps. Prior UNKNOWN input refuses
CD; later ordinary input remains independent. No actor/gate is held while waiting.
Local pre-send cancel records explicit LOCAL_CANCELLED_BEFORE_SEND refusal/no native
receipt or ACK, so cancel cannot be sent ahead of unsent REQUEST. Control loss stays
UNKNOWN/no replay. RETAIN remains independent of this directory-only barrier.

## External terminal data variant

The current shell-runtime target uses the reviewed original `xterm-256color` data
and verified private DATA-only TERMINFO deployment. See [implementation and exact
limits](TERM-IMPLEMENTATION.md). Old minimal candidate/completion proof outputs remain
unchanged; their TERM compatibility limitations do not describe the new local data
selection. New host fixture runs require `--variant interop` and
`-PterminalHostVariant=interop`; old fixture commands reproduce old snapshots only.
