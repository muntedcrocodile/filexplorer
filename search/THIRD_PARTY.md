# Search component provenance

This module reuses the existing pinned `libs.re2j` alias, RE2/J **1.8**, without
changing any dependency versions. It uses RE2/J only on complete bounded raw names,
with bounded parse/program sizes; there is no Java-regex or windowed-name fallback.

Upstream tag: https://github.com/google/re2j/releases/tag/re2j-1.8
Release commit prefix: `5727892`.
The complete upstream BSD-style LICENSE (Go-derived RE2 and Google contributions)
is copied unchanged from the already-reviewed editor asset and bundled here at
`search-notices/re2j-LICENSE.txt`. Retain it in application packaging. Other Kotlin,
coroutines and core dependencies keep their existing licensing obligations.
The module's dependency lock pins compile/runtime/test configurations; it does not
certify runtime performance, remote costs or Android behavior.
