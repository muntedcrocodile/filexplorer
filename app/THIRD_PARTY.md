# App third-party components (editor)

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
- **RE2/J** `com.google.re2j:re2j` 1.8 (BSD-3-Clause) — linear-time regular expressions for the
  editor's find/replace (already an app dependency).
- **org.json** `org.json:json` 20250517 (public domain) — test-only (host JVM unit tests replace Android's stub).
