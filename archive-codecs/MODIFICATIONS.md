# FileXplorer strict Commons Compress source fork — first API/source slice

Identity: `dev.muntedcrocodile.filexplorer:archive-codecs:1.28.0-filexplorer-budget1`.
Not an official Apache release. Complete Apache Commons Compress 1.28.0 sources
compile directly as Java 8 bytecode with JDK17; no bytecode rewriting, duplicate
class provider, partial override JAR, vendored compiled artifact or crypto provider
change. `upstream/` is the complete verified source archive extraction, including
unchanged license/NOTICE/POM. Four Java files have the textual modifications below;
SevenZReadBudget is a new source file. Source and patch manifests permit audit.

This first slice does NOT replace the production dependency or remove the encoded
header gate. Six codec host tests pass, including actual retained hidden/encrypted
and encoded header fixtures, but the complete hostile-input/device/build gates and
product adapter/convergence remain pending before adoption. No full v1 claim.

## Source integrity

Canonical source archive:
https://repo.maven.apache.org/maven2/org/apache/commons/commons-compress/1.28.0/commons-compress-1.28.0-sources.jar

SHA256: 6de9de4559f12bba6d41789c72f6a2a424514f2d2a3f7f49e2a3c52414db9632.
Its detached `.asc` was actually verified on 2026-11-11 with isolated GPG home,
VALIDSIG 2DB4F1EF0FA761ECC4EA935C86FDC7E2A11262CB, RSA/SHA512, signed2025-07-26.
Public release-key consistency is not independent identity endorsement. No personal
keyring/trust store changed. `UPSTREAM.sha256` records every original source entry;
`patches/strict-budget.patch` records all changes to those entries. No upstream
source is fetched or shell-patched during the build; Gradle compiles checked-in text.

## Patch boundary

- SevenZFile: mandatory budget before builder get/password setter copies/UTF16
  allocation; strict input is caller-owned seekable channel; deprecated constructors
  refuse before their old allocation/opening work. Checkpoint/count/range/metadata
  bounds precede parser allocations; all parsed folders validate before decoder
  construction. Header and payload use the same budget operation view. Synchronous
  decoder/channel/memory-lease cleanup preserves the primary failure.
- AbstractCoder/Coders: pass the explicit budget instance through strict decoder
  creation and bounded read/skip streams, without static/thread-local policy.
- AES256SHA256Decoder: same upstream digest updates, counters, key/cipher/provider
  sequence. Add checked prehash reservation using actual password/salt bytes,
  special direct-key bounded charge and <=1024 rounds AND64KiB input between
  cancellation/deadline checks. Close the underlying stream if initialization fails.
  Existing encoder helper remains upstream behavior; 7z creation is not offered.
- New SevenZReadBudget: Java8 immutable Limits/operation Checkpoint fields;
  `forOperation` views share the SAME counters, monotonic deadline and memory ledger,
  never the previous operation's cancellation callback. Failure never refunds work.
  Typed LimitException versus UnsupportedException; interrupt checked without clear.
  Metadata and decoder memory are conservative structural estimates/reservations,
  not a hard JVM heap or global CPU isolation claim. Concurrent views cannot exceed
  aggregate live lease limits; closing one archive releases only its own lease.

## Exact compiler/runtime graph and license audit

Runtime: CommonsIO2.20.0, Lang3.18.0, Codec1.19.0 (Apache2) and XZ1.12(0BSD),
matching the existing archives audit and pins. No original Maven Compress dependency
is added to this module. This standalone registered module is not yet consumed by
archives, so the existing app still has exactly its original implementation.

Optional full-source compiler dependencies, exact upstream POM pins, are **compileOnly**:
ASM9.8 (BSD3; https://asm.ow2.io/license.html), Brotli dec0.1.2 (MIT via its
org.brotli:parent:0.1.2 POM), zstd-jni1.5.7-4 (BSD2 per exact POM). Gradle locks
show them ONLY on compileClasspath, not runtime/testRuntimeClasspath. No native
Zstd binary, Brotli decoder or ASM classes are packaged. Their unused Compress
adapters remain source-compiled, as in the original upstream distribution; this is
not an Android runtime claim for optional codecs or broad R8 suppression.
Primary POM evidence:

- https://repo.maven.apache.org/maven2/org/ow2/asm/asm/9.8/asm-9.8.pom
- https://repo.maven.apache.org/maven2/org/brotli/parent/0.1.2/parent-0.1.2.pom
- https://repo.maven.apache.org/maven2/com/github/luben/zstd-jni/1.5.7-4/zstd-jni-1.5.7-4.pom

Compiler JAR hashes:

- ASM:876eab6a83daecad5ca67eb9fcabb063c97b5aeb8cf1fca7a989ecde17522051
- Brotli:615c0c3efef990d77831104475fba6a1f7971388691d4bad1471ad84101f6d52
- Zstd:e7f064bf1eab83fa785cf587f657f09649e3b0af6f27caa5382416953b5a35f8

No absence-of-bugs/maintenance certification follows for those optional pins. They
are compiler-only, not selected archive decoders. Product selection stays COPY,
LZMA, LZMA2 and AES; every other 7z coder fails before decoder construction.

## Remaining acceptance before product gate widening

Add killable hostile subprocess cases, real mid-KDF cancel+join, aggregate
header/payload/reopen and direct63 evidence, malformed counts/properties/header and
dictionary/graph cases; audit XZ bounded-output work granularity. Then replace the
Maven dependency, require exact class convergence in Android/app variants, validate
archives regressions, Android D8/lint/compiled instrumentation and notices. Device,
R8/runtime and final parent app packaging remain separate acceptance. No timeout
worker, source of automatic trust, shared contract or raw user-content path added.
