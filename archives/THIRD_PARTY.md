Current production selection uses the verified source fork `:archive-codecs`,
replacing the original Maven Compress implementation below. Original binary JAR
hashes/signatures remain historical baseline/rollback evidence, not a second runtime
provider. See [fork audit](../archive-codecs/MODIFICATIONS.md), exact source/patch/
compiled manifests and BUILD.sha256. Compiler-only ASM/Brotli/Zstd audit is there;
none is packaged. Runtime/test convergence and12 notice assets are checked. The
old plain-header gating description below is historical: strict source hooks now
bound constructor encoded/hidden headers for the audited method set. Android
instrumentation remains compiled only; final app integration stays parent-owned.

# Exact archive dependency / Android audit

Audited2026-11-11 on build-host. Direct new aliases are additive in the existing
catalog; all application runtime configurations are locked in archives/gradle.lockfile.
No crypto/native library, provider replacement, archive executable or service
initializer is added. All six runtime artifacts are FOSS:

| Artifact | Pin | License |
| --- | --- | --- |
| org.apache.commons:commons-compress |1.28.0 | Apache2 |
| net.lingala.zip4j:zip4j |2.11.6 | Apache2 |
| org.tukaani:xz |1.12 |0BSD |
| commons-io:commons-io |2.20.0 | Apache2 |
| org.apache.commons:commons-lang3 |3.18.0 | Apache2 |
| commons-codec:commons-codec |1.19.0 | Apache2 |

The last three are exact Compress POM transitives. No optional native Zstd, Brotli,
ASM/Pack200, JUnit5 or test/integration dependencies resolve into production.
Kotlin/coroutines/storage/core reuse existing pins. This module does not depend on
remote/OkHttp: no JVM-for-Android HTTP substitution is introduced. Parent final
application dependency convergence still needs its own lock/build check.

Primary selection and maintenance evidence:

- [Apache release download](https://commons.apache.org/compress/download_compress.cgi),
  [exact POM](https://repo.maven.apache.org/maven2/org/apache/commons/commons-compress/1.28.0/commons-compress-1.28.0.pom),
  [user guide](https://commons.apache.org/proper/commons-compress/examples.html)
  and [release notes](https://github.com/apache/commons-compress/blob/rel/commons-compress-1.28.0/RELEASE-NOTES.txt).
  The published release is1.28.0, Java8+. It supports the required TAR/7z and
  compressor APIs but its advertised encrypted7z feature is not by itself proof
  of bounded header/KDF work. Exact sources were inspected before use.
- [Apache security reports](https://commons.apache.org/proper/commons-compress/security.html)
  list historical DoS fixes including DUMP/Pack200 issues fixed in1.26.0 and older
  7z resource bugs.1.28.0 includes those fixes; the unused DUMP/Pack200 paths are
  not invoked. Its release notes select Lang3.18.0 with the CVE-2025-48924 fix,
  while noting Compress itself was not affected. This is not an absence-of-bugs
  certification: the independently audited unbounded AES KDF remains relevant
  and is gated explicitly in this slice.
- [Zip4j2.11.6 release](https://github.com/srikanth-lingala/zip4j/releases/tag/v2.11.6),
  [tagged README/Android requirements](https://github.com/srikanth-lingala/zip4j/blob/v2.11.6/README.md),
  [POM](https://repo.maven.apache.org/maven2/net/lingala/zip4j/zip4j/2.11.6/zip4j-2.11.6.pom)
  and [license](https://github.com/srikanth-lingala/zip4j/blob/v2.11.6/LICENSE).
  It documents Android use and Java7/8 compatibility. Its release history fixes
  CVE-2023-22899 in2.11.3 and earlier traversal/EOF issues. The adapter does not
  call extractAll/extractFile or accept archive-selected destination paths.
  Actual AES-encrypted ZIP creation/read, wrong-password and truncation cases
  execute against the pinned2.11.6, not merely bytecode/API assumptions.
- [XZ for Java maintainer page](https://tukaani.org/xz/java.html),
  [tagged source/license](https://github.com/tukaani-project/xz-java/tree/v1.12),
  [POM](https://repo.maven.apache.org/maven2/org/tukaani/xz/1.12/xz-1.12.pom).
 1.12 (2026-03-01) fixes a significant bug affecting1.10/1.11. It is pure Java,
  single-threaded and Java8 compatible,0BSD since1.10. It is distinct from native
  XZ Utils; native-XZ CVEs are not automatically evidence against this Java JAR.
  The main bytecode path is used, with multi-release optimization entries excluded.

Canonical Maven metadata was fetched at audit time and reported the above three
as published release versions; this is not a future support guarantee. Transitive
versions are the reviewed exact POM graph, not claimed latest versions of every
independent project. Sources/POMs/reference tooling remain ignored under build/.

## Artifact integrity

DEPENDENCIES.sha256 records the six exact Gradle-cache JARs and detached signatures.
The three direct Central JAR signatures were actually verified with an isolated
ignored GPG home, emitting VALIDSIG:

- Compress:2DB4F1EF0FA761ECC4EA935C86FDC7E2A11262CB,2025-07-26, RSA/SHA512.
- Zip4j:2A35D0FCBF518BC0F8EEBECA414FF73A7737AD60,2026-02-11, EdDSA/SHA512.
- XZ:3690C240CE51B4670D30AD1C38EE757D69184620,2026-03-01, RSA/SHA512.

Public keys came from Ubuntu/openpgp key services and the Zip4j maintainer's public
GitHub GPG endpoint. This proves consistency with those keys, not an independent
web-of-trust identity endorsement. Apache/tukaani publish their own release-key
references for a separate distribution trust review. No system keyring or trust
store was changed. Hash records/version locks are not automatic Gradle dependency
verification or an independent supply-chain/security audit.

## Exact Android/JCA and implementation assumptions

The exact direct JAR base classes have class-major52. Bytecode alone was not used
as suitability proof. Sources/API paths plus actual AGP9.2.1/JDK17 AAR, D8 Android
test APK, lint and compiled instrumentation were checked at min35/compile37.
Used Java APIs include NIO channels/files/permissions, ByteBuffer, java.time,
Charset decoders, CRC/zlib streams, reflection and standard JCA. They are available
at the minimum; no new core-library desugaring configuration was added. Optional
unused codec classes are not a claim of all-library Android runtime support.
No broad missing-class/R8 suppression was introduced.

Zip4j uses its own existing ZIP AES/PBKDF2/HMAC implementation and platform JCA
AES/HmacSHA1 primitives;7z uses upstream SHA256 and AES/CBC/NoPadding. This module
implements neither crypto construction. Gzip is standard JDK/Android zlib; XZ is
pure Java with bounded decoder memory. No JCA provider is inserted/replaced/removed.
Session/creator password copies are wiped on close/failure, but library-derived
keys and immutable/intermediate JVM copies cannot be guaranteed erased. Encrypted7z
CRC is not AEAD or proof of immutable source identity.

SevenZFile plain-header parsing and all exact Archive/Folder/Coder/BindPair fields
are guarded with version-pinned reflection, before data decoder access. Consumer
rules retain those fields. Encoded/encrypted header tags are rejected before the
constructor; memory limits alone would not bound its AES work. Current upstream
AES source last-change378eb82181c26f1550f1f7c42c981dd355209a94 adds a static24 power
cap but still no aggregate work/interruption hook. See README for the interim
subset and concrete coordinated full-header recommendation. No downloaded master
or patched crypto source is shipped by this module.

Compiled ArchiveDeviceTest uses the actual plain-header AES7z fixture/JCA/reflection
path and XZ roundtrip with unchanged provider checks. It is **not executed**. Real
Android/GrapheneOS decoder linkage, reflection/R8, filesystem/lifecycle, memory/CPU
measurements and cancellation still need the device/app gate. No native/device,
phone/ADB/emulator acceptance or full-app provenance is claimed.

## Notices and parent packaging

All12 archive-notices asset files are verified byte-for-byte in the actual test
APK: four Apache distribution LICENSE+NOTICE pairs, Zip4j Apache2 license, XZ0BSD
copyright/license and scoped PROVENANCE. Exact upstream source license texts are
retained. The Android test fixture is test-only and not production trust/content.

Parent integrating :archives must add its app dependency/locks and **explicitly
merge META-INF/LICENSE.txt and META-INF/NOTICE.txt** in the existing reviewed resource
allowlist; library packaging rules do not configure the consuming app. Verify all
Apache notices survive, alongside these12 assets and existing remote/editor/search
notices/BC texts. Preserve the existing service-resource allowlist/SMB NIO exclusion;
do not broaden service merges just to resolve duplicate licenses. No app changes
are made here. Final app/R8/alignment/distribution checks remain parent-owned.
