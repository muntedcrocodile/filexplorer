# Pinned protocol dependencies and Android evidence

This is the original SFTP dependency audit. The subsequent HTTPS transport graph,
maintenance/security rationale, signatures and AndroidX initialization are audited
separately in [WEBDAV-DEPENDENCIES.md](WEBDAV-DEPENDENCIES.md).
The later SMBJ/MBassador pins, Android optional-class paths and packaged notices
are audited in [SMB-DEPENDENCIES.md](SMB-DEPENDENCIES.md).

## Exact artifacts

The final graph uses `com.hierynomus:sshj:0.41.2`, `org.slf4j:slf4j-api:2.0.20`,
`com.hierynomus:asn-one:0.6.0`, and Bouncy Castle `bcprov-jdk18on`,
`bcpkix-jdk18on`, `bcutil-jdk18on` **1.86**. Host tests alone bind
`org.slf4j:slf4j-nop:2.0.20`. Runtime/debug/release/test configurations are recorded
in `gradle.lockfile`. AGP's separate `androidLintTool` BC 1.79 entry is tooling,
not the application's runtime graph. Direct coordinates stay scoped to this module
instead of editing the shared version catalog during parallel implementation.

SHA-256 of the six runtime JARs is recorded in `DEPENDENCIES.sha256` (filenames,
not machine cache paths). These are supplementary provenance records; Gradle locks
pin versions, not artifact verification. The official Maven source artifact
`sshj-0.41.2-sources.jar` inspected here has SHA-256
`8b26554252a381006682e3b1364888bfae99839ce2258dfdeecbb2c027e00d27`.
No protocol-library source is vendored. The low-level directory requests use the
published SSHJ request/response API and the SFTP v3 packet contract.

Primary references:

- [SSHJ 0.41.2 release](https://github.com/hierynomus/sshj/releases/tag/v0.41.2)
  and [tagged build](https://github.com/hierynomus/sshj/blob/v0.41.2/build.gradle).
  This release restores Java 8 compiler targeting. The exact downloaded
  `SSHClient.class` reports class-file major **52**; bytecode level alone is not
  treated as Android acceptance.
- [Maven SSHJ POM](https://repo.maven.apache.org/maven2/com/hierynomus/sshj/0.41.2/sshj-0.41.2.pom)
  and [source JAR](https://repo.maven.apache.org/maven2/com/hierynomus/sshj/0.41.2/sshj-0.41.2-sources.jar).
  Its BC 1.84 defaults are explicitly aligned to 1.86, not left as transitive
  moving choices. [BC official downloads](https://www.bouncycastle.org/download/bouncy-castle-java/)
  and [Maven metadata](https://repo.maven.apache.org/maven2/org/bouncycastle/bcprov-jdk18on/maven-metadata.xml)
  identify 1.86 as a published stable release at validation time.
- [SLF4J release notes](https://www.slf4j.org/news.html): 2.0.20 is the pinned Java 8
  series. Provider-specific logger output is disabled per SSHJ connection; no
  production logging backend is added by this module.

## API, crypto/provider and packaging checks

Android minimum is **35**, compile SDK **37**, Java/Kotlin target **17**. Used Java
class-library APIs include UTF-8 encoders/decoders, `java.util.Base64`, `java.time`,
collection default methods and bounded socket streams. These APIs exist before
minimum 35; core library desugaring is not enabled. The full dependency graph was
processed by AGP 9.2.1/D8 into a real Android test APK, not just an AAR/JVM JAR.
Android lint ran with zero errors. This establishes build compatibility, not
runtime behavior on Android or a release/R8 consumer.

SSHJ `DefaultSecurityProviderConfig` disables automatic BC registration and leaves
JCA provider selection to the platform. No provider is removed, replaced or
inserted. BC classes remain on the classpath for key/parsing support; this does
not request Android's reduced legacy provider by name. SSHJ's security settings
are process-static: another library reconfiguring SSHJ's global `SecurityUtils`
requires a fresh integration review. [Android cryptography guidance](https://developer.android.com/privacy-and-security/cryptography)
recommends normal provider selection rather than fixing a platform provider.

SSHJ's X25519 KEX requests `KeyFactory`, `KeyPairGenerator` and `KeyAgreement` by
`X25519`, plus `Ed25519` signature/key factories for these fixtures. Android
[KeyFactory](https://developer.android.com/reference/java/security/KeyFactory),
[KeyAgreement](https://developer.android.com/reference/javax/crypto/KeyAgreement)
and [Signature](https://developer.android.com/reference/java/security/Signature)
document the modern algorithms from API 33. Conscrypt's
[provider registration](https://android.googlesource.com/platform/external/conscrypt/+/refs/heads/main/common/src/main/java/org/conscrypt/OpenSSLProvider.java)
explicitly aliases X25519 to XDH for the three required engine types. The compiled
`PlatformCryptoDeviceTest` exercises those exact names and provider-list stability;
it was **not executed** here. Host tests prove encrypted Ed25519 key/password auth
and unchanged provider lists on the provided JDK 17, not on Android/GrapheneOS.

The configured transport allows X25519/ECDH-P256 KEX, AES CTR/GCM, SHA-2 MACs and
Ed25519/ECDSA/RSA-SHA2 signatures; it does not enable SHA-1 RSA/DSA or CBC fallback.
[SSHJ's pinned Proposal source](https://github.com/hierynomus/sshj/blob/v0.41.2/src/main/java/net/schmizz/sshj/transport/Proposal.java)
orders known keys by **key type**, so an `ssh-rsa` wire pin can prefer configured
`rsa-sha2-512/256` signature algorithms without enabling the legacy SHA-1
signature. Its `KeyAlgorithms.RSASHA512/256` factories both use `KeyType.RSA`.
The host API test parses the same RSA wire pin through both exact factories.
Only Ed25519 server pins/key auth were tested against real services; RSA/ECDSA
server handshakes, other key formats, hardware keys and Android crypto remain
explicitly unverified.

Duplicate BC `META-INF/LICENSE.md` resources are merged, not discarded. Six
uniquely named notice/license assets are packaged independently and compared
byte-for-byte against the **built test APK**, with all three BC license texts
also checked in its merged Java resources. Consumer apps must retain these
assets and configure equivalent resource merges; library settings do not control
a separate app's packaging task. Parent integration now includes `:remote` in the
app's locked debug build and verified those assets and merged texts in its final
APK. Runtime acceptance and release/R8 packaging remain outstanding.

## Licenses distributed as assets

- SSHJ: Apache-2.0, with its upstream NOTICE (including embedded third-party
  notices). [Tagged license](https://github.com/hierynomus/sshj/blob/v0.41.2/LICENSE)
  and [NOTICE](https://github.com/hierynomus/sshj/blob/v0.41.2/NOTICE).
- SSHJ BCrypt: Damien Miller's permissive ISC-style notice from the exact source
  JAR, preserved separately as `sshj-bcrypt-LICENSE.txt`.
- ASN.1 (`asn-one`): Apache-2.0; [tagged license](https://github.com/hierynomus/asn-one/blob/v0.6.0/LICENSE).
- Bouncy Castle: MIT-style; exact 1.86 artifact `META-INF/LICENSE.md` is preserved.
  [Official license](https://www.bouncycastle.org/licence.html).
- SLF4J API: MIT; [module's tagged license](https://github.com/qos-ch/slf4j/blob/v_2.0.20/slf4j-api/LICENSE.txt).

Files are under `src/main/assets/remote-notices/`. Dependencies' other unrelated
features are not claimed as this app's implemented functionality. No separate
TLS client or trust-all verifier is used: the BC lint warning about an unused
X.509 helper does not change the strict SSH host-key verifier. Keep that warning
visible for future TLS dependency/integration reviews.
