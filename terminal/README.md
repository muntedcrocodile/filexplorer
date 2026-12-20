# Terminal

Interactive terminal for FileXplorer: a real PTY running the packaged zsh
(`:shell-runtime`), the vendored Termux emulator/renderer (see `THIRD_PARTY.md`), and
Android views. Typing goes straight to the program; there is no command field.

## Layers

| Piece | Where | Notes |
|---|---|---|
| `Pty` + `src/main/cpp/pty.c` | `:terminal` | `spawn` forks a session leader with the PTY as controlling tty. Optional side channel: fd 3 = app→shell pipe, fd 4 = shell→app pipe. The child closes inherited descriptors in a bounded loop before exec. |
| `TerminalTransport` | `:terminal` | Local PTY and SSH adapters implement the same byte stream (`start/write/resize/close`). |
| `LocalPtyTransport` | `:terminal` | Reader, queued writer and waiter threads. All blocking IO polls a self-pipe so descriptors are only closed after their threads stop. `close()` = SIGHUP, SIGKILL after 3 s. |
| `TerminalSession` | `:terminal` | Emulator + scrollback. Output is fed into the emulator **on the main thread** (bounded queue with back-pressure, 12 ms slices); rendering and key encoding read emulator state on the same thread, so no locking. Re-attachable to a new transport (restart keeps the screen). Programs may write the clipboard (OSC 52) but never read it. |
| `TerminalView` | `:terminal` | Renderer, pinch-zoom font (persisted), drag/fling/wheel scrollback (wheel/arrow events for full-screen programs), long-press selection + floating Copy/Paste/Select all, Ctrl+Shift+C/V, Shift+Insert. IME: committed text is sent and the editor emptied (never duplicated); composition stays local, drawn underlined at the cursor. Hardware keys via Termux `KeyHandler` (Ctrl, left Alt = Meta, right Alt = AltGr, dead keys). |
| `ExtraKeysView`, `ModifierLatch` | `:terminal` | Two rows: `ESC / - HOME ↑ END PGUP` / `TAB CTRL ALT ← ↓ → PGDN`. Non-focusable keys (focus and IME stay on the terminal). CTRL/ALT: tap = next key, long press = lock. Arrows/pages repeat. Encoded for the current cursor/keypad mode. |
| `ShellProtocol`, `ZshIntegration`, `assets/filexplorer-terminal/zshrc` | `:terminal` | Directory sync, below. |
| `ShellSession`, `TerminalRegistry`, `TerminalService`, `TerminalPane` | `:app`, package `dev.muntedcrocodile.filexplorer.terminal` | Process-level session ownership, foreground service, Compose entry point. |

## SSH sessions

The app's [SSH transport](../app/src/main/kotlin/dev/muntedcrocodile/filexplorer/remote/SshShellTransport.kt)
requests a remote PTY and starts a shell or a single startup command for a
directory or tmux session. Subsequent directory changes are independent.
The synchronized [ADR-0010 helper](../docs/adr/0010-use-an-explicit-ssh-helper-with-a-real-inner-pty.md)
with an inner PTY remains outstanding.

## Local directory synchronisation

[ADR-0012](../docs/adr/0012-rebuild-the-application-layer.md) retains packaged
zsh and uses standard hooks in unmodified upstream zsh.

The app never types into the terminal. The zshrc (copied to `$ZDOTDIR/.zshrc` on every
launch) talks over the fd 3/4 pipes using NUL-framed records (`ShellProtocol`):

* It reopens fds 3/4 close-on-exec through `/proc/self/fd` (`sysopen -o cloexec`), so
  commands run from the shell do not inherit them (falls back to the raw fds if not
  permitted).
* `chpwd`/`precmd` report `cwd <path>`; `ready 1` at startup; `idle`/`busy` around commands.
* `zle -F -w` handles `cd <id> <path>` only while ZLE is active, and applies it with
  `builtin cd` only at the primary prompt (`$CONTEXT == start`) with an empty command
  line; otherwise it stays queued (re-checked in `zle-line-init`/`zle-line-pre-redraw`).
  Results: `cdok`, `cderr` (missing/notdir/denied/failed), `cdskip` (superseded by a newer
  request or by the user's own `cd`). All waiting records are drained first, so only the
  newest request runs.

Host proof (the Android binary cannot run on the build host):

```bash
# build a host zsh 5.9.2 with the same static module list as shell-runtime, then:
python3 terminal/tools/zsh_sync_host_test.py --zsh /path/to/host/zsh
FX_HOST_ZSH=/path/to/host/zsh ./gradlew :terminal:testDebugUnitTest   # adds `zsh -n`
```

It runs the shipped zshrc on a real PTY with the same pipe layout and checks: startup
report without errors, odd path bytes (tabs, newlines, quotes, `$()`), missing/not-dir
errors, a foreground `cat` keeps receiving input while a request waits (and nothing is
injected), `read -s` hidden input is not echoed while a request waits, half-typed lines
defer the request, supersession, the user's own `cd` dropping a stale request, no fd
3/4 leakage into commands with tty stdio, job control, basic completion, and a closed
request pipe.

## Shell environment

`HOME=files/home`, `ZDOTDIR=files/zsh`, `TERM=xterm-256color`, `TERMINFO=files/terminfo`
(copied from `filexplorer-shell/terminfo`), `COLORTERM=truecolor`, `SHELL`=packaged
executable, `PATH=/system/bin:/system/xbin`, `LANG=C.UTF-8`, `TMPDIR`=cache dir, plus the
inherited app environment (`ANDROID_*`, `BOOTCLASSPATH`, …) so toybox/`am`/`pm` work.
argv `-zsh -i` (login, interactive). History: in memory only (`HISTSIZE=5000`, no
`HISTFILE`); persistence is opt-in future work (`_fx_history_setup` hook). Completion:
builtin compctl defaults, no `compinit`. Personal settings: `$HOME/.zshrc`.

## Logging

Tag `FXTerminal`; failures only. Terminal content, typed input and the directories visited are never logged.

## Device acceptance

The host harness exercises the shell protocol. Use the [v1 testing decisions](../docs/specifications/filexplorer-v1.md#testing-decisions)
and [device testing rules](../AGENTS.md) to verify the Android
PTY, keyboard and IME input, job control, resize, session lifetime and navigation
while a foreground program runs. Record SSH results separately. Full application
acceptance remains open.
