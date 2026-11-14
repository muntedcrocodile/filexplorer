# App third-party components (editor)

- **sora-editor** `io.github.Rosemoe.sora-editor:editor` **0.23.6** (Maven Central),
  https://github.com/Rosemoe/sora-editor — LGPL-2.1 (`assets/notices/sora-editor-LGPL-2.1.txt`).
  Used unmodified as a separate library (AAR dependency) for the virtualized code editor view
  (rendering, line numbers, input, undo/redo). FileXplorer is AGPL-3.0-or-later; LGPL-2.1 §3
  permits distributing the library under GPL terms, and its source is available from the link
  above. Its transitive dependencies are AndroidX Annotation/Collection (Apache-2.0) and the
  Kotlin stdlib (Apache-2.0). The `language-textmate` module and its grammars are **not** used;
  syntax highlighting is FileXplorer's own lexer (`editor/Syntax.kt`).
- **RE2/J** `com.google.re2j:re2j` 1.8 (BSD-3-Clause) — linear-time regular expressions for the
  editor's find/replace (already an app dependency).
- **org.json** `org.json:json` 20250517 (public domain) — test-only (host JVM unit tests replace Android's stub).
