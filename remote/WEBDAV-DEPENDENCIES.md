# HTTPS transport dependency, security and variant audit

Audit date: 2026-11-08 UTC. Final pins are OkHttp **5.5.1** and Okio
**3.18.1**, not the earlier 4.12.0/3.6.0 prototype. The original SFTP dependencies
remain unchanged. Direct coordinates and all resolved remote classpaths are locked
in `remote/gradle.lockfile`; `WEBDAV-DEPENDENCIES.sha256` records exact new binary
and detached-signature bytes, without machine cache paths. These supplementary
records are not automatic Gradle dependency verification or an SBOM/security scan.

## Maintenance/security decision and primary evidence

The [canonical repository](https://github.com/lysine-dev/okhttp) is active, and the
original square/okhttp API/repository redirects to it. Its
[tagged 5.5.1 changelog](https://github.com/lysine-dev/okhttp/blob/parent-5.5.1/CHANGELOG.md)
records an October 22, 2026 fix blocking eight compromised eMudhra intermediate
certificates, relevant to JVMs/AOSP devices without Google Play certificate updates
(CVE-2026-111943, referenced by the exact artifact source). The same changelog
records hostname IP-canonicalization and HTTP/1 timeout fixes in 5.5.0, plus the
transition to Commonhaus and its new signing key. The project recommends keeping
HTTPS clients current. We selected its current published stable 5.5.1; the
prototype 4.12.0 is not represented as current or secure by virtue of its age or
lack of AndroidX. A backported 4.12.1 exists, but this slice uses the contemporary
5.5.1 line and aligned Okio dependency instead.

Upstream's [security update context](https://blog.google/security/protecting-chrome-and-android-users-from-compromised-emudhra-intermediate-ca-certificates/)
explains why ordinary certificate-chain validation alone is not a substitute for
maintaining relevant blocklists. No absence-of-other-vulnerabilities claim is made;
this was a targeted maintenance/API/provider audit, not a comprehensive assessment.
Private CA/hostname checks and the client's strict endpoint/follow-up policy remain
required independently of the dependency update.

`HttpsURLConnection` alone is insufficient on the host JVM because its method API
rejects DAV methods such as PROPFIND/MKCOL. No reflection hack, custom HTTP stack,
trust-all verifier, copied certificate blacklist, or BC trust helper was introduced.
OkHttp supplies the HTTP/TLS machinery; standard JDK/Android URI, JAXP/SAX,
SSLContext and TrustManagerFactory APIs supply address parsing/XML/profile trust.

## Exact variants and Android API assumptions

- Production/debug/release/Android-test: Gradle selects
  `com.squareup.okhttp3:okhttp-android:5.5.1` from `okhttp:5.5.1` module metadata.
  The downloaded AAR declares **minSdk 21**; `OkHttpClient.class` is major **52**.
  D8 processes the actual Android classes, not the JVM artifact substituted into
  Android to avoid initialization requirements.
- Host unit compile/runtime only: scoped dependency substitution selects
  `com.squareup.okhttp3:okhttp-jvm:5.5.1`. No production configuration is substituted.
  The lock explicitly shows `okhttp-jvm` only for UnitTest classpaths and
  `okhttp-android` for the Android/debug/release classpaths. Thus successful host
  JSSE tests do not establish Android Conscrypt runtime behavior.
- Both variants use `com.squareup.okio:okio-jvm:3.18.1`; the generic Okio coordinate
  is also locked at 3.18.1. Existing project Kotlin resolves to **2.4.21**.
- Android runtime additions: AndroidX Startup **1.2.0**, Tracing **1.0.0** and
  Annotation/annotation-jvm **1.10.0**. These are Apache-2.0, with notices/assets
  retained. AndroidX itself is an accepted FOSS dependency, not a security defect.
- The only coordinated shared property edit is `android.useAndroidX=true`.
  Existing other properties are preserved. No Jetifier, provider replacement,
  Play Services, global trust edits, downloaded executable or UI change is added.

[Upstream requirements and variant guidance](https://github.com/lysine-dev/okhttp/blob/parent-5.5.1/README.md)
state Android 21+/Java 8+ and the AndroidX Startup requirement. The AAR's manifest
and the built remote test APK retain the unexported
`androidx.startup.InitializationProvider` with
`okhttp3.internal.platform.PlatformInitializer` metadata. In the exact Android
source artifact that initializer only sets the application context and returns
its platform object; it declares no initializer dependencies and makes no HTTP
request. It does not insert/remove cryptographic providers. This is a source/merged
manifest audit, not an on-device startup/network trace. Parent must retain/recheck
it in the final app. If a future app removes it, upstream requires explicit
`OkHttp.initialize(applicationContext)`; this slice does not silently remove it.

Compile SDK 37, minimum 35, JDK 17 and AGP 9.2.1 were used for actual AAR, Android
test APK/D8 and lint builds. Application code uses APIs available at that minimum
(java.time/Base64/nio codecs and standard SAX/TLS). No additional core-library
desugaring is enabled. The Android parser acceptance source compiles, but Android
TLS/provider/parser/startup runtime and release/R8 remain unexecuted/unverified.

## Signatures and artifact bytes

Downloaded Maven detached signatures for `okhttp-android-5.5.1.aar`,
`okhttp-jvm-5.5.1.jar` and `okio-jvm-3.18.1.jar` were verified against the exact
Gradle cache binaries using a separate ignored GnuPG home. All three produced
VALIDSIG for fingerprint **5DD80B0DDCCBE005F0A47FD66751E1A6E2001B8D**, matching the
new signing-key fingerprint linked by the pinned upstream changelog. The
[linked public-key source](https://keyserver.ubuntu.com/pks/lookup?search=5dd80b0ddccbe005f0a47fd66751e1a6e2001b8d&fingerprint=on&op=index)
was retrieved/imported only in that isolated build directory; no personal keyring
or trust setting was changed. This demonstrates signature/content agreement with
that published key, not an independent Web-of-Trust identity endorsement.

The SHA-256 record additionally covers AndroidX Startup/Tracing AARs and Annotation
JAR from Google's repository. No PGP verification claim is made for those artifacts.
Versions and variant graphs are locked; final app locks remain parent-owned.

## XML and follow-up audit

The [Android XXE guidance](https://developer.android.com/privacy-and-security/risks/xml-external-entities-injection)
requires DTD/entity prevention. Android's actual
[ExpatReader](https://android.googlesource.com/platform/libcore/+/refs/heads/main/luni/src/main/java/org/apache/harmony/xml/ExpatReader.java)
supports disabling external general/parameter entities and installing a lexical
handler; [ExpatParser.startDtd](https://android.googlesource.com/platform/libcore/+/refs/heads/main/luni/src/main/java/org/apache/harmony/xml/ExpatParser.java)
invokes that handler before DTD processing. The adapter rejects that callback and
all entity resolution, while enabling Xerces' disallow-DOCTYPE feature where
available. It fails if mandatory controls cannot be installed. JDK hostile-XML
wire tests ran; compiled Android Expat checks did not run. HTTP/DAV behavior follows
[RFC 4918](https://www.rfc-editor.org/rfc/rfc4918),
[HTTP validators/ranges](https://www.rfc-editor.org/rfc/rfc9110), and the distinction
between ETags and [DAV resource-id](https://www.rfc-editor.org/rfc/rfc5842).

The exact 5.5.1 RetryAndFollowUpInterceptor was inspected for 503, 408, auth/proxy
and redirects. Connection retry false alone does not suppress all 503 followups.
One-shot zero-byte mutation bodies prevent replay even for MKCOL; 10 actual HTTPS
cases assert a single mutation request (two methods times five response classes).
The policy does not attempt to manufacture server transaction/durability guarantees.

## Packaged licenses

New `okhttp-LICENSE.txt`, `okio-LICENSE.txt`, `androidx-LICENSE.txt` and
`webdav-NOTICE.txt` assets accompany the existing six notices. OkHttp and Okio
licenses come from the exact release tags; the AndroidX license comes from the
resolved Startup AAR and matches the Annotation artifact license byte-for-byte.
Tracing's tagged source distribution carries the same Apache-2.0 terms. All ten
assets and the existing merged BC license texts are checked inside the built
Android test APK; final app checks belong to parent integration. This slice ships
binary dependencies, not modified upstream library source.
