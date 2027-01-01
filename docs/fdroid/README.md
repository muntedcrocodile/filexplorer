# F-Droid readiness

FileXplorer is not on F-Droid and has not been submitted. This page records what it
still needs, with evidence, and [a draft recipe](dev.muntedcrocodile.filexplorer.yml)
for F-Droid's `fdroiddata` repository. Store texts and images are in
[`fastlane/`](../../fastlane/README.md).

**The source is prepared for F-Droid, but nobody has built it with F-Droid's tools yet.** Two
policy questions come first: how long the project has been developed in public, and
F-Droid's undecided position on AI-assisted code.

"Expected" below means read from the source or from F-Droid's documentation, not proven by a build.

## What was checked

| Check | Result |
|---|---|
| F-Droid's source scanner (`fdroidserver` 2.4.2) | 0 fatal problems, on a commit from before the first release. Repeat it on the release tag |
| Same scan with the ncurses archive already downloaded | 1 fatal problem; the recipe ignores that file |
| Upstream downloads of the build scripts | all match the SHA-256 values in the source |
| F-Droid's version parser on the committed version | **not run**; expected to read it |
| Draft recipe | valid YAML only. **Not built**, and not checked with `fdroid lint` |
| Unsigned release build | **not built** with F-Droid's tools |
| Two builds of the same commit compared | **not built** |

F-Droid facts come from its documentation, the `fdroidserver` source and existing recipes
in `fdroiddata`, all read in December 2026.

## Policy

### Public development

The [inclusion policy](https://f-droid.org/docs/Inclusion_Policy/) says an app "should
have been actively developed for at least 6 months in public". The exceptions are proven
users, an author who already maintains apps on F-Droid, or an app for a single event.
This repository is new, so the rule is not met yet.

### AI-assisted code

Parts of this app were written with AI tools.

- F-Droid has no adopted rule. A proposal to
  [label apps that use AI](https://gitlab.com/fdroid/admin/-/issues/641) and an
  [interim policy on generative AI](https://gitlab.com/fdroid/admin/-/issues/699), which
  excludes apps from its scope, are both open. Check them again before submitting.
- IzzyOnDroid has decided against it. See [IzzyOnDroid](#izzyondroid).

Say plainly in any submission that AI tools were used.

### Licence and dependencies

The app is AGPL-3.0-or-later. Every runtime library is listed with its licence in the
[notices index](../../app/src/main/assets/notices/index.json), and the build fails if one is
missing. None of them is a Google Play Services, Firebase, advertising or analytics library.

The Sora Editor library (LGPL) is modified: the build replaces one of its classes with our own.
[ADR 0017](../adr/0017-distribute-sora-editor-with-corresponding-source.md) covers its source and
how to rebuild the app with a changed copy.

### Application ID

F-Droid advises an ID based on a domain the developer owns. Confirm that before submitting: the
ID `dev.muntedcrocodile.filexplorer` cannot change without making it a different app.

### Permissions

The policy has no rule against `MANAGE_EXTERNAL_STORAGE` or a `specialUse` foreground
service. F-Droid lists permissions to users, and reviewers may ask about them:

- `MANAGE_EXTERNAL_STORAGE`: browsing and managing shared storage is the app's purpose.
  Single folders can be added through the document picker instead.
- `FOREGROUND_SERVICE_SPECIAL_USE`: keeps terminal sessions open while the user is in
  another app. The reason is declared in the
  [manifest](../../app/src/main/AndroidManifest.xml).
- `FOREGROUND_SERVICE_DATA_SYNC`: file jobs.
- `ACCESS_LOCAL_NETWORK`: servers on the user's own network, on Android 17 and later. The app
  asks only after a tap that needs it: opening or testing such a connection, its bookmark, Retry
  in its tab, or Resume on a job that waits for it.
- `WAKE_LOCK`: keeps the processor awake while a file job is working.

### Anti-features

None appears to apply. F-Droid decides. See its [list](https://f-droid.org/docs/Anti-Features/).

| Anti-feature | Why not |
|---|---|
| Ads, Tracking | No advertising, analytics, crash reporting or update check |
| NonFreeNet, TetheredNet | Connects only to SFTP, SMB and WebDAV servers the user adds; all three are open to any server |
| NonFreeDep, NonFreeAdd | Needs no other app and promotes none |
| NonFreeAssets | The app icon is part of this project. The other icons are Material icons under Apache-2.0 |
| DisabledAlgorithm | RSA-4096 key, APK signature schemes v2 and v3 |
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
| Compile SDK | `android-37.0` | Available; used by existing recipes |
| Build tools | 36.0.0 | Available; used by existing recipes |
| NDK | 29.0.14206865 | Available; used by existing recipes |
| CMake | 3.22.1 | Available; used by existing recipes |
| JDK | 17 in CI | [21 and 25 from Debian 13, 17 from Debian 12](https://f-droid.org/docs/Reproducible_Builds/). 17 may disappear later |

Nothing here needs a newer build server. The recipe installs JDK 17 to match CI. Moving CI to
JDK 21 would remove that step and the risk of losing JDK 17.

### Repositories and prebuilt files

- [`settings.gradle.kts`](../../settings.gradle.kts) uses Google Maven, Maven Central and the
  Gradle plugin portal, and refuses repositories added elsewhere. F-Droid accepts all three.
- The tree holds two binary files apart from images. F-Droid deletes `gradle-wrapper.jar` and uses its own Gradle.
  `header-encrypted.7z` is a test fixture that the scanner does not flag.
- The release APK has six native libraries. Five are compiled from source: `libfilexplorer_pty.so`,
  fish, atuin, PRoot and its loader. The sixth, `libandroidx.graphics.path.so`, is prebuilt by Google in an Apache-2.0 AndroidX library from Google Maven, which the policy allows.
- Gradle checks every dependency against
  [`verification-metadata.xml`](../../gradle/verification-metadata.xml). This also applies on F-Droid.

### fish, atuin and the Linux system

[ADR-0029](../adr/0029-package-fish-atuin-and-a-small-linux.md) describes them. All are compiled from
source, and `system.tar` in the APK holds only programs that this build compiled. Points for a reviewer:

- **Rust** comes as the Rust project's own pinned archives. F-Droid recipes usually call `rustup`
  instead. If that is required, `fetch_rust.py` can be replaced by a `rustup` call for the same version.
- **Crates** are downloaded by cargo during the build and checked against the lock files.
- **Time.** See [the packaged shell](../development.md#the-packaged-shell). It may need a longer time limit.
- **`apk` in the Linux terminal** downloads programs from Alpine Linux when the user asks for it.
  Alpine's main and community repositories hold free software only. `recommended-install` can also
  download Bun from its GitHub releases, after a question. A reviewer may ask for an anti-feature.
- **Not tried:** F-Droid's tools, scanner and build server with any of this.

### Source archives

Every build script downloads its archives from their own sites and checks the SHA-256. F-Droid needs
no file from this project's releases. The terminal's own C code is built with CMake and needs nothing extra.

**Network access.** F-Droid's build is not offline: Gradle fetches its dependencies during it,
and existing recipes download archives and check them with `sha256sum`. Two rules still matter.
[`prebuild`](https://f-droid.org/docs/Build_Metadata_Reference/#build_prebuild) must not
compile anything, and the source scan runs after it.

**What the recipe does.** It runs the scripts with `--fetch` in `prebuild`, so the archives are
scanned and kept in F-Droid's source archive. The scanner rejects any `.gz` file, so the download
folder needs a `scanignore` entry. It holds source code and the Rust compiler. Compiling then happens
in the Gradle step.

**Host tools.** The scripts need Python 3.12 or later, GCC, make, binutils, awk, perl, patch, git
and fakeroot. The recipe installs the ones a minimal Debian 13 lacks. This list is **not built**, so
expect corrections.

### Release build without our key

F-Droid builds an unsigned APK and signs it afterwards. A release build here stops without a signing
key unless it is run with `-PunsignedRelease=true`. The recipe passes that property. Our own release
workflow builds the same way and signs in a separate job.

## Versions

The version code and name are literals in [`app/build.gradle.kts`](../../app/build.gradle.kts), and
the current release is 1.0.0 with code `1000000`. A release starts with a manual run on `main`.
Publishing the result creates the tag `vX.Y.Z` on the commit that was built. The recipe follows those tags, and F-Droid is expected to read
the version from the tagged source without help. Both numbers go up with every release.
[ADR 0024](../adr/0024-commit-the-release-version.md) gives the reasons.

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

Only one pair of builds has been compared so far, from two machines: the APK of 1.0.0 and a test build of the
same sources with another application ID. Apart from that ID and the Git information, only fish
differed. The known causes of differences are:

| Cause | State | Left to do | Size |
|---|---|---|---|
| Version | Literal in the source | Nothing | |
| Build paths in fish, atuin, PRoot and the Linux system | Paths are mapped, and the build stops if its own path is in a program. Two builds of fish and of the Linux system in different folders were identical | Compare on F-Droid's server | S |
| Order of the C files in fish | A patch sorts them. Two builds with opposite orders of the files were identical | Compare on F-Droid's server | S |
| Build path, build ID and debug data in the terminal library | Paths are mapped, the build ID is off, and `:app` names the NDK that strips it. The release checks look for leftovers | Expected fixed. Compare | S |
| Dependency list in the signing block | Turned off. The release checks reject it | Expected fixed | |
| JDK version | CI uses 17; F-Droid defaults to a newer one | Same major version on both sides. The recipe installs 17 | S |
| Platform revision | `platform-37.0` has two published revisions | Record and match the revision | S |
| Baseline profile | Libraries bring profiles, which the build packages. F-Droid lists them as sometimes unstable | Compare first; turn the task off if it differs | S |
| R8 and resource shrinking | Both are on. F-Droid lists rare differences | Compare on machines with different core counts | S to L |
| Signature padding | F-Droid documents trouble with newer `apksigner` versions; its [issue](https://gitlab.com/fdroid/fdroiddata/-/issues/3299) is closed. We sign with version 36 and `--alignment-preserved true` | Test signature copying on the first attempt | S |

ZIP timestamps and the Git revision in the APK are not expected to differ: the Android Gradle plugin
fixes the first, and the second is the same for the same commit. The compiled terminfo entry is checked
against a committed hash.

## IzzyOnDroid

[IzzyOnDroid](https://izzyondroid.org/docs/general/AppInclusionPolicy/) publishes the developer's own
signed APK from GitHub releases. It needs no recipe, the signature stays ours, and the APK is
expected to be well under its 30 MB guide. Technically this is much less work than F-Droid.

It is unlikely to accept FileXplorer. Its policy opposes apps "fully or in part created by generative AI
tools", asks for code free of LLM output, and says such requests "will most likely be rejected". Do not
plan around it unless that policy changes. If it is ever tried, disclose the AI use.

Until then, GitHub releases with [Obtainium](../../README.md#install) are the low-effort route.

## What is still needed, in order

S, M and L are relative sizes.

| # | Work | Size | Depends on |
|---|---|---|---|
| 1 | Publish a release with the current build, tagged `v1.0.0`: done on 28 December 2026 | S | |
| 2 | Add screenshots | S | |
| 3 | Build the recipe in F-Droid's container, run `fdroid lint`, and scan the source and the APK | M | 1 |
| 4 | Build one commit twice on different machines, compare with `diffoscope`, fix what differs | M to L | 1 |
| 5 | Choose who signs F-Droid's copy | S | 4 |
| 6 | Meet or be excused from the public development rule | L | 1 |
| 7 | Check F-Droid's position on AI-assisted apps and decide whether to submit | S | 6 |
| 8 | Confirm the domain behind the application ID, and the author name for the listing. The draft uses the GitHub account name and no email address | S | |
| 9 | Fill in the recipe and open the merge request | S | all above |

Item 4 can wait if F-Droid's own signature is chosen. Items 5 to 9 are the maintainer's.
