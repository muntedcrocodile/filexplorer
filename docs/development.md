# Development notes

The integrated libraries do not complete FileXplorer v1. The functionality and
specification remain authoritative; ADR-0007 records the user's packaged-zsh
selection. The native Wrap activity now uses the retained local/SAF workspace,
jobs, settings, the retained native editor/viewer, local same-shell terminal and explicit access flows. See the
[application integration map](research/application-integration.md) for remaining flows.

## Build

Use Bash and JDK 17. Install Android SDK `platforms;android-37.0` and
`build-tools;36.0.0`; accept the SDK licenses locally. Supply your SDK through
`ANDROID_HOME` or ignored `local.properties`. No SDK path is committed.

```bash
export ANDROID_HOME=/path/to/android-sdk
./gradlew :app:assembleDebug :core:test --console=plain
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`; JVM results are in
`core/build/reports/tests/test/index.html`. Debug signing is for development only.
Release signing and a stable private signing identity remain external to Git and are
not configured in this slice. No Google Play dependencies are present. The packaged
remote library contributes INTERNET permission and requires explicit profiles/trust
before backend use; the Activity does not construct those backends or
initiate connections. WebDAV's OkHttp AndroidX Startup initializer remains in the
app manifest; source audit identifies context setup rather than HTTP requests.
Android runtime behavior is not established by that source/build check.

The app packages `:connections` but does not yet compose its service into the UI.
Open its store under `Context.noBackupFilesDir` on a worker thread; never pass a
user-content directory. App backup remains disabled, with explicit exclusions for
all credential/device-protected domains in both cloud backup and device transfer,
plus `fullBackupContent=false`. The separate transfer rules matter because some
manufacturers do not apply `allowBackup=false` to device transfer
([Android backup guidance](https://developer.android.com/identity/data/autobackup)).
No portable credential backup, key migration or actual backup/restore execution
is established. See [connection custody and recovery limits](../connections/README.md).

`:workspace` is composed by the requested Application runtime. Retain its controller
outside screen lifetimes, use its explicit scan handles/cancellation and await
shutdown before replacing the store owner. It does not own the injected job engine
or terminal sessions. Android composition injects the Application-lifetime same-shell
driver; explicit local enable resolves actual issuer capabilities. Unsupported contexts
retain their original shell custody. Restoring a workspace triggers no listings, jobs or command replay.
See [workspace integration and limits](../workspace/README.md).

The app also packages `:archives`. Its private staging/materialization/creation
services use an explicit application cache/admission owner and caller consent; the
archive screen is still missing. Prepared file/tree outputs may be explicitly submitted
through the real durable Copy facade, with retained ownership through unknown outcomes. The app merges both
`.md` and `.txt` META-INF license/notice resources while retaining the existing
service-discovery exclusion. Preserve all 12 archive-notices assets, the unique
`META-INF/filexplorer-codec-modifications.txt` and four Apache NOTICE bodies.
`:archive-codecs` now source-builds the distinct strict Commons Compress fork;
the original Maven implementation must be absent from application runtime graphs.
Common encoded/hidden 7z headers use mandatory constructor/payload budgets for
COPY/LZMA/LZMA2/AES. Other methods/graphs and durable multi-step extraction remain
unfinished. The old reflection guard is diagnostic, not a fallback security path.
See [archive limits](../archives/README.md) and [fork provenance](../archive-codecs/MODIFICATIONS.md).

`FileXplorerApplication` now constructs a requested-only runtime owner and access
port. Explicit opening composes the shared local/SAF facade, real SQLite jobs,
workspace/editor/search, private archive retention and Connections under noBackup
roots. No store, listing, grant, command or connection opens at Application
construction. Uncertain archive submissions retain their private inputs; failed
shutdown or persistence keeps ownership failed rather than permitting replacement.
See [the application lifetime contract](../app/README.md). The all-files permission
is now declared for the explicit UI settings flow; declaration is not a grant.
The native Activity uses that requested runtime, including the retained terminal facade
across file-runtime reopen. Remote routing and platform continuation remain integration work.

`:terminal` now depends on the source-built `:shell-runtime`. The app extracts its
compressed native libraries through the installer and preserves the selected shell
executable's symbols. Execute only the immutable `nativeLibraryDir` executable;
never copy an executable into writable app storage. The selected seven-module zsh
includes audited basic completion without optional upstream Functions or compinit.
Its private owner journal is under noBackupFilesDir. The bridge is same-shell only;
the driver and Activity now bind actual local leases/engines with the exact14-key strip.
The separately authored standard-name terminal data is verified and deployed as private
DATA ONLY for external programs; no executable is copied there. Neither source packaging
nor host PTY/curses evidence proves Android execution. See [bridge limits](research/terminal-production-bridge.md) and
[completion selection](research/zsh-completion-selection.md),
[authored terminal data](../terminal/TERM-IMPLEMENTATION.md) and the
[combined editor/package milestone](research/editor-terminfo-parent.json).

During implementation, use the narrowest useful compile check and targeted tests
for changed code. The maintainer owns broad integration/final validation at
meaningful milestones; workers should reuse relevant evidence rather than repeat
those builds. Evidence applies only to the same relevant revision, task set and
environment. Join equivalent in-flight checks, allow already-running checks to
finish, and retain required final full validation and coverage.

The verified build-host toolchain paths are (require the root's `READY` marker):

```bash
export JAVA_HOME=/opt/toolchains/filexplorer-20261108/java-17-openjdk-amd64
export ANDROID_HOME=/opt/toolchains/filexplorer-20261108/android-sdk
export GRADLE_USER_HOME=/opt/toolchains/filexplorer-20261108/gradle-user-home
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew :app:assembleDebug :core:test --console=plain
```

The SDK manager is `$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager`, not on PATH.
Device-host implementation execution remains stopped; its tree is rollback only.
Phone/ADB testing is gated on the fully integrated app, as authorized in
[the implementation acceptance gate](implementation.md#real-android-acceptance-gate).
Instrumentation APK compilation is permitted
and does not establish Android runtime or GrapheneOS acceptance.

## Toolchain selection and pinning

The app disables automatic SMBJ NIO filesystem-provider discovery; SMB connections
must use the profile adapter. Its packaging removes the broad default service merge
and explicitly retains the reviewed coroutine/crypto merge entries before excluding
`META-INF/services/java.nio.file.spi.FileSystemProvider`. Merge rules precede
exclusions ([AOSP packaging rules](https://android.googlesource.com/platform/tools/base/+/studio-master-dev/build-system/gradle-core/src/main/java/com/android/build/gradle/internal/dsl/PackagingOptions.java)).
New service-provider dependencies need packaging review. This removes registration,
not library classes or required notices, and does not establish Android/R8 execution.

- Gradle **9.5.1**, official wrapper with distribution SHA-256 verification.
- Android Gradle Plugin **9.2.1**, using built-in Kotlin for the Android module.
- Kotlin/JVM compiler and standard library **2.4.21**, Java/JVM target **17**.
- Compile/target SDK **37**, Build Tools **36.0.0**, minimum SDK **35** (Android 15).
- Initial native ABI filter **arm64-v8a**. The foundation APK alone has architecture-independent Kotlin bytecode. The
  separate terminal slice now adds ARM64 JNI; application integration must include
  that library and validate the resulting APK/device behavior. The app ABI filter
  alone does not prove ARM64 PTY/JNI behavior.
- JUnit **4.13.2** for host JVM behavior tests.

The selected stable versions form a compatible intersection with the installed JDK
and Gradle, rather than assuming installed tools are compatible. Official references:
[AGP 9.2 compatibility and patch notes](https://developer.android.com/build/releases/agp-9-2-0-release-notes),
[Kotlin's Gradle/AGP matrix](https://kotlinlang.org/docs/gradle-configure-project.html),
[Gradle Java compatibility](https://docs.gradle.org/current/userguide/compatibility.html),
and [Android built-in Kotlin](https://developer.android.com/build/migrate-to-built-in-kotlin).
AGP 9.2 supports API 37, requires Gradle 9.4.1+ and JDK 17; Kotlin 2.4.21's
matrix includes this AGP and Gradle pair. The root JVM plugin declaration also
selects the shared Kotlin compiler used by AGP; generated locks record 2.4.21.

Direct versions live in `gradle/libs.versions.toml`; SDK versions are explicit in
`app/build.gradle.kts`. Dependency locks pin resolved buildscript/compiler and
application/test configurations. After deliberate dependency changes, regenerate
with `./gradlew :app:assembleDebug :core:test --write-locks`, review and commit the
lock changes. Additional slices introducing release/test configurations should
resolve and lock those configurations too. SDK packages themselves are local tooling.
Gradle 9 rejects combining dependency locking with `failOnDynamicVersions`.

## Contracts for subsequent workers

All core source is under `core/src/main/kotlin/dev/muntedcrocodile/filexplorer/core/`.
Storage and terminal implementations are described in their slice sections below;
the foundation Activity still does not connect them to a working explorer.

- **`FileWorkspace.kt`** is the ONE application-facing storage/operations facade.
  Implement/adapt local, SAF, SFTP, SMB and WebDAV behind it and run future shared
  fixture contracts through it. Ordered suspend callbacks stream listings/jobs with
  backpressure; partial enumeration is distinct from successful empty enumeration.
  Readers are bounded, closeable streams. Implementations must move blocking IO off
  the UI thread and propagate cancellation. No coroutine runtime dependency is imposed.
- **`Location.kt` / `Metadata.kt`** preserve endpoint/account IDs, SMB share identity,
  absolute navigation spelling, opaque exact SAF URIs and archive container/member
  identity. Never normalize a display string back into an operation handle. Backend
  parent discovery enforces grant/server/archive boundaries. Metadata retains raw
  reported/synthetic/unknown provenance, numeric IDs and explicit block units.
  Synthetic modes do not grant chmod. Capabilities are location/access scoped.
- **`Jobs.kt`** supplies requests, explicit permanent-delete consent, conflict decisions,
  item/job states and durable checkpoint/phase evidence. Executors must validate raw
  names by backend rules, never silently replace, preserve links as links, report
  metadata losses and retain partial outcomes. Cross-backend moves require destination
  read-back SHA-256 plus revalidated source identity before deletion. Size/mtime alone
  is insufficient. Checkpoints are facts to revalidate, not authority to resume/delete.
  Persistence, conflict token generation, journaling order and recovery are not implemented.
- **`Navigation.kt`** supplies tab/shared-location/history/selection state and a pure
  navigation reducer. Pending navigation does not move either view or clear selection.
  Failures and stale/mismatched acknowledgements cannot commit. Same-context shell
  reports require session identity and monotonic sequencing; SSH reports require explicit
  validated mapping when the shell path changes. Cross-context coordination waits for
  the old shell boundary before attaching a mapped destination or disabling Terminal.
  `terminalProbed` rejects a shell mapped to another directory. Integrations must serialize
  acknowledgements/cancellation/session handoff; the reducer is not shell authentication.
- **`Terminal.kt`** separates real PTY transport/session ownership from native emulator
  interop. `TerminalSessions` probes genuine availability; `TerminalEmulator` consumes
  raw output and encodes direct logical input for current terminal modes. Composition
  is overlay-only until commit. Advertise only supported TERM behavior. Session events
  carry correlated safe-boundary/cwd reports; request methods queue integration work,
  never command strings on stdin. Ordinary user input remains independent while pending.
  The reference extra-key rows and next-key Ctrl/Alt latches are defined here. Native
  View focus/IME retention, echo handling, real PTY signals/resize, VT behavior and real
  OS/SSH acceptance remain to implement and prove; these interfaces are not that proof.
- **`ViewSettings.kt`** supplies raw-value sorting, parent rows, hidden-entry defaults,
  grouping, size/time formatting, global/override resolution and preset snapshots.
  Unknown values sort last in either direction. Resolved principal names sort before
  unresolved numeric IDs; numeric-only IDs and inode/device values sort numerically.
  Bytes below the first decimal/binary unit remain exact; scaled units round to two
  significant figures. Properties should keep the raw byte count.

`StrftimeFormat.parse` is the only construction path (including private copy visibility).
Supported directives are `%% %d %e %m %Y %y %H %I %M %S %p %a %A %b %B %j %u %w %z %Z %F %T %R`.
Names use English; the caller supplies the actual local zone or selects UTC. Flags,
modifiers, unsupported codes, empty formats and a trailing `%` fail visibly and retain
the prior settings. The same formatter produces preview and actual timestamps. The
requested generator link is exposed; generator output must still pass this validator.
Persistence of settings/presets and safe display escaping of unusual names remain UI work.

## Boundaries and validation

The host is a platform `Activity`/`TextView`, without new visual design. Subsequent UI work
must integrate the approved B Wrap and normative direct-terminal corrections; do not
port the prototype's simulated command form or fixtures as production behavior.

Host JVM tests exercise observable navigation, listing/formatting, settings and modifier
behavior. They do not substitute for backend fixture contracts, recovery tests, Android
UI tests, real PTY tests, or device validation. Remaining slices include all storage and
protocol IO, permissions/grants, durable state/jobs, archive/editor/search/cache/open/share,
real terminal/emulator integration, selected Wrap UI, accessibility/performance testing,
and private signed delivery. No claim of production readiness or all 74 stories is made.

## Local/SAF backend slice

The `:storage` Android library now supplies `BackendFileWorkspace`, the internal
`StorageBackend`/`BackendRegistry` worker SPI, real local/document IO and
`StorageAccess` grant helpers. This supersedes the foundation-only statement above
that there are no production IO implementations; the Activity still has none wired
in. Core model sources and the normative specification are unchanged.

See [storage backend integration and limitations](storage-backends.md) for the exact
SPI, durable-job injection, staging/recovery obligations and validation commands.
In particular, generic SAF publish/rename/delete are refused even under `CHECKED`,
and local symlink-directory browsing is not implemented. Do not treat this slice as
completion of file jobs or provider operations. The library pins coroutines 1.10.2;
its Gradle dependency locks include host tests and instrumentation compilation.
Device/GrapheneOS acceptance remains the parent's separate responsibility.
## Local terminal engine slice

The standalone `:terminal` Android library now supplies the local PTY, retained
emulator/session owner and native View adapter. It is not connected to the
foundation Activity. See [terminal integration and validation](../terminal/README.md)
and [pinned component provenance](../terminal/THIRD_PARTY.md). In particular,
authenticated shell cwd/safe-boundary synchronization remains **unmet v1
acceptance**; this library must not be presented as completing shared navigation.
The application still needs the approved workspace/extra-key strip integration,
SSH transport and actual Android acceptance.

On build-host after the checkpoint migration, use:

```bash
export JAVA_HOME=/opt/toolchains/filexplorer-20261108/java-17-openjdk-amd64
export ANDROID_HOME=/opt/toolchains/filexplorer-20261108/android-sdk
export GRADLE_USER_HOME=/opt/toolchains/filexplorer-20261108/gradle-user-home
export PATH="$JAVA_HOME/bin:$PATH"
```

Wait for the toolchain root's `READY` marker before builds. The terminal library
pins NDK 29.0.14206865 and CMake 3.22.1 and packages only ARM64 JNI. Its native
linker options request 16-KiB alignment; verify final application APK packaging
separately. No source-server execution or phone/ADB operation is needed for the
host harness, JVM tests, lint or instrumentation APK compilation.

## Durable jobs slice

The `:jobs` library implements the storage `JobControlPort` for persisted create,
checksum and regular-file copy/move work. It is not wired into the Activity.
See [jobs integration, guarantees and remaining gaps](../jobs/README.md). Its host
reconstruction tests reopen a real file journal; Android SQLite/local filesystem
instrumentation is compiled separately and remains unexecuted. The scoped storage
receipt extension separates acknowledged data/namespace sync from `CHECKED` race
policy; move source deletion requires that acknowledgement as well as final
SHA-256 read-back and source/destination revalidation. Other job types, full
provider/SFTP mutations and Android execution remain unfinished normative scope.
