# F-Droid readiness

FileXplorer is not on F-Droid and has not been submitted. This page records what stands
in the way, with evidence, and [a draft recipe](dev.muntedcrocodile.filexplorer.yml)
for F-Droid's `fdroiddata` repository. Store texts and images are in
[`fastlane/`](../../fastlane/README.md).

**The app itself fits F-Droid's rules. Its versioning and its release build do not yet.**
Two policy questions come before the technical work: how long the project has been
developed in public, and F-Droid's undecided position on AI-assisted code.

## What was checked

| Check | Result |
|---|---|
| F-Droid's source scanner (`fdroidserver` 2.4.2) on an earlier commit | 0 fatal problems |
| Same scan with the ncurses archive already downloaded | 1 fatal problem; the recipe ignores that file |
| F-Droid's version parser on `app/build.gradle.kts` | finds the package name, no version code or name |
| Contents of the signed release APK `main-103801` | see [reproducible builds](#reproducible-builds) |
| zsh and ncurses upstream downloads | both match the SHA-256 values in the source |
| Draft recipe | valid YAML only. **Not built**, and not checked with `fdroid lint` |
| Two builds of the same commit compared | **not built** |

F-Droid facts come from its documentation, the `fdroidserver` source and existing recipes
in `fdroiddata`, all read in December 2026.

## Policy

### Public development

The [inclusion policy](https://f-droid.org/docs/Inclusion_Policy/) says an app "should
have been actively developed for at least 6 months in public". The exceptions are proven
users, an author who already maintains apps on F-Droid, or an app for a single event.
The first commit here is from November 2026 and the repository has been private since
then, so this rule is not met. The time in public starts when the repository opens.

### AI-assisted code

Many commits in this repository name an AI model as co-author.

- F-Droid has no adopted rule. A proposal to
  [label apps that use AI](https://gitlab.com/fdroid/admin/-/issues/641) and an
  [interim policy on generative AI](https://gitlab.com/fdroid/admin/-/issues/699), which
  excludes apps from its scope, are both open. Check them again before submitting.
- IzzyOnDroid has decided against it. See [IzzyOnDroid](#izzyondroid).

Say plainly in any submission that AI tools were used. The commit history shows it.

### Licence and dependencies

The app is AGPL-3.0-or-later. Every runtime library is listed with its licence in the
[notices index](../../app/src/main/assets/notices/index.json), and the build fails if one is
missing. None of them is a Google Play Services, Firebase, advertising or analytics library.

### Application ID

F-Droid advises an ID based on a domain the developer owns.
`TODO(owner): confirm whether muntedcrocodile.dev is yours.` The ID cannot change without
making it a different app.

### Permissions

The policy has no rule against `MANAGE_EXTERNAL_STORAGE` or a `specialUse` foreground
service. F-Droid lists permissions to users, and reviewers may ask about them:

- `MANAGE_EXTERNAL_STORAGE`: browsing and managing shared storage is the app's purpose.
  Single folders can be added through the document picker instead.
- `FOREGROUND_SERVICE_SPECIAL_USE`: keeps terminal sessions open while the user is in
  another app. The reason is declared in the
  [manifest](../../app/src/main/AndroidManifest.xml).
- `FOREGROUND_SERVICE_DATA_SYNC`: file jobs.

### Anti-features

None appears to apply. F-Droid decides. See its [list](https://f-droid.org/docs/Anti-Features/).

| Anti-feature | Why not |
|---|---|
| Ads, Tracking | No advertising, analytics, crash reporting or update check |
| NonFreeNet, TetheredNet | Connects only to SFTP, SMB and WebDAV servers the user adds; all three are open to any server |
| NonFreeDep, NonFreeAdd | Needs no other app and promotes none |
| NonFreeAssets | The icon is part of this project; no other artwork |
| DisabledAlgorithm | Signed with RSA-4096 and SHA-256 |
| KnownVuln | None known. F-Droid's APK scan was not run here |

### Google Play

Play is not a target. It would need an approved
[all files access declaration](https://support.google.com/googleplay/android-developer/answer/10467955),
for which file managers are a permitted use, and a
[declaration for each foreground service type](https://support.google.com/googleplay/android-developer/answer/13392821),
including `specialUse`.

## Building on F-Droid

### Toolchain

| Component | FileXplorer | F-Droid |
|---|---|---|
| Gradle | 9.5.1 | Its [checksum log](https://gitlab.com/fdroid/gradle-transparency-log) lists the same SHA-256 as our wrapper |
| Android Gradle plugin, Kotlin | 9.2.1, 2.4.21 | Downloaded from Google Maven and Maven Central |
| Platform | `android-37.0` | Available; used by existing recipes |
| Build tools | 36.0.0 | Available; used by existing recipes |
| NDK | 29.0.14206865 | Available; used by existing recipes |
| CMake | 3.22.1 | Available; used by existing recipes |
| JDK | 17 in CI | [21 and 25 from Debian 13, 17 from Debian 12](https://f-droid.org/docs/Reproducible_Builds/). 17 may disappear later |

Nothing here needs a newer build server. The recipe installs JDK 17 to match CI. Moving CI to
JDK 21 would remove that step and the risk of losing JDK 17.

### Repositories and prebuilt files

- [`settings.gradle.kts`](../../settings.gradle.kts) uses Google Maven, Maven Central and the
  Gradle plugin portal, and refuses repositories added elsewhere. F-Droid accepts all three.
- The tree holds two binary files. F-Droid deletes `gradle-wrapper.jar` and uses its own Gradle.
  `header-encrypted.7z` is a test fixture that the scanner does not flag.
- The release APK has three native libraries. Two are compiled from source:
  `libfilexplorer_pty.so` and `libfilexplorer_zsh.so`. The third, `libandroidx.graphics.path.so`,
  is prebuilt by Google in an Apache-2.0 AndroidX library from Google Maven, which the policy allows.
- Gradle checks every dependency against
  [`verification-metadata.xml`](../../gradle/verification-metadata.xml). This also applies on F-Droid.

### zsh and ncurses

[`build_zsh.py`](../../shell-runtime/tools/build_zsh.py) builds unmodified zsh 5.9.2 and
ncurses 6.6 with the NDK. Gradle runs it before packaging. The terminal's own C code is built
with CMake and needs nothing extra.

**Where the sources come from.** CI first tries a `build-sources-v1` release in this
repository, then upstream. `build_zsh.py` itself knows only the upstream addresses
(zsh.org and invisible-island.net) and always checks the SHA-256. F-Droid therefore does
not need our release. Both upstream downloads worked and matched when checked.

**Network access.** F-Droid's build is not offline: Gradle fetches its dependencies during it,
and existing recipes download archives and check them with `sha256sum`. Two rules still matter.
[`prebuild`](https://f-droid.org/docs/Build_Metadata_Reference/#build_prebuild) must not
compile anything, and the source scan runs after it.

**What the recipe does.** It runs `build_zsh.py --fetch` in `prebuild`, so the archives are
scanned and kept in F-Droid's source archive. The scanner rejects any `.gz` file, so
`ncurses-6.6.tar.gz` needs a `scanignore` entry. It is source code, which is the reason to give
the reviewer. Compiling then happens in the Gradle step.

**If a reviewer objects**, use Git sources instead. `fdroiddata` already has an `ncurses`
source library. zsh would need a new one, plus autoconf, because its repository has no
generated `configure` script.

**Host tools.** The script needs Python 3.12 or later, GCC, make, binutils and awk. The recipe
installs the ones a minimal Debian 13 lacks. This list is **not built**, so expect corrections.

### Release build without our key

`requireReleaseSigning` in [`app/build.gradle.kts`](../../app/build.gradle.kts) stops every release
build that has no signing key. F-Droid builds unsigned and signs afterwards, so its build would fail.
The recipe deletes the line that adds the check. A better fix is in our source: a Gradle property,
such as `-PunsignedRelease=true`, that skips the check on purpose.

## Versions

CI sets the version code to `100000 + run number × 100 + attempt`. The source defaults to
version code `1` and name `0.2.0-dev`. A tag therefore does not say which version it is, and
building it again gives a different one. F-Droid needs a tag whose source has a fixed version.
Any scheme must stay above `103801`, the last release, so that existing installs can update.

| Option | How | For | Against |
|---|---|---|---|
| **A. Commit the version** | Literal version code and name in `app/build.gradle.kts`; tag `vX.Y.Z` | One source of truth. F-Droid reads it without help. Anyone can rebuild a tag | A release needs a commit. Test builds need their own rule |
| B. Put the code in the tag | Tags such as `main-103801`; the recipe reads the code from the tag and edits the source | Little change for us | The source still says `1`. Every rebuild needs the same edit. Each push to `main` would look like a release |
| C. Count commits | `200000 + git rev-list --count HEAD` | No release commit | A shallow clone silently gives a wrong code. F-Droid cannot read it from the source |

**Recommended: A.**

- Start at version code `200000` and add `1000` for each release. The run-number scheme reaches
  `200000` only at run 1000, so no earlier build is higher.
- CI builds a release only from a `vX.Y.Z` tag and fails if the tag and the committed name differ.
- A test build uses the committed code plus the number of commits since the last release tag, from
  1 to 999. It installs over that release, and the next release installs over it.
- The environment variables remain only for test builds.
- `verify-release.sh`, `release_version_guard.py` and the release job need matching changes, because
  they expect `main-<code>` tags.

Under the current scheme, test builds would stay near `104000` and could not install over a `200000`
release, so change both together.

## Signing

Android updates an app only if the new APK has the same signature. Our certificate's SHA-256 is in
[`distribution-signing.json`](../../distribution-signing.json).

| | F-Droid signs | We sign, F-Droid verifies |
|---|---|---|
| Needs | Nothing from us | A byte-identical rebuild of every release |
| Recipe | Default | `Binaries` and `AllowedAPKSigningKeys` |
| If a rebuild differs | Not affected | F-Droid skips that version |
| Moving between F-Droid and GitHub | Must uninstall first | Works as a normal update |

Moving between differently signed copies means uninstalling, and that deletes the app's data:
settings, bookmarks, connections, saved passwords, editor drafts and the job list. Android backup is
off (`allowBackup="false"`), so nothing brings it back. Files in shared storage are not affected.

The choice is hard to reverse, because people who installed an F-Droid-signed copy would have to
reinstall. **Recommended: aim for our signature, and make builds reproducible before the first
submission.** F-Droid can also [publish both](https://f-droid.org/docs/Reproducible_Builds/), but that
still needs reproducible builds.

### Reproducible builds

No one has yet compared two builds of the same commit. These differences are visible in the
`main-103801` APK or in the source:

| Cause | Evidence | Fix | Size |
|---|---|---|---|
| Version from the CI run | `app/build.gradle.kts`, CI | Option A above | M |
| Build path in zsh | The CI checkout path, ending in `prefix/share/terminfo`, is in `libfilexplorer_zsh.so` | Configure ncurses with a fixed prefix and install with `DESTDIR` | S |
| Build path in the terminal library | `libfilexplorer_pty.so` has debug sections, source paths and a build ID. The CI log says "Unable to strip" it | Set `ndkVersion` in `:app`; add `-ffile-prefix-map` and `--build-id=none` in CMake | S |
| Dependency block in the signature | Signing block `0x504b4453` is present. F-Droid's APK scanner counts it as a problem | `dependenciesInfo { includeInApk = false }` | S |
| JDK version | CI uses 17; F-Droid defaults to a newer one | Same major version on both sides | S |
| Platform revision | `platform-37.0` has two published revisions | Record and match the revision | S |
| Baseline profile | `assets/dexopt/baseline.prof` is present. F-Droid lists it as sometimes unstable | Compare first; turn the task off if it differs | S |
| R8 and resource shrinking | Both are on. F-Droid lists rare differences | Compare on machines with different core counts | S to L |
| Signature padding | F-Droid documents trouble with newer `apksigner` versions; its [issue](https://gitlab.com/fdroid/fdroiddata/-/issues/3299) is closed | Test signature copying on the first attempt | S |

Not a problem: ZIP timestamps are fixed at 1981-01-01, and the Git revision in the APK is the same for
the same commit. The compiled terminfo entry is checked against a committed hash.

## IzzyOnDroid

[IzzyOnDroid](https://izzyondroid.org/docs/general/AppInclusionPolicy/) publishes the developer's own
signed APK from GitHub releases. It needs no recipe, the signature stays ours, and the 13.5 MB APK is
under its 30 MB guide. Technically this is much less work than F-Droid.

It is unlikely to accept FileXplorer. Its policy opposes apps "fully or in part created by generative AI
tools", asks for code free of LLM output, and says such requests "will most likely be rejected". Do not
plan around it unless that policy changes. If it is ever tried, disclose the AI use.

Until then, GitHub releases with [Obtainium](../../README.md#install) are the low-effort route.

## Blockers, in order

S, M and L are relative sizes.

| # | Work | Size | Depends on |
|---|---|---|---|
| 1 | Open the repository to the public | S, owner | |
| 2 | Commit the version and release from `vX.Y.Z` tags | M | |
| 3 | Allow an unsigned release build | S | |
| 4 | Leave the dependency block out of the APK | S | |
| 5 | Remove build paths from both native libraries | S | |
| 6 | Build one commit twice on different machines, compare with `diffoscope`, fix what differs | M to L | 2, 4, 5 |
| 7 | Add screenshots and a changelog named after the version code | S | 2 |
| 8 | Build the recipe in F-Droid's container, run `fdroid lint`, and scan the APK | M | 1, 2, 3 |
| 9 | Meet or be excused from the public development rule | L, owner | 1 |
| 10 | Tag a release, fill in the recipe, open the merge request | S, owner | all above |

Items 4 to 6 can wait if F-Droid's own signature is chosen.

### Only the owner can

- make the repository public;
- choose who signs F-Droid's copy;
- choose the version scheme and the first public version number;
- decide whether to submit given the AI policies, and how to describe the AI use;
- confirm the domain behind the application ID;
- choose an author name or contact for the listing. `TODO(owner): the draft uses the GitHub account
  name and no email address`;
- open the merge request and answer reviewers.
