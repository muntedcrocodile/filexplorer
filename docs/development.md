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
`FILEXPLORER_SIGNING_KEY_PASSWORD`). To build a release APK without a key, for example to
sign it yourself, run `./gradlew :app:assembleRelease -PunsignedRelease=true`. It writes
`app/build/outputs/apk/release/app-release-unsigned.apk` and refuses to run if any signing
variable is set. CI never uses it, and `tools/ci/verify-release.sh` rejects an unsigned APK.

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

A PR to `main` that changes only documentation skips these three checks. A
short first job, `changes`, runs `tools/ci/docs_only.py`, which holds the list
of documentation paths: `docs/`, Markdown files in the repository root,
`LICENSE`, the issue and PR templates and the store text in `fastlane/`. No
build, test or CI script may read those paths. A change to any other file,
including Markdown elsewhere, runs all three checks, as does any failure to
work out what changed. The `changes` job summary gives the reason. GitHub shows
the checks as skipped, and
[a skipped job counts as passed](https://docs.github.com/en/pull-requests/collaborating-with-pull-requests/collaborating-on-repositories-with-code-quality-features/troubleshooting-required-status-checks#handling-skipped-but-required-checks)
where a check is required. Pushes to `main`, manual runs and PRs to other
branches always run all three, and the signed job needs all three to have run
and passed.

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

### Versions

`versionCode` and `versionName` are literal values in `defaultConfig` in
`app/build.gradle.kts`, and nowhere else. CI and F-Droid read them as text, so
keep them plain. Building a release tag gives the version that was released.
Debug builds add `-dev` to the name. Both values go up with every release.
[ADR 0024](adr/0024-commit-the-release-version.md) gives the reasons.

### Make a release

Only a manual run on `main` publishes. Pushing a commit or a tag never does.

1. In a pull request, raise `versionCode` and `versionName` in
   `app/build.gradle.kts`. The first release uses the values already there.
2. In the same pull request, name the section in `CHANGELOG.md` `## [X.Y.Z]`.
   For longer release notes, write `docs/releases/vX.Y.Z.md`, which is used
   instead. Neither may contain `TODO(`. CI adds the link to the source.
3. If the store listing is in use, add
   `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`, at most 500
   characters.
4. Merge it. On an up-to-date `main`, with all tags fetched, check it:

   ```bash
   GITHUB_REPOSITORY=muntedcrocodile/filexplorer bash tools/ci/choose-version.sh
   ```

5. Start the workflow on `main` with its `release` option. It runs the same
   check, tests, builds and signs, then creates the tag `vX.Y.Z` on the commit
   it built and publishes the release. Do not create the tag yourself.
6. Check that the release is marked "Latest" and that the APK matches
   `SHA256SUMS`.

A failed run removes its own tag and release, so it can be run again. If it was
stopped before it could, delete the draft release and the tag by hand first.

Once a release is published, never move or delete its tag, and never reuse its
version. Release a new version instead. If a tag is lost, push it to the same
commit again and publish the draft that GitHub made of the release. An urgent
fix is released from `main` in the same way.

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
