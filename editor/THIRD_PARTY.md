# Editor component provenance

RE2/J **1.8**, `com.google.re2j:re2j:1.8`, is pinned in the shared version catalog
and editor Gradle dependency lock. Its linear-time engine is used only under the
explicit additional pattern/program/window budgets documented in README.md.
No Java-regex fallback or downloaded executable is used.

Upstream: https://github.com/google/re2j/releases/tag/re2j-1.8
Source tag: `re2j-1.8` (release commit prefix `5727892`).
License: BSD-style redistribution terms for the Go-derived RE2 port and Google
contributions. The complete upstream LICENSE from that tag is bundled in the
AAR assets at `editor-notices/re2j-LICENSE.txt`; app packaging must retain it.
It is FOSS-compatible; no whole editor application or incompatible UI component
has been copied. Kotlin/coroutines/core dependencies retain the project's existing
version/licensing obligations. Version locks are not a power-loss, performance or
security certification. Refer to upstream for later changes rather than claiming
this module tracks the latest release automatically.
