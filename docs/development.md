# Building FileXplorer

## Requirements

- Linux x86_64 for the native build. CI uses Ubuntu 24.04 with Temurin JDK 17.
  Java and Kotlin target JVM 17. The scripts do not provision a JDK toolchain.
- Android SDK with `platforms;android-37.0`, `build-tools;36.0.0`,
  `ndk;29.0.14206865` and `cmake;3.22.1`. Gradle passes the SDK resolved via
  `local.properties` (`sdk.dir=...`) or `ANDROID_HOME` to the shell task.
  Export `ANDROID_HOME` for standalone shell builds and release verification.
- Python 3.12+ (tar extraction filters), GNU make, GCC, binutils, gawk, sed,
  curl and standard Linux build utilities. The host PTY harness additionally
  needs ncurses development headers. Protocol fixtures need Docker Engine 28+
  and Compose v2 as described in [the fixture guide](../test-fixtures/protocols/README.md).

## Modules

| Module | Purpose |
|---|---|
| `:app` | The application: Compose UI, filesystem backends (`fs/`), jobs (`jobs/`, `ops/`), workspace/tabs (`workspace/`), search, archives, editor, remote backends and the terminal integration. |
| `:terminal` | Terminal emulator and renderer (vendored from Termux, Apache-2.0), the PTY JNI bridge (`src/main/cpp/pty.c`), the terminal view and extra keys. |
| `:shell-runtime` | Packages the zsh binary built by `shell-runtime/tools/build_zsh.py`. |

## The packaged shell

`shell-runtime/tools/build_zsh.py` downloads (or reuses from
`shell-runtime/build/downloads/`) the pinned upstream archives, verifies their
SHA-256, builds ncurses 6.6 (terminfo library only) and an unmodified zsh 5.9.2 with
the NDK for `aarch64-linux-android35`, and emits:

- `build/zsh/jniLibs/arm64-v8a/libfilexplorer_zsh.so` — the zsh executable. Android
  installs it into the app's read-only `nativeLibraryDir`, from which it is executed.
- `build/zsh/assets/filexplorer-shell/` — compiled terminfo for `xterm-256color`
  (an entry authored to match the bundled emulator) and licence notices.

Gradle runs the script before building `:shell-runtime`. The script validates
the entire bundle against its recipe and file hashes, including the selected
terminfo entry, generated fallback and notices. Only the native library and
assets are packaged. CI restores native outputs keyed by ABI, compiler, NDK,
recipe and terminfo inputs. A cache miss uses the private `build-sources-v1`
archives or upstream mirrors, with the same SHA-256 pins in both cases.

## Commands

```bash
./gradlew :app:assembleDebug            # debug APK
./gradlew :app:testDebugUnitTest :terminal:testDebugUnitTest
```

Release builds require the signing variables used by CI (`FILEXPLORER_SIGNING_STORE`,
`FILEXPLORER_SIGNING_STORE_PASSWORD`, `FILEXPLORER_SIGNING_ALIAS`,
`FILEXPLORER_SIGNING_KEY_PASSWORD`).

## CI and releases

`.github/workflows/main-apk.yml` runs on pushes to `main`, pull requests and
manual dispatches. Branch pushes without a PR do not trigger it. A PR update
cancels the previous PR check. Manual runs have their own group per ref.
Each push has an independent check run. The publish job uses a shared
[release queue](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax#jobsjob_idconcurrency)
so version checks and releases run one at a time. GitHub allows up to 100
pending releases in this queue.

Three checks run in parallel on standard GitHub-hosted Ubuntu runners.
One runs the host unit and packaging checks. A second runs the Docker protocol
fixtures and pinned host zsh PTY harness, with the opt-in JVM suites enabled
and skips treated as failures. A third runs instrumentation on a fresh API 35
x86_64 emulator. `-PfilexplorerSmoke=true` selects only the app's debug-key
`smoke` variant, which inherits release shrinking and uses x86_64 PTY and
shell binaries. It opens an app-private directory, loads a three-line text
file in the editor and waits for a real shell cwd report. This does not
establish ARM64 device or GrapheneOS acceptance.

PRs and manual dispatches build a debug APK, including dispatches on
`main`. Only PRs upload that APK as an optional one-day Actions artifact.
Unit and emulator test reports are also optional one-day uploads on PRs,
pushes to `main` and [draft test build](#draft-test-builds) runs. An upload
quota failure on those runs cannot mask a failed test or block an otherwise
successful release or test build. Other manual runs use the repository
retention default for test reports and fail if a report upload fails.

Only a push to `main` can publish a release, and only while the
[release hold](#release-hold) is lifted. The signed job, `publish`, also runs
for a manual run on `main` with `draft_test_build=true`, whether or not
releases are held. That run only uploads a
[draft test build](#draft-test-builds). In both cases all three checks must
pass first. The job builds, signs and verifies the ARM64 APK, then publishes
the release or uploads the draft, all on one runner. The
keystore and credentials come from encrypted repository secrets during
preparation and signing. A private local backup is recorded in
`distribution-signing.json`. CI verifies the package ID, version code,
certificate fingerprint, ABI, shell and notice assets, ZIP alignment and
each native library's 16 KiB ELF load segments.

For a push, the job compares the candidate version code
(`100000 + run_number × 100 + run_attempt`) with published versions and
every test build. It skips publication for an older or equal version. For a
newer version it uploads `filexplorer-arm64-v8a.apk`, `SHA256SUMS` and verification reports
directly from its local `distribution/` directory to the GitHub release
`main-<versionCode>`. The signed APK never uses Actions artifact storage.
See [Before the repository is public](#before-the-repository-is-public) for
private-repository access.

### Release hold

Releases are held until the repository is public. Publishing requires the
repository variable `PUBLISH_RELEASES` to be `true`. The variable is unset,
so pushes to `main` still run all three checks but skip the signed job. The
hold does not stop draft test builds, which use the release key whatever the
variable is. Existing releases stay available to collaborators; the
latest is `main-103801`. Test APKs are shared privately with collaborators
in the meantime, as [draft test builds](#draft-test-builds).

Only the owner sets the variable, after making the repository public. Under
**Settings → Secrets and variables → Actions → Variables**, add a repository
variable named `PUBLISH_RELEASES` with the value `true`, or run
`gh variable set PUBLISH_RELEASES --body true --repo muntedcrocodile/filexplorer`.
The next push to `main` then publishes. Delete the variable to hold releases
again. The version code comes from the run number, so releases published
after the hold still have a higher version code.

### Draft test builds

A draft test build is a release-signed ARM64 APK that is never published.
It has the same package ID and signature as the releases, so it installs
over any release or test build with a lower version code, including
`main-103801`, and keeps app data. Start one on
`main`:

```bash
gh workflow run main-apk.yml --ref main -f draft_test_build=true
```

The run does the usual three checks. Then the signed job builds, signs and
verifies the APK as for a release, and uploads `distribution/` to a draft
GitHub release `test-<versionCode>`. It never creates a published, latest or
pre-release. Drafts are visible only to accounts with write access, so
Obtainium and read-only tokens do not see them. Download the assets with:

```bash
gh release download test-<versionCode> --repo muntedcrocodile/filexplorer
```

The job summary shows the exact tag. Install `filexplorer-arm64-v8a.apk`
and check it against `SHA256SUMS`.

Test builds and releases share the run-number version code. A test build
must be newer than every published release and every existing test build,
or the job fails before uploading. To build again, start a new run rather
than re-running an older one. A release must be newer than every test
build, so the next Obtainium update installs over a test build. A pending
release from an older push is skipped instead, as for any older release.
The job keeps the two test drafts with the highest version codes and
deletes older ones. The kept drafts include the highest code, so this
order still holds. Don't delete or publish test drafts by hand.

The `test-` tag prefix is reserved for this workflow. Any other release or
draft with that prefix, such as `test-latest`, stops both releases and test
builds until it is removed. The guard names the tag in the job log.

### Gradle dependency verification

Gradle checks artifact and metadata SHA-256 values against
`gradle/verification-metadata.xml`. Each CI job uses strict verification and
prints the detailed failure in its log. Investigate unexpected mismatches
before changing a pin.

For an intentional plugin or dependency change, refresh dependencies so
a warm cache cannot hide parent POMs and imported BOMs needed on a fresh
runner. Resolve both app configurations.

```bash
./gradlew --refresh-dependencies --write-verification-metadata sha256 help
./gradlew --refresh-dependencies --write-verification-metadata sha256 -PfilexplorerSmoke=true help
```

Some tools resolve dependencies only when specific tasks run. Repeat with
`./gradlew --refresh-dependencies --write-verification-metadata sha256 <tasks>`
for the affected tasks, including `-PfilexplorerSmoke=true` for smoke tasks.
Check new hashes against the publishers' checksums, remove obsolete entries
and commit the XML. Rerun the affected tasks with
`--dependency-verification strict` and no write flag.

## Before the repository is public

New releases are on hold until the repository is public. See the
[release hold](#release-hold). The existing
[releases](https://github.com/muntedcrocodile/filexplorer/releases) remain available to
collaborators, and Obtainium stays on the latest of them until publishing resumes. Newer
APKs are shared only as [draft test builds](#draft-test-builds), which Obtainium does not see.

Until the corresponding source is public, the project distributes APKs only to private
repository collaborators. This applies to manual downloads and Obtainium updates. See
[ADR-0017](adr/0017-distribute-sora-editor-with-corresponding-source.md) for the Sora
Editor source and rebuild instructions.

For a manual download, sign in to GitHub with an account that has access and open the
releases link above.

To track updates in [Obtainium](https://wiki.obtainium.imranr.dev/sources/#github),
configure GitHub access first.

1. In GitHub's [fine-grained personal access tokens](https://github.com/settings/personal-access-tokens),
   generate a token with an expiry date. Under **Only select repositories**, choose
   only `muntedcrocodile/filexplorer`. Set [**Contents** to **Read-only**](https://docs.github.com/en/rest/releases/assets#get-a-release-asset)
   and leave **Metadata** at **Read-only**. No other permissions are needed.
   If GitHub doesn't offer this repository for your account, use the manual download.
2. In Obtainium **Settings**, paste the token into **GitHub access token**.
   Keep it out of URLs, logs and screenshots. Replace it there when it expires.
3. Open **Add App** and use
   `https://github.com/muntedcrocodile/filexplorer` as the source URL.

Remove this section once the repository is public, along with the links to it under
[CI and releases](#ci-and-releases) and in
[ADR-0017](adr/0017-distribute-sora-editor-with-corresponding-source.md).
