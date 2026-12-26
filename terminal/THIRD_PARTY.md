# Terminal sources and notices

Vendored sources are pinned to `termux/termux-app` **v0.118.0**, commit
`6e2689f55295fa444be8ac8592c527c2c5ef3253`:
https://github.com/termux/termux-app/tree/6e2689f55295fa444be8ac8592c527c2c5ef3253

- `src/main/java/com/termux/terminal`: emulator, screen/buffer/color/row, key
  encoder, Unicode width and output classes from `terminal-emulator/src/main/java`.
  These files are byte-identical at that revision except `TerminalSessionClient`,
  reduced to an emulator-only interface with no-op diagnostics, TerminalEmulator,
  which submits a framed paste in one write, exposes the normal buffer for
  restart history and handles malformed output (below), TerminalRow, which
  limits combining characters and copies cells in one pass (below), and TerminalOutput,
  which adds an original FileXplorer beforeWrite intent-registration hook before
  response UTF8 encoding. Each modified file says so at the top. Diagnostic text
  may contain terminal content and is deliberately discarded.
  Changes for malformed output, each marked `FileXplorer` in the source:
  - CSI arguments are capped at 9999, as in current upstream (xterm: 65535).
  - Scroll up (SU) is capped at the height of the scroll region, as in xterm.
    Repeat (REP) is capped at one screen of characters. xterm has only its
    argument cap there. REP ignores zero width characters, as in xterm.
  - With left and right margins, REP has no such cap: it works out how many
    lines scroll, scrolls once and writes only the lines that stay. Without
    autowrap it stops once the cursor no longer moves.
  - Scroll up between left and right margins copies each row once.
  - Copying part of a row takes one pass over the row, with the same result as
    copying character by character.
  - Colour reset (OSC 104) skips empty and unreadable entries and indexes
    outside the palette, and stops at the end of its input.
  - Capability requests (XTGETTCAP) ignore names that are empty or not
    hexadecimal.
  - OSC numbers and colour indexes are capped, so they cannot wrap around.
  - Backspace stops at column 0 when the cursor is left of the left margin.
  - A wide character in the last column beyond the right margin wraps, or is
    dropped without autowrap, as at the margin.
  - Delete columns (DECDC) blanks from the cursor's column, not its row number.
  - Attribute changes (DECCARA, DECRARA) stay inside the margins in origin mode.
  - A cell keeps at most 15 combining characters, as in current upstream.
- `src/main/java/com/termux/view/TerminalRenderer.java`: byte-identical Canvas
  renderer from `terminal-view/src/main/java` at the same revision.
- `src/test/java/com/termux/terminal`: upstream emulator regression tests, plus
  the original FileXplorer `MalformedOutput*` tests and `TerminalRowCopyTest`.
  The latter contains upstream's `TerminalRow.copyInterval` nearly verbatim, to
  compare the changed version with.
- The upstream repository's `LICENSE.md` grants an Apache-2.0 exception to the
  terminal-emulator / terminal-view code derived from Terminal Emulator for
  Android. The rest of Termux is not included. No upstream process/session, JNI,
  app, shared utilities or package manager code is copied. FileXplorer's PTY/JNI
  and View/engine adapters are original implementation.
- `WcWidth.java` identifies the jquast/wcwidth Unicode tables at
  `b29897e5a1b403a0e36f7fc991614981cbc42475` (2020-07-14). Retain its attribution
  and bundled MIT/Markus Kuhn permission notices.
- `TerminalBuffer` is one more exception to the byte-identical files above. Its
  `getSelectedText` accepts any range, because a selection can be older than the
  screen's size and rows. Both changes are marked `FileXplorer` in the source.

The verbatim upstream declaration in `terminal-notices/termux-LICENSE.txt`
uses paths relative to the Termux repository at the revision above. The same
asset directory contains `Apache-2.0.txt` and `wcwidth-LICENSE.txt`.

## Packaged shell

[ADR-0029](../docs/adr/0029-package-fish-atuin-and-a-small-linux.md) lists the packaged programs and
explains the licence decision. Each has its licence texts and sources in the APK:

| Program | Licence | Changed by |
|---|---|---|
| fish 4.10.0 | GPL-2.0-only and others | `shell-runtime/patches/fish-*.patch` |
| atuin 18.29.0 | MIT | `atuin-*.patch`, `ratatui-image-*.patch` |
| PRoot 5.1.107.105 with talloc 2.6.0 | GPL-2.0-or-later, LGPL-3.0-or-later | `proot-*.patch` |
| Linux system: musl, zlib, OpenSSL, BusyBox, apk-tools and Alpine's base files | see `filexplorer-linux/notices/SOURCES.txt` | patches of Alpine Linux |

### zsh

`shell-runtime/tools/build_zsh.py` builds unmodified zsh 5.9.2 for Android.
The arm64 release includes static modules zsh/main, zsh/zle, zsh/zleparameter,
zsh/parameter, zsh/system, zsh/complete, zsh/compctl, zsh/datetime, zsh/stat
and zsh/files.
The executable links the wide-character terminfo library from ncurses 6.6
statically. The APK includes the upstream licences and source archive URLs,
checksums and module list under `filexplorer-shell/notices/`. Additional
source file notices are in `notices/zsh-source-notices.txt`.

The single xterm-256color entry is original data from
`shell-runtime/terminfo/filexplorer-xterm-256color.terminfo`
(Copyright 2026 FileXplorer contributors, Apache-2.0). The source and compiled
hashes are in `shell-runtime/terminfo/selection.json`. The same entry supplies
the packaged terminfo file and the compiled fallback. The name supports
lookup interoperability. It implies neither use of the historical entry
nor full xterm compatibility.

FileXplorer starts the installer-extracted `libfilexplorer_zsh.so` on a PTY.
The PTY code closes unwanted inherited descriptors individually before exec.
The app supplies `filexplorer-terminal/zshrc` as `.zshrc` for directory sync
over two pipes using standard chpwd, precmd and zle -F hooks.
