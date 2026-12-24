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

`.github/workflows/main-apk.yml` runs on pushes to `main`, `vX.Y.Z` tags, pull
requests and manual dispatches. Branch pushes without a PR do not trigger it. A PR update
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
pushes and [draft test build](#draft-test-builds) runs. An upload
quota failure on those runs cannot mask a failed test or block an otherwise
successful release or test build. Other manual runs use the repository
retention default for test reports and fail if a report upload fails.

Only a `vX.Y.Z` tag can publish a release, and only while the
[release hold](#release-hold) is lifted. The signed job, `publish`, also runs
for a manual run on `main` with `draft_test_build=true`, whether or not
releases are held. That run only uploads a
[draft test build](#draft-test-builds). In both cases all three checks must
pass first, in the same run. The job builds, signs and verifies the ARM64 APK,
then publishes the release or uploads the draft, all on one runner. The
keystore and credentials come from encrypted repository secrets during
preparation and signing. A private local backup is recorded in
`distribution-signing.json`. CI verifies the package ID, version code and name,
certificate fingerprint, ABI, shell and notice assets, ZIP alignment and
each native library's 16 KiB ELF load segments.

Either way the job uploads `filexplorer-arm64-v8a.apk`, `SHA256SUMS` and the
verification reports directly from its local `distribution/` directory to the
GitHub release. The signed APK never uses Actions artifact storage.

### Versions

`versionCode` and `versionName` are literal values in `defaultConfig` in
`app/build.gradle.kts`, and nowhere else. F-Droid and `tools/ci` read them as
text, so keep them plain. Building a release tag gives the version that was
released. [ADR 0024](adr/0024-commit-the-release-version.md) gives the reasons.

| Build | Version code | Version name |
|---|---|---|
| Release | committed, a multiple of 1000 | `X.Y.Z`, as committed |
| Draft test build, before the first `vX.Y.Z` release | `100000 + run_number × 100 + run_attempt` | `X.Y.Z-test.<code>`, before `X.Y.Z` |
| Draft test build, after a release | that release's code plus 1 to 999 | `X.Y.Z+test.<code>`, after `X.Y.Z` |
| Debug | as committed | `X.Y.Z-dev` |

`tools/ci/release_version_guard.py` chooses and checks the version before
anything is built. Each build must be newer than every release and test build
before it. A release must therefore install over all earlier test builds.

### Make a release

1. On a branch, raise `versionCode` to the next multiple of 1000 and set
   `versionName` in `app/build.gradle.kts`. The first release uses the values
   already there.
2. Name the section in `CHANGELOG.md` `## [X.Y.Z]`. For longer release notes,
   write `docs/releases/vX.Y.Z.md`, which is used instead. Neither may contain
   `TODO(`. CI adds the link to the source.
3. If the store listing is in use, write
   `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`, at most 500
   characters.
4. Merge to `main` with a merge commit. Try a
   [draft test build](#draft-test-builds) on a phone.
5. In a full clone, check out the commit to release and check it:

   ```bash
   git fetch origin --tags
   gh api --paginate "repos/muntedcrocodile/filexplorer/releases?per_page=100" > /tmp/releases.json
   python3 tools/ci/release_version_guard.py release vX.Y.Z /tmp/releases.json
   python3 tools/ci/release_notes.py vX.Y.Z "$(git rev-parse HEAD)"
   ```

6. Check that the [release hold](#release-hold) is lifted. Tag that commit and
   push only the tag: `git tag vX.Y.Z && git push origin vX.Y.Z`.
7. When the run finishes, check that the release is marked "Latest" and that
   the APK matches `SHA256SUMS`.

If the run fails, nothing is published. Re-run it for a passing fault. If the
code must change, delete the tag, fix `main` and tag the new commit with the
same version. If the upload stopped halfway, delete the draft release first.

Once a release is published, never move or delete its tag, delete the release
or reuse its version. Release a new version instead. If a tag is lost, push it
to the same commit again and publish the draft that GitHub made of the release.

For an urgent fix without the unreleased work on `main`, branch from the last
release tag, commit the fix and the new version there, merge that branch to
`main` with a merge commit, and tag the branch's last commit. This works only
from the newest release, because versions never go backwards.

### Release hold

Releases are held until the repository is public. Publishing requires the
repository variable `PUBLISH_RELEASES` to be `true`. The variable is unset, so
a release tag still runs all three checks but skips the signed job. The
hold does not stop draft test builds, which use the release key whatever the
variable is. Existing releases stay available to collaborators; the
latest is `main-103801`. Test APKs are shared privately with collaborators
in the meantime, as [draft test builds](#draft-test-builds).

Only the owner sets the variable, after making the repository public. Under
**Settings → Secrets and variables → Actions → Variables**, add a repository
variable named `PUBLISH_RELEASES` with the value `true`, or run
`gh variable set PUBLISH_RELEASES --body true --repo muntedcrocodile/filexplorer`.
Lifting the hold publishes nothing by itself. The next release tag publishes,
and so does re-running all jobs of a held tag's run. Delete the variable to
hold releases again.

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

Before the first `vX.Y.Z` release, the version code comes from the run
number. It must stay below the committed code, which run 1000 would reach. To
build again, start a new run rather than re-running an older one.

After that, the version code is the last published release's code plus the
number of commits on `main` since its tag. A merged pull request counts once.
A commit has one test build: a second one is refused, so download the first.
After 999 commits, publish a release before building again. A tag without a
published release changes nothing.

The job keeps the two test drafts with the highest version codes and
deletes older ones. The kept drafts include the highest code, which every
later build must exceed. Don't delete or publish test drafts by hand.

The `test-` and `v<number>` tag names are reserved for this workflow. A
release or draft named `test-latest`, or a draft named `vX.Y.Z`, stops both
releases and test builds until it is removed. The guard names the tag in the
job log.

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
