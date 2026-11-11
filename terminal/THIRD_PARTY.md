# Terminal sources and notices

Vendored sources are pinned to `termux/termux-app` **v0.118.0**, commit
`6e2689f55295fa444be8ac8592c527c2c5ef3253`:
https://github.com/termux/termux-app/tree/6e2689f55295fa444be8ac8592c527c2c5ef3253

- `src/main/java/com/termux/terminal`: emulator, screen/buffer/color/row, key
  encoder, Unicode width and output classes from `terminal-emulator/src/main/java`.
  These files are byte-identical at that revision except `TerminalSessionClient`,
  reduced to an emulator-only interface with no-op diagnostics, and TerminalOutput,
  which adds an original FileXplorer beforeWrite intent-registration hook before
  response UTF8 encoding. Diagnostic text
  may contain terminal content and is deliberately discarded.
- `src/main/java/com/termux/view/TerminalRenderer.java`: byte-identical Canvas
  renderer from `terminal-view/src/main/java` at the same revision.
- `src/test/java/com/termux/terminal`: upstream emulator regression tests.
- The upstream repository's `LICENSE.md` grants an Apache-2.0 exception to the
  terminal-emulator / terminal-view code derived from Terminal Emulator for
  Android. The rest of Termux is not included. No upstream process/session, JNI,
  app, shared utilities or package manager code is copied. FileXplorer's PTY/JNI
  and View/engine adapters are original implementation.
- `WcWidth.java` identifies the jquast/wcwidth Unicode tables at
  `b29897e5a1b403a0e36f7fc991614981cbc42475` (2020-07-14). Retain its attribution
  and bundled MIT/Markus Kuhn permission notices.

Packaged notices are in `src/main/assets/terminal-notices`: the exact upstream
license declaration, Apache-2.0 text and wcwidth notices. Source headers and
attributions are retained. Coroutines is pinned to 1.10.2 (Apache-2.0); Kotlin
stdlib is pinned to 2.4.21 (Apache-2.0). JUnit 4.13.2 is test-only (EPL-1.0).
No system mksh source/binary is redistributed. ADR0007 selects source-built
packaged zsh5.9.2 with native7 integration. The shell-runtime target supplies its
selected source/notices, pinned static ncurses and the original Apache2 minimal
filexplorer-candidate entry; all historical65 entries remain excluded, not cleared.
The production owner executes only its verified installer-managed nativeLibraryDir
path. The old system-shell JNI spawn entry refuses; there is no unrelated fallback.
Minimal TERM is not full TUI/SSH compatibility acceptance.

Completion variant: statically selected zsh/compctl and zsh/complete add five
unchanged upstream C files plus comp.h/compctl.h and module declarations. Falstad
(compctl/headers) and Wischnowsky (complete/core/match/result) permissive notices
are retained verbatim in source and SELECTED-SOURCE-NOTICES. No optional Functions
or completion database is copied. See docs/research/zsh-completion-selection.md.
