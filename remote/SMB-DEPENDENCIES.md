# Pinned SMB dependency and Android audit

Audited on build-host, 2026-11-08, against the exact Maven binaries and
source artifacts. Supplementary hashes in [SMB-DEPENDENCIES.sha256](SMB-DEPENDENCIES.sha256)
are not automatic Gradle artifact verification, an independent security audit or
a promise of future upstream support. Existing SSHJ/DAV pins remain unchanged.

## Selection, maintenance and licenses

- **`com.hierynomus:smbj:0.15.0`**, Apache2. Upstream identifies
  [v0.15.0 as its latest release](https://github.com/hierynomus/smbj/releases/tag/v0.15.0),
  commit `c7f50d327361fc1a8cf915f30e44ecab3b749e70`. The release includes SMB3
  directory leases, filesystem/DFS changes and dependency updates. The default
  branch README's 0.14 heading/example is not used as the version authority.
  [Maven metadata](https://repo.maven.apache.org/maven2/com/hierynomus/smbj/maven-metadata.xml),
  [exact POM](https://repo.maven.apache.org/maven2/com/hierynomus/smbj/0.15.0/smbj-0.15.0.pom)
  and [Gradle module metadata](https://repo.maven.apache.org/maven2/com/hierynomus/smbj/0.15.0/smbj-0.15.0.module)
  corroborate the published pin. The Apache2 declaration and source copyright
  headers are included with full license text in `smbj-LICENSE.txt`/`smb-NOTICE.txt`.
  No upstream implementation source was copied or modified.
- **`net.engio:mbassador:1.3.2`**, MIT, the only newly introduced transitive
  runtime component. Its
  [exact POM](https://repo.maven.apache.org/maven2/net/engio/mbassador/1.3.2/mbassador-1.3.2.pom)
  declares MIT and Java7, no required runtime dependencies. JUnit/Mockito/SLF4J
  log4j integration are its tests, not runtime. `javax.el:el-api:2.2` is provided;
  JUEL implementation/SPI2.2.7 are optional and do not resolve into this graph.
  The source artifact was inspected, rather than applying current default-branch
  API/Java requirements to the 2018 binary. Its POM SCM tag is stale (1.2.2), so
  it is not evidence of an exact1.3.2 Git tag. The
  [maintainer MIT text](https://github.com/bennidi/mbassador/blob/bbe428ffe42ee06a104b3b349a78c8fd309bd420/LICENSE)
  with Benjamin Diedrichsen's copyright is packaged as `mbassador-LICENSE.txt`.
  This old published dependency is a maintenance limitation, not called modern
  or actively patched merely because SMBJ currently depends on it.
- SMBJ requests **BC1.85.2, SLF4J2.0.18 and ASN One0.6.0**. Existing explicit
  pins select **BC bcprov/bcpkix/bcutil-jdk18on1.86**, **SLF4J API2.0.20** and
  **ASN One0.6.0** alongside SSHJ0.41.2. BC1.86 is not downgraded. Its MIT and
  the other existing full license texts remain packaged; no new crypto provider,
  native library, commercial client or proprietary protocol implementation is added.

The [SMBJ security issue897](https://github.com/hierynomus/smbj/issues/897) points
to BC advisories. Primary BC maintenance notes identify fixes in1.86 for
[CVE-2026-17508](https://github.com/bcgit/bc-java/wiki/CVE%E2%80%902026%E2%80%9017508)
(unbounded PBE costs),
[CVE-2026-71889](https://github.com/bcgit/bc-java/wiki/CVE%E2%80%902026%E2%80%9071889)
(reviewer name constraints), and
[CVE-2026-71891](https://github.com/bcgit/bc-java/wiki/CVE%E2%80%902026%E2%80%9071891)
(PKCS12 detection). Their reachability differs from NTLM/SMB AEAD; retaining the
shared patched1.86 set is not a claim that SMB reaches all those APIs or that no
other security issue exists. DAV TLS continues using the platform trust manager,
never BC's unused X.509 trust helper. No unsupported security lifecycle guarantee
or absence-of-advisories certification is made.

## Exact graph, artifacts and signature evidence

`remote/gradle.lockfile` resolves SMBJ0.15.0 into debug/release compile/runtime,
host-test and Android-test classpaths. MBassador1.3.2 is a runtime transitive;
`androidTestImplementation` pins the same artifact solely because the compiled
acceptance test imports `@Handler`. It is not an alternative production variant.
SMBJ/MBassador have plain JVM JARs, no separate Android artifact. Existing
OkHttp5.5.1 still selects `okhttp-android` for Android/debug/release and **only**
the host-test configurations substitute `okhttp-jvm`; Okio3.18.1 stays aligned.
No root/shared catalog or app lock files were changed. Parent must update app
locks after integration to include these exact two additions.

Exact new binary SHA256:

| Artifact | SHA256 |
| --- | --- |
| smbj-0.15.0.jar | `af60f2ada54e51e3c511bbff292af516f9cfc007630aa7a53ccc1409403800fe` |
| mbassador-1.3.2.jar | `469e2e9c68271eadaff12483bbb1abc640ea9973af7fa0519250e04f503aca67` |

Detached Central `.jar.asc` signatures were verified with an **isolated ignored
GPG home** against the actual Gradle-cache JARs. GnuPG emitted VALIDSIG for:

- SMBJ: `B200B4AA914DE0340741F598EBE906E1F4ACA3B7`, RSA2048/SHA512,
  signature dated2026-08-21. The key ID matches the maintainer's verified release
  commit key shown upstream. Public key retrieval used the Ubuntu keyserver;
  this is signature consistency, not an independent web-of-trust endorsement.
- MBassador: `5EAF6E9410A71E27B18EB3B90AC90C378C525192`, legacy RSA1024/SHA1,
  signature dated2018-03-07. GnuPG verified it with no override, but its age/weak
  algorithms limit provenance confidence; it is not a modern strong signature
  or trusted-chain claim. SHA256 records identify the exact accepted bytes.

POM/module/source/signature hashes are also recorded. Raw binaries, inspected
source, public signer keys and verification logs remain ignored under
`remote/build/smb-reference/`, not vendored into source or the APK. Version locks
are not content verification; automated supply-chain verification remains separate.

## Selected initialization, Android APIs and optional classes

The exact SMBClient class is Java8 class-major52; MBassador SyncMessageBus is
Java7 class-major51. That is only bytecode evidence. Actual Android library,
instrumentation compilation, D8 APK processing and lint passed with min35,
compile37/AGP9.2.1/JDK17, no added core-library desugaring or native components.
Socket/Proxy/SocketFactory, strict Charset decoders, reflection/annotations,
collections/concurrency, java.time and GCMParameterSpec are available at min35.
The actual SDK37 android.jar contains those classes, including NIO filesystem
and watch APIs, but **does not contain `org.ietf.jgss.GSSContext` or
`javax.el.ExpressionFactory`**. Missing optional APIs are not presented as usable.

The exact selected path is `SmbConnection` -> `SmbConfig.builder` -> explicit
BCSecurityProvider/NTLM factory/SMB3 protected settings/socket and receiver guards
-> `SMBClient(config, synchronous SMBEventBus)`. Construction allocates objects;
the adapter's explicit `connect` is the network boundary. There is no initializer
that starts SMB traffic or acquires credentials automatically.

- [SmbConfig tagged source](https://github.com/hierynomus/smbj/blob/v0.15.0/src/main/java/com/hierynomus/smbj/SmbConfig.java)
  detects Android via `Class.forName("android.os.Build")`. Its default-authenticator
  setup **skips reflective SpnegoAuthenticator.Factory construction on Android**.
  The adapter then explicitly replaces its authenticator list with only
  `NtlmAuthenticator.Factory`. It never constructs GSSAuthenticationContext,
  invokes Subject/GSSManager/SPNEGO account negotiation or consults platform login
  credentials. Host JVM defaults may transiently construct the SPNEGO factory
  before that override; host behavior is not Android proof.
- Exact MBassador1.3.2 `MessageHandler.Properties.Create` calls ElFilter only
  under `handlerConfig.condition().length() > 0`. All three SMBJ handler sites
  (SMBClient, Session, Connection) use the default empty condition and synchronous
  invocation. `SMBEventBus` wraps `SyncMessageBus`; no EL filter or expression
  factory is constructed along this path. Optional EL classes still exist in
  the artifact and may pose verifier/linker/R8 concerns on Android. Absence of
  explicit app EL calls alone would not prove this; the initialization branch
  and annotation defaults were inspected.
- `PlatformSmbDeviceTest` is **compiled/dexed, not executed**. It constructs the
  actual `SmbConnection` path above without calling connect or acquiring
  credentials, exercises lightweight MD4/AES-CMAC/CCM/GCM and reflective events,
  and checks the process security-provider list. Future real Android execution
  must expose linkage/provider/reflection issues. Host fixture tests also verify
  unchanged providers, but cannot establish Android behavior.
- Lightweight BC primitives handle NTLM MD4/HMAC-MD5 and SMB3 AES-CMAC/CCM/GCM,
  SHA512/KDF operations. These legacy NTLM digest names are protocol requirements,
  not invented crypto or reliance on Android's reduced legacy BC provider.
  No `Security.addProvider`, insertion, removal or replacement is performed.
- MBassador reflection uses private `@Handler` methods and a constructor selected
  from an annotation default. Scoped consumer rules retain those members/defaults;
  they are verified in the built AAR. **No broad missing-class/dontwarn suppression**
  is added, and no R8/runtime acceptance claim follows from D8/lint success.

SMBJ0.15.0 also ships `META-INF/services/java.nio.file.spi.FileSystemProvider` for
its optional `smbfs` API; the actual test APK retains it. Its provider constructor
allocates a map/default factory and starts no network; creating a new SMB
filesystem is a separate explicit API. This adapter never uses that URI/system-
property API (which has different credential/DFS policy) and never changes the
global filesystem or security providers. Its presence and optional classes need
parent final-app/R8 review; do not expose arbitrary `smb:` FileSystems APIs as
if they used this adapter's profile restrictions. Existing OkHttp Startup provider
and initializer remain intact; no SMB startup provider is added.

## Guarantee and protocol primary evidence

[SMB2_FILEID](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-smb2/f1d9b40d-e335-45fc-9d0b-199a31ede4c3)
and [per-open state](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-smb2/eb446d90-a173-4797-9e83-d09490b203f4)
describe open-handle scope and persistence/reconnect distinctions, not immutable
content revisions. This adapter does not request durable/persistent/reconnect
contexts. [FLUSH](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-smb2/e494678b-b1fc-44a0-b86e-8195acf74ad7)
flushes an identified open; no implementation/test here establishes the SPI's
data-and-namespace publication acknowledgement. No positive durability is inferred.
[SMB message syntax](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-smb2/6eaf6e75-9c23-4eda-be99-c9223c60b181)
also warns against assuming general server string case sensitivity. Exact SMBJ
SmbPath, DiskShare, Session, protocol negotiator, signing/decryption handlers and
FileInformationFactory source artifacts were inspected alongside those contracts.
The [Samba configuration manual](https://www.samba.org/samba/docs/current/man-html/smb.conf.5.html)
defines the fixture's minimum dialect, required encryption and signing settings.
Actual observations versus source/guard evidence are separated in validation.
