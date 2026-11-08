# Local terminal engine (bounded slice)

This Android library implements a persistent local PTY and retained emulator for
FileXplorer. It is not wired into the foundation Activity and does not complete
issue #1. It runs `/system/bin/sh -i` under the app identity in the exact requested
local directory, never an unrelated fallback. Native code is packaged as an ARM64
JNI library; no executable is downloaded into writable home storage.

## Integration

Add `implementation(project(":terminal"))` in the application module when wiring
the approved workspace. Call suspend `LocalTerminalSessions.get(context)` /
`availability(location)` before enabling Terminal. Nonlocal locations and failed
PTY/chdir/exec probes are unavailable. SSH belongs to a later transport adapter;
SFTP success alone must not enable Terminal.

Open with `open(binding, size, TermuxEmulatorAdapter.TERM)`, retain the returned
session ID per tab, and obtain `engine(id)` on the main thread. Bind that engine
to `FileXplorerTerminalView`. `reattach(id)` retrieves the same live session inside
the same process; it never replays commands. `unbind` and View detach unsubscribe
only. If coroutine cancellation discards a successful open result, the owner
releases/reaps that new session before propagating cancellation. Explicit tab close calls suspend `release(id)`. Do not close on Activity
recreation. No foreground service, process-death resurrection, automatic shell
replacement or transcript/history persistence is supplied here.

The engine owns the single raw-output consumer; do not also call `observeOutput`
on that session. Use main-thread `observeScreen` for screen/state/failure/modifier
updates and remove the subscription on detach. `send`, `hardwareKey`, `extraKey`
and `resize` are main-thread APIs. They encode input using current emulator modes
and queue bounded ordered writes. Input overflow fails visibly through
`lastFailure`; input is never logged or app-echoed. Composition stays ephemeral;
only commit enters the PTY. OSC clipboard requests are ignored.

The app must build the exact `terminalExtraKeyRows` controls, display
`engine.modifiers`, and call `view.extraKey`. Make strip controls non-focusable so
IME/terminal focus stays with the surface. The View supplies Canvas rendering,
scrollback gestures, IME/hardware input, explicit paste and cell-based selection
access. The actual strip, selection handles, accessibility navigation and focus
behavior in the workspace still need app integration and device verification.

`PtyTransport` exposes ordered raw read/write/resize/exit/close for a future SSH
adapter. `TerminalEngine` accepts the core `TerminalSession` seam. Close sends HUP
to foreground/shell process groups, waits a bounded grace period, escalates to
KILL and reaps the direct shell child; this is not arbitrary descendant tracking.

## Safe cwd synchronization: incomplete

`requestDirectory` and `requestSafeBoundary` return UNSUPPORTED without sending
bytes. No DirectoryConfirmed/SafeBoundaryAcknowledged event is fabricated, and
the live boundary remains BUSY. Do not commit an explorer location change as if
this engine acknowledged it. Shell-originated `cd` also has no authenticated cwd
report in this slice. The exact starting directory is passed to native chdir,
but the core binding is not proof of subsequent cwd.

The host harness demonstrates that a builtin `read` and a partially typed line
can both have the shell as the foreground process group. Prompt text, output
silence, OSC 7 and group equality cannot prove an empty editor/input boundary.
Unmodified system mksh has no implemented shell-managed out-of-band request/ack
mechanism here. A separately evaluated and correctly packaged genuine integrated
shell or changes to shell integration are still required to meet the normative
synchronization contract. User input stays live when these requests fail; no cd,
newline or interrupt is injected.

## Validation

Use JDK 17, SDK 37.0, Build Tools 36.0.0, NDK 29.0.14206865 and CMake 3.22.1.

```bash
python3 terminal/tools/pty_acceptance.py
./gradlew :terminal:assembleDebug :terminal:testDebugUnitTest \
  :terminal:assembleDebugAndroidTest :terminal:lintDebug :core:test --console=plain
```

The Python harness compiles the same `pty.c` with host cc and uses genuine host
Bash. It covers controlling terminals, exact unusual cwd, exec/chdir errors,
non-CLOEXEC descriptor isolation, persistent state, immediate raw input,
echo-disabled input, canonical Ctrl-D, foreground Ctrl-Z/fg/Ctrl-C, resize/SIGWINCH,
the unsafe-boundary counterexamples and exit-status reaping. Host Bash is not
proof of Android mksh behavior.

JVM tests cover the retained upstream VT regression suite and adapter Unicode,
composition, mode-aware keys, bracketed paste, alternate screen and query replies.
`RealPtyInstrumentedTest` is a controllable real-system-mksh acceptance source;
`TerminalViewInstrumentedTest` checks View/InputConnection encoding with a byte
recorder (not shell proof). Compile these here; only the parent may run Android
acceptance later on a phone. No phone/ADB/emulator operations are
part of this slice. Full interactive-program, every-key, keyboard/rotation, UI
recreation, accessibility and GrapheneOS behavior are not certified by host tests.

Native link options require 16-KiB segment alignment. Inspect the produced ARM64
ELF LOAD alignment and downstream APK ZIP alignment as part of packaging. The AAR
alone does not prove the application's final native packaging or device behavior.

See `THIRD_PARTY.md` and `src/main/assets/terminal-notices` for provenance/notices.

Checkpoint validation on build-host (2026-11-08): the command above passed
under the Host-tooling JDK17/SDK toolchain, after resolving and locking instrumentation
JUnit/Hamcrest configurations. Terminal JVM tests: 138 passed; core JVM tests:
24 passed. Lint: zero errors, two warnings (unchanged upstream diagnostic default
locale; intentional ARM64-only ChromeOS ABI warning). Instrumentation APK compiled
but was not run. `llvm-readelf -l` reports `0x4000` for every JNI LOAD segment;
`zipalign -c -P 16 -v 4` passes for the generated instrumentation APK. The actual
integrated application APK still needs its own packaging and runtime acceptance.

Follow-on evidence: [system mksh boundary feasibility](../docs/research/mksh-boundary-feasibility.md)
records seven real-host counterexamples/observations, including mksh's limited
parent-environment prompt hook. `tools/mksh_boundary_probe.py` is a negative host
experiment, not a production hook. A packaged integrated shell requires a user
decision and separate correctness/Android proof before changing shell selection.
