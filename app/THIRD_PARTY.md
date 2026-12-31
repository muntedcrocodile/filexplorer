# App third-party components

- **[Sora Editor 0.23.6](https://github.com/Rosemoe/sora-editor/tree/b1777d0d465b42515739ffe529b4ec1634ac2175)**
  (`io.github.Rosemoe.sora-editor:editor`, Maven Central) provides rendering,
  line numbers, input and undo/redo. The app compiles a modified editor
  into the APK. On 2026-12-25 FileXplorer replaced one class,
  `io.github.rosemoe.sora.util.Numbers`, with its own, licensed under
  LGPL-2.1-or-later. The build removes the original class from the library.
  Everything else in Sora is unchanged. About includes the [Rosemoe attribution and source](src/main/assets/notices/sora-editor-NOTICE.txt)
  and [LGPL-2.1-or-later licence](src/main/assets/notices/sora-editor-LGPL-2.1.txt).
  Sora contains code and icons from other projects. The attribution lists the files:
  - Android Open Source Project, AndroidFastScroll and Google's Material icons (Apache-2.0).
  - Visual Studio Code ([MIT](src/main/assets/notices/vscode-LICENSE.txt)).

  See [ADR-0017](../docs/adr/0017-distribute-sora-editor-with-corresponding-source.md)
  for distribution, corresponding source and rebuilding with a modified editor.
  Its transitive dependencies are AndroidX Annotation/Collection (Apache-2.0) and the
  Kotlin stdlib (Apache-2.0). The `language-textmate` module and its grammars are **not** used;
  syntax highlighting is FileXplorer's own lexer (`editor/Syntax.kt`).
- **[Bouncy Castle 1.86](https://github.com/bcgit/bc-java)** (`org.bouncycastle:bcprov-jdk18on`,
  `bcpkix-jdk18on` and `bcutil-jdk18on`, MIT) provides the cryptography for SFTP and SMB. The app
  contains a modified `bcprov`. In December 2026 FileXplorer left out eight parts that it does not use:
  - PhotonBeetle, Elephant, GIFT-COFB, Kupyna (DSTU 7564) and Streebog (GOST R 34.11-2012), because
    we found no licence for the code that they follow.
  - ZUC, because the code that it follows has no licence that we can use.
  - Kalyna (DSTU 7624), because the code that it names as its source has no licence. An empty class of ours
    has the name of its engine, which the rest of Bouncy Castle asks for.
  - BIKE, a post-quantum method, because it is not clear whether its licence permits every use. An empty
    class of ours has the name of its engine.

  The build removes them from the library. Everything else in Bouncy Castle is unchanged. About includes
  its [licence](src/main/assets/notices/BouncyCastle-LICENSE.txt) and the
  [notices for code by other authors](src/main/assets/notices/BouncyCastle-ports-NOTICE.txt). See
  [The modified Bouncy Castle](../docs/development.md#the-modified-bouncy-castle).
- **RE2/J** `com.google.re2j:re2j` 1.8 (BSD-3-Clause) — linear-time regular expressions for the
  editor's find/replace (already an app dependency).
- **Shell icons.** The Android shell has Google's
  [Material icon "android"](https://github.com/google/material-design-icons) (Apache-2.0). FileXplorer
  converted it to an Android vector and coloured it white. The shape is the same. It only marks that shell
  and is never part of FileXplorer's own icon or name. Android is a trademark of Google LLC. The Linux
  shell has our own drawing of Tux, after [the one by Garrett LeSage](https://github.com/garrett/Tux) (CC0),
  who followed Larry Ewing. About includes the [credits](src/main/assets/notices/shell-icons-NOTICE.txt).
- **org.json** `org.json:json` 20250517 (public domain) — test-only (host JVM unit tests replace Android's stub).
