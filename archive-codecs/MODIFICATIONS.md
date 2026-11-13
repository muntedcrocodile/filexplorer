# FileXplorer strict Commons Compress source fork — strict header/payload implementation

Identity: `dev.muntedcrocodile.filexplorer:archive-codecs:1.28.0-filexplorer-budget1`.
Not an official Apache release. Complete Apache Commons Compress 1.28.0 sources
compile directly as Java 8 bytecode with JDK17; no bytecode rewriting, duplicate
class provider, partial override JAR, vendored compiled artifact or crypto provider
change. `upstream/` is the complete verified source archive extraction, including
unchanged license/NOTICE/POM. Four Java files have the textual modifications below;
SevenZReadBudget is a new source file. Source and patch manifests permit audit.

The registered source/API slice1195531 and exact-byte restoration2b75e57 are
preserved. The coherent follow-on replaces the archives Maven dependency with this
project and enables audited COPY/LZMA/LZMA2/AES encoded and hidden headers only after
the strict path/hostile tests pass. Fourteen codec host tests and36 archive tests
pass; Android compilation/D8/lint and runtime/test class convergence are checked.
Android execution/full app integration remains parent-owned; no full v1 claim.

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
  Channel/decoder/private staging readers atomically reserve requested work BEFORE
  call-through, capped to remaining credits across concurrent views. Short reads,
  EOF and failures never refund reservations. Completed reservations may finish
  concurrently; new work cannot oversubscribe. Unaccountable contract-violating
  reads or post-hoc work overruns poison/exhaust the shared ledger, preventing
  repeated failure/reopen from obtaining fresh work. Layered IO and processing can
  be charged conservatively more than once; work units are not exact physical bytes.
  Metadata and decoder memory are conservative structural estimates/reservations,
  not a hard JVM heap or global CPU isolation claim. Concurrent views cannot exceed
  aggregate live lease limits; closing one archive releases only its own lease.

## Exact compiler/runtime graph and license audit

Runtime: CommonsIO2.20.0, Lang3.18.0, Codec1.19.0 (Apache2) and XZ1.12(0BSD),
matching the existing archives audit and pins. No original Maven Compress dependency
is added to this module. Archives now consumes only this project. Its normal/unit/Android-test runtime
graphs are verified to have exactly one Compress class provider and no original
Maven Compress module or compiler-only codecs. Parent app locks/graph must be
updated and independently checked during integration.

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

## Actual acceptance and remaining limits

14 codec +36 archive host tests pass without failures/skips. The codec suite includes
11 killable128MiB subprocess cases: high power, dictionary, property count, entry
count, UInt64 overflow, decoded header ceiling, shared header/payload/reopen KDF,
actual direct63 transformed AES fixture, wrong password, mid-real-KDF cancellation
and concurrent actual decode cancellation isolation. Cancellation waits for joined
work and releases channel/private test files/memory; no abandoned timeout worker.
Product FileWorkspace tests cover actual encoded20-file/hiddenAES names+bytes,
wrong-password/corrupt/truncated refusals, persistent failed-reopen work and actual
hostile encrypted-header service/cache cleanup in a killable child. A resource guard
may report LIMIT on malformed/truncated/decrypted garbage; it is never relabeled
as successful data or silently downgraded. Three additional graph tests prove
prehash aggregate-coder, disconnected/unsupported and dictionary+metadata bounds.
Four counting/reservation tests reproduce/fix the parent's20-byte/3-credit replay
counterexample and concurrent/EOF/failure/poison/cancellation cases.

The product and fork use immutable operation callback views over shared counters,
deadline and memory. No mutable current-Job field remains. The fixed staging
signature/span preflight permits encoded tags ONLY on this required strict fork;
no reflection-only postconstructor fallback or original JAR remains on these graphs.
Legacy reflection is retained as a diagnostic/test only, not the production guard.

See WORK-GRANULARITY.md for selected XZ source bounds and remaining single-call
limits. Memory estimates/reservations conservatively cover declared codec metadata,
header buffers and live decoder chains across views; they are NOT a hard JVM heap
accounting proof. GC, escaped caller metadata, native provider internals and scheduling
remain outside such a claim. Not all possible7z methods/graphs are accepted. No
hard real-time, global CPU sandbox, device/R8 runtime or full-format certification.

Exact Android AAR/D8/compiled instrumentation/lint and standalone Android R8 shrink
check pass without broad missing-class suppression. Parent still owns final app
locks/resource convergence, shrinking/runtime and device distribution. Compiled
instrumentation exercises actual strict hidden/encoded constructors/providers and
Local FileWorkspace composition; it was not run. Bound archive-output job execution
composition awaits app-owner coordination; no extraction transaction is claimed.

## External owned-codec KDF reservations

`reserveExternalKdfUpperBound(long)` is an additive pre-execution reservation on
the SAME original shared work/KDF/deadline ledger. Conservative caller-audited
upper bounds consume allowance without refund; they do not increment actual 7z
executions or completed-round counters. Overflow, cap, cancellation and poisoned
work fail before execution. Native ZIP composition uses this instead of a new
per-open/nested allowance; existing 7z reservations remain unchanged.
