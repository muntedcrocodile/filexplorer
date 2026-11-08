# B Wrap terminal interaction prototype

Open `index.html` as a standalone HTML file. This selected example keeps B Wrap's existing dark/green colours, exact clickable address first, `../` parent row, dense wrapping metadata, full default `%d/%m/%Y - %H:%M:%S` timestamp, and bottom navigation with the Tabs drawer at the far left. Phone/wide review sizes and the existing explorer, jobs/recovery, settings/presets, identity/details, search, editor and delete-confirmation demos remain available. Earlier examples are separate and unchanged.

Tap Terminal in Projects or buildhost, then type directly at the inline prompt. There is no command field or Send button. An invisible textarea receives native typing, IME composition and paste; ordinary characters use native input once. The textarea stays attached during terminal updates and toast expiry.

- Try `help`, `pwd`, `ls`, `ls -al`, `cd src`, `cd ..`, `history`, `clear` or `echo hello`. These are limited fixtures, not a POSIX interpreter.
- Backspace/Delete, arrows, Home/End, Up/Down history, basic Tab completion, Enter and Esc are demonstrated. PageUp/PageDown scroll output.
- The exact seven-column, two-row extra-key strip is `ESC / - HOME ↑ END PGUP`, then `TAB CTRL ALT ← ↓ → PGDN`. Ctrl/Alt latch visibly for the next key; tapping the strip preserves terminal focus. Try Ctrl+C/D/L/Z, Ctrl+A/E/U/K/W, and Alt+B/F (word movement). Other Alt keys show a simulated ESC-prefixed-key receipt.
- Run `cat access.log` (or use the clock control) for the foreground input demo. Typing and Enter continue reaching that demo. Request a parent/path change or navigate in Explorer: both locations stay put until Ctrl+C, EOF, suspension or explicit demo completion acknowledges a simulated boundary. Pending navigation never forces an interruption.

Reports, the archive and SFTP-only fixture show a grey native-disabled Terminal button with `aria-disabled`. Reasons appear in its tooltip, the Tabs drawer and location identity sheet. Switching from Terminal to any unavailable tab shows Explorer instead of a stale terminal.

Everything is an in-memory browser simulation: no host shell, backend service, filesystem or SSH connection runs. It cannot prove production PTY behavior, mode-aware key encoding, termios/password echo, VT compatibility, process signals/job control, resize, or safe shell integration. The native app must implement genuine local/SSH PTY sessions and pass the acceptance criteria in [ADR-0005](../../adr/0005-require-genuine-live-shells.md) and [interactive-terminal research](../../research/interactive-terminal.md). Browser/mobile verification belongs to the review; this implementation pass used static/source checks only.

## Parent browser validation

Checked the rendered prototype at 360 pixels with no horizontal document overflow. Actual browser keyboard/pointer interactions verified inline typing, Enter, `cd src` address synchronization, a Ctrl latch and one-shot Ctrl+L with focus retained, Unicode input (`λ🙂`), foreground input while a navigation request was pending, Ctrl+C followed by acknowledged pending navigation, and the extra Tab key completing `pw` to `pwd`. The 14 displayed extra keys matched the supplied two-row reference. Switching from a terminal to provider and SFTP-only tabs disabled Terminal and returned to Explorer without a stale terminal surface. HTML previews also verified the direct-input terminal and unavailable-terminal states. These checks do not replace the native/device tests listed above.
