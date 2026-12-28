# Terminal

Interactive terminal for FileXplorer: a real PTY running the packaged fish,
in Android or in a small Linux (`:shell-runtime`), the vendored Termux emulator/renderer (see `THIRD_PARTY.md`), and
Android views. Typing goes straight to the program; there is no command field.

## Layers

| Piece | Where | Notes |
|---|---|---|
| `Pty` + `src/main/cpp/pty.c` | `:terminal` | A per-tab child subreaper starts the shell as a session leader with a controlling PTY. It enumerates inherited fds in `/proc/self/fd`. Only stdio and optional fds 3/4 reach the program. A close-on-exec socket gates shell creation and reports setup failures including `chdir` and `execve`. |
| `TerminalTransport` | `:terminal` | Transport-agnostic byte stream (`start/write/resize/close`), used by local and SSH terminals. |
| `SshShellTransport` | `:app` | A start folder or tmux session requires a Unix account shell that passes single-quoted arguments literally (including sh, fish and csh) and a POSIX `/bin/sh` with `printf %b`. Paths cross the login shell as octal bytes. Failure to enter the folder stops startup. SSH folders are unsynchronised. Closing the tab disconnects the client. A tmux request already sent may leave a persistent session. |
| `LocalPtyTransport` | `:terminal` | A worker waits up to 5 s for an exec attempt without a reported error. EOF can also mean death during exec. Close wakes I/O, discards queued input and closes the master after I/O stops, independently of reaping. Cancellation or app pipe loss triggers HUP, then KILL after 500 ms for surviving children, including adopted jobs in other groups. |
| `TerminalSession` | `:terminal` | Emulator + scrollback. Output is fed into the emulator **on the main thread** (bounded queue with back-pressure, 12 ms slices); rendering and key encoding read emulator state on the same thread, so no locking. Re-attachable to a new transport (restart preserves normal scrollback and starts a fresh emulator). Programs may write the clipboard (OSC 52) but never read it. If the emulator throws on some output, the session starts a new one with the old scrollback, prints a notice and logs only the exception class and code location. The program keeps running. |
| `TerminalView` | `:terminal` | Renderer, pinch-zoom font (persisted), drag/fling/wheel scrollback (wheel/arrow events for full-screen programs), long-press selection + floating Copy/Paste/Select all, Ctrl+Shift+C/V, Shift+Insert. IME: committed text is sent and the editor emptied (never duplicated); uncommitted composition stays hidden and is cancelled on focus loss, detach or a new binding. Hardware keys via Termux `KeyHandler` (Ctrl, left Alt = Meta, right Alt = AltGr, dead keys). |
| `ScreenText`, `OutputAnnouncer` | `:terminal` | Screen readers: the view's node carries the visible text with wrapped lines joined and concealed text left blank, reading by character, word and line, transcript scrolling (full-screen programs are scrolled with the extra keys), and Show keyboard, Paste and Copy visible text actions. While touch exploration is on, new lines on the normal screen are announced at most once a second and 300 characters at a time. Output that arrives while another window has focus, such as the notification shade, is announced when focus returns. After a key or a paste, a change to the command line is announced too: a recalled or completed command, or deleted text. Plain typing is announced once, when the line is finished. Not announced: lines that a program rewrites, lists drawn below the cursor, cursor movement and full-screen programs. Everything is read from the emulator's screen, so input without echo is never spoken; only the number of typed characters is kept, to recognise their echo. |
| `ExtraKeysView`, `ModifierLatch` | `:terminal` | Two rows: `ESC / - HOME ↑ END PGUP` / `TAB CTRL ALT ← ↓ → PGDN`. Non-focusable keys (focus and IME stay on the terminal). CTRL/ALT: tap = next key, long press = lock. Arrows/pages repeat. Encoded for the current cursor/keypad mode. Labels stay on one line and shrink to fit at large font sizes. |
| `ShellProtocol`, `FishIntegration`, `assets/filexplorer-terminal/filexplorer.fish` | `:terminal` | Directory sync, below. |
| `ShellSession`, `TerminalRegistry`, `TerminalService`, `TerminalPane` | `:app`, package `dev.muntedcrocodile.filexplorer.terminal` | Process-level session ownership, foreground service, Compose entry point. |

## SSH sessions

The app's [SSH transport](../app/src/main/kotlin/dev/muntedcrocodile/filexplorer/remote/SshShellTransport.kt)
requests a remote PTY and starts a shell or a single startup command for a
directory or tmux session. Subsequent directory changes are independent.
The synchronized [ADR-0010 helper](../docs/adr/0010-use-an-explicit-ssh-helper-with-a-real-inner-pty.md)
with an inner PTY remains outstanding.

## Local directory synchronisation

Directory changes never inject keystrokes.

### fish

fish gets its folder through a private channel ([ADR-0029](../docs/adr/0029-package-fish-atuin-and-a-small-linux.md)).
The app writes a request into a private file and sends SIGURG to the shell. fish handles the signal
between two keys, never within one. `filexplorer.fish` reads the newest request and applies it only
if the prompt is idle, the line is empty and no key sequence is half typed. The patch
`fish-4.10.0-input-idle.patch` adds that test to `commandline`. Reports go over fd 4 in the format below.

After a change of the width fish goes up by the rows that it drew before and draws its prompt and
command line again. The emulator therefore does not wrap these rows anew: each stays one row, cut at
the new width, until fish has drawn them. fish marks its prompt and the start of a command with OSC 133.
Shells without these marks are wrapped like all other text.

In Linux the shell sees other paths. `LinuxPaths` translates them in both directions, and a folder
that Linux cannot see is refused.

```bash
python3 shell-runtime/tools/build_fish.py --host /tmp/fish
python3 terminal/tools/fish_sync_host_test.py --fish /tmp/fish/fish --atuin /tmp/fish/atuin
python3 shell-runtime/tools/build_linux.py --host /tmp/linux
python3 terminal/tools/fish_sync_host_test.py --fish /tmp/fish/fish --atuin /tmp/fish/atuin --linux /tmp/linux
python3 terminal/tools/linux_stop_host_test.py /tmp/linux
python3 terminal/tools/restore_programs_host_test.py --linux /tmp/linux
```

### Protocol and input

Reports use NUL-framed records (`ShellProtocol`).

* Our patch of fish keeps fd 3 and 4 from the programs started in the shell. EOF or an unsupported version disables sync. Shell startup and sync readiness are separate.
* The shell reports `cwd <path>`, plus `idle` and `busy` around commands. While another program or
  shell runs in it, also after `exec`, the app sees `busy` and leaves the folder alone.
* The input queue holds up to 256 KiB and 2,048 entries. A bracketed paste is one input entry. A strip key,
  hardware Enter or editor action and the IME word it finishes share one
  entry. Ctrl/Alt apply only to the key, never to that word. A full queue
  rejects the new submission with a visible warning.
* A newer request replaces one that still waits. The answers are `cdok`, `cderr` or `cdskip`
  (replaced, or cancelled by the user's own directory change).

If fish cannot start, the app starts Android's `/system/bin/sh`, or BusyBox's `sh` in Linux, without
sync and without the history search.

On Linux, `PtyHostTest` builds the production JNI bridge with the host C compiler
and runs it in a bounded JVM. `FishIntegrationAssetTest` runs the fish suite if
`FX_HOST_FISH` names the folder that `build_fish.py --host` wrote:

```bash
FX_HOST_FISH=/tmp/fish ./gradlew :terminal:testDebugUnitTest --tests '*FishIntegrationAssetTest'
```

Android policy, job cleanup on force-stop and vendor kernel behaviour require
device checks. User-space deadlines cannot recover an uninterruptible kernel call.

## Shell environment

fish: `HOME=files/home`, `XDG_DATA_DIRS=files/fish/share` with `filexplorer.fish`, which is written
again at each start, and `files/fish/bin` first in `PATH`. Personal settings:
`~/.config/fish/config.fish` and `~/.config/atuin/config.toml`. History: `~/.atuin/data`.

Both shells: `TERM=xterm-256color`, `TERMINFO=files/terminfo` (copied from `filexplorer-shell/terminfo`),
`COLORTERM=truecolor`, `LANG=C.UTF-8`, `TMPDIR`=cache dir, plus the inherited app environment
(`ANDROID_*`, `BOOTCLASSPATH`, …) so toybox/`am`/`pm` work.

The search of atuin on Up and Ctrl-R, and the command `history`, also show what other shells ran
meanwhile. Without atuin, Up and Ctrl-R use the history of fish, like the suggestions while you type: the
one that the shell read at its start.

## Logging

Tag `FXTerminal`; failures only. Terminal content, typed input and the directories visited are never logged.

## Device coverage

A smoke test of a build from 2026-12-20 on an Android phone confirmed the startup of the earlier shell, zsh, and
command execution, with no runaway process observed after exit or force-stop. It
also exposed a duplicate prompt. Later builds still need device checks for
prompt layout, IME and restart behavior, directory sync, and guardian cleanup
under Android procfs and process policies.

The host harness exercises the shell protocol. Use the [v1 testing decisions](../docs/specifications/filexplorer-v1.md#testing-decisions)
and [device testing rules](../AGENTS.md#device-testing) to verify the Android
PTY, keyboard and IME input, job control, resize, session lifetime and navigation
while a foreground program runs. Record SSH results separately. Full application
acceptance remains open.
