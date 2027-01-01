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
| `:shell-runtime` | Packages the programs of the local terminal, built by the scripts in `shell-runtime/tools`. |

## The packaged shell

[ADR-0029](adr/0029-package-fish-atuin-and-a-small-linux.md) says what the app packages and why. Gradle
runs three scripts before it builds `:shell-runtime`. Each builds only what is missing or out of
date, and an interrupted build can be started again.

| Script | Builds | Result in `shell-runtime/build` |
|---|---|---|
| `build_terminfo.py` | The description of our terminal (terminfo) | `terminfo` |
| `build_fish.py` | fish and atuin, with the Rust that `fetch_rust.py` installs into `rust` | `fish`, `atuin` |
| `build_linux.py` | PRoot, and the Linux system with `build_image.py` | `linux`, `image` |

The emulator build has only the first and fish.

All sources are pinned by SHA-256 and land in `downloads`. cargo keeps the locked crates in `cargo`.
Rust doesn't have to be installed. `--fetch` only downloads. This machine needs GCC, make, perl,
patch, bash, git and `fakeroot`, and about 6 GB of space during the build.

On a machine with seven cores, a clean build of fish and atuin took 23 minutes and one of the Linux system 8 to 10.
Two builds of the Linux system in different folders gave the same bytes.

To start again from nothing, delete `shell-runtime/build`. To build the shell programs for this
machine and test them, see [the terminal's README](../terminal/README.md#local-directory-synchronisation).

A release has to offer the source of these programs. The release workflow packs it from the released
commit into `filexplorer-terminal-sources.tar`, about 180 MB, and attaches it to the draft. To make the
same file by hand:

```bash
python3 shell-runtime/tools/collect_sources.py filexplorer-terminal-sources.tar
```

The build collects most licence texts itself. Some are inside a source file or a folder that it does
not look at. Those are in `app/src/main/assets/notices/`: `fish-*`, `atuin-*`, `apk-tools-*`, `busybox-*`,
`musl-*` and `netbase-*`. Compare them with the new source when you update a program. They are kept outside
`shell-runtime`, because a change of its scripts builds the programs again, and a new Linux system
replaces the one that people have installed.

### Programs in CI

The setup action in `tools/ci/setup` runs the same scripts and keeps the results in a cache. The key
is made of the checksums of the scripts, patches, own C files and the terminal description, with the
NDK and compiler version. There is no fallback to another key, so changed inputs always mean a new
build. A release never uses the cache. ncurses comes from this repository's `build-sources-v1`
release, or from its own site if it is not there. Everything else comes from where its script says.

The first run after a change of these files takes about an hour longer, and so does every release.

## The modified Sora Editor

FileXplorer replaces one class of Sora Editor, `io.github.rosemoe.sora.util.Numbers`, with
[its own version](../app/src/main/java/io/github/rosemoe/sora/util/Numbers.java). After Gradle
has verified the downloaded AAR, `StripSoraNumbers` in `buildSrc` removes the original class.
The replacement is compiled with the app under the same name, so Sora's compiled code calls it.

The build fails if the original class is missing, present twice or changed, for example after a
Sora update. Check that the replacement still does what the new version needs, then update the
SHA-256 in [SoraNumbers.java](../buildSrc/src/main/java/dev/muntedcrocodile/filexplorer/buildlogic/SoraNumbers.java).
Do not copy from the original class.

`assemble` also runs `verify<Variant>SoraNumbers`, which checks every class that goes into the
APK. Release verification checks the finished APK, and you can check any APK yourself:

```bash
python3 tools/ci/verify_sora_numbers.py app/build/outputs/apk/debug/app-debug.apk
```

## Licences of packages

Everything that is part of the app must be compatible with GPL 3.0. The build stops when a library has no
entry in [index.json](../app/src/main/assets/notices/index.json), or when a licence does not fit. The second
check is [check_licences.py](../tools/ci/check_licences.py). It also covers the Rust crates in fish and
atuin, and the packages in the Linux system. A program and all libraries that it loads must fit together:
either all fit GPL 3.0, or all fit GPL 2.0 only. The licences that fit are in
[licences.json](../tools/ci/licences.json).

When you add a package:

1. Read the licence in its source, also in the headers of single files. The metadata can be wrong. Look for
   code that was copied from elsewhere.
2. Add an entry to `index.json`. `licence` is an [SPDX expression](https://spdx.org/licenses/) for everything
   in the package. For terms without an SPDX name, write `LicenseRef-` and a name, and add it to
   `licences.json`. `separate` is only for programs that the app starts, never for a library.
   For a package of the Linux system, add what its own metadata leaves out to `licences.json`.
3. Add the licence texts and notices that it asks for, and name them in the entry.

If the licence does not fit, use another package or leave the part out. The exceptions in `licences.json` are
decisions of the maintainer: for a program with a library that it loads, or for one licence inside one package.
The build also stops when one of them is no longer needed.

## The modified Bouncy Castle

FileXplorer leaves eight parts out of Bouncy Castle's provider library, `bcprov`. The app uses none of
them. For PhotonBeetle, Elephant, GIFT-COFB, Kupyna and Streebog we found no licence for the code
that they follow. The code that ZUC follows has no licence that we can use. Kalyna names a source
without a licence. One of its authors published a similar version under the MIT licence later, but we
could not show that it covers this code. The licence of BIKE, a post-quantum method, permits its use "for
BIKE", and it is not clear whether that is a limit. The classes of each part are
listed in [bouncy-castle-removed.txt](../buildSrc/src/main/resources/bouncy-castle-removed.txt).

After Gradle has verified the downloaded library, `StripBouncyCastle` in `buildSrc` removes the classes
and the library's signature, which no longer matches. In `:app`, the changed library is the only one
that Gradle can offer as a JAR, so unit tests, debug builds and release builds all get it.

Some names stay behind. None of the app's code reaches them:

- The provider still registers Streebog, and asking for it gives `NoSuchAlgorithmException`.
- `BcDefaultDigestProvider` in `bcpkix` can still create the two Streebog digests, which gives
  `NoClassDefFoundError`. Its helper classes stay, because without them none of its other digests would
  work. R8 has a `-dontwarn` rule for exactly these two digests, so it reports any other use.
- Bouncy Castle asks whether a cipher is a `DSTU7624Engine`, Kalyna's class, before it uses AES in CTR,
  GCM or CCM mode. So the app has
  [an empty class with that name](../app/src/main/java/org/bouncycastle/crypto/engines/DSTU7624Engine.java).
  The question is always answered with no. Without the class, SSH connections would fail.
- The provider lists the key types of all post-quantum methods when it starts. For BIKE that needs a few
  small classes of Bouncy Castle's own, which hold sizes and keys. They stay. They create a `BIKEEngine`,
  so there is [an empty class with that name](../app/src/main/java/org/bouncycastle/pqc/legacy/bike/BIKEEngine.java) too.
- `ecgost12/KeyFactorySpi` has to stay: the provider creates it when it starts.

`assemble` also runs `verify<Variant>BouncyCastle`, which searches the finished APK. It looks for the
names of the eight parts in any package, and for the number tables that their code needs, which stay
the same when a class gets another name. GIFT-COFB shares its tables with Romulus, which we do ship, and BIKE
has no tables, so only names can find them. Kupyna and Kalyna share theirs too, so if you put one of them back, only names
can find the other. The check also makes sure that the classes with the names of Kalyna and BIKE are ours. Release
verification runs the same check, and you can check any APK yourself:

```bash
python3 tools/ci/verify_bouncy_castle.py app/build/outputs/apk/debug/app-debug.apk
```

The build fails if the downloaded library is not the reviewed one. After a Bouncy Castle update:

1. Look for the eight parts under new names or in new places, also in `bcpkix` and `bcutil`. Compare the
   list of classes with the old version, and correct `bouncy-castle-removed.txt`.
2. Look for new code that follows a source outside Bouncy Castle, and check its licence. Add a notice to
   [BouncyCastle-ports-NOTICE.txt](../app/src/main/assets/notices/BouncyCastle-ports-NOTICE.txt), or add
   a part to the list and to `verify_bouncy_castle.py`.
3. Update the SHA-256 in
   [StripBouncyCastle.java](../buildSrc/src/main/java/dev/muntedcrocodile/filexplorer/buildlogic/StripBouncyCastle.java)
   and the version in the notices, then run the unit tests, which include `BouncyCastleTest`, and
   the server and emulator tests. `MinifiedCryptoTest` starts the provider in the minified app.

To put a part back, delete its section from the list and correct the notices. For Streebog, delete the
two `-dontwarn` rules as well, and for Kalyna and BIKE our class. These tests expect the part to be missing, so they then fail. Take the
part out of them and correct the number of classes:

- `BouncyCastleTest`, a unit test: `removedClassesAreGone` for every part. For Kupyna, ZUC,
  Streebog, Kalyna and BIKE also `removedAlgorithmsAreRefused` and `onlyStreebogIsRegisteredWithoutItsClass`.
- `MinifiedCryptoTest`, on the emulator: for Kupyna, ZUC, Streebog, Kalyna and BIKE.
- `tools/ci/test_verify_bouncy_castle.py`: for every part. Delete the part from `PARTS` in
  `verify_bouncy_castle.py` too.

## Commands

```bash
./gradlew :app:assembleDebug            # debug APK
./gradlew :app:testDebugUnitTest :terminal:testDebugUnitTest
```

To build a release APK, run `./gradlew :app:assembleRelease -PunsignedRelease=true`. It
writes `app/build/outputs/apk/release/app-release-unsigned.apk`, which you can sign with
your own key. This is also how CI builds a release. To let Gradle sign with your key
instead, leave the property out and set `FILEXPLORER_SIGNING_STORE`,
`FILEXPLORER_SIGNING_STORE_PASSWORD`, `FILEXPLORER_SIGNING_ALIAS` and
`FILEXPLORER_SIGNING_KEY_PASSWORD`. CI never sets them.

## CI and releases

`.github/workflows/main-apk.yml` runs on pushes to `main`, pull requests and
manual dispatches. Branch pushes without a PR do not trigger it. A PR update
cancels the previous PR check. Every other run has a group of its own, so none
replaces another.

Name a branch in this repository `pr/<name>`, without a second slash. A ruleset refuses
any other new branch. Branches in forks can have any name.

Three checks run in parallel on standard GitHub-hosted Ubuntu runners.
One runs the host unit and packaging checks. A second runs the Docker protocol
fixtures and tests fish and the Linux system on the runner, with the opt-in JVM suites enabled
and skips treated as failures. A third runs instrumentation on a fresh API 35
x86_64 emulator. `-PfilexplorerSmoke=true` selects only the app's debug-key
`smoke` variant, which inherits release shrinking and uses x86_64 PTY and
shell binaries. It opens an app-private directory, loads a three-line text
file in the editor and waits for a real shell cwd report. This does not
establish ARM64 device or GrapheneOS acceptance.

If a wait in this test times out, the failure message in the job log holds the
text on screen, the terminal text, the end of the app's log and the main
thread's stack. The `smoke-results` artifact adds a picture of the screen and
more of the log. Without Gradle, for example on a phone, the test saves both
files in `Android/media/<application ID>/`. Other apps with access to photos or
files can read that folder, and Android deletes it with the app.

On a phone, the text holds nothing of other apps except the package names of
their windows. The test takes the picture only if FileXplorer or a system dialog
is in front, but the picture can still show the status bar, a notification that
pops up and the keyboard with its suggestions. On the emulator it always takes
the picture.

A PR to `main` that changes only documentation skips these three checks. A
short first job, `changes`, runs `tools/ci/docs_only.py`, which holds the list
of documentation paths: `docs/`, Markdown files in the repository root,
the issue and PR templates and the store text in `fastlane/`. No
build, test or CI script may read those paths, except for the release notes in a
release run. A change to any other file,
including Markdown elsewhere, runs all three checks, as does any failure to
work out what changed. The `changes` job summary gives the reason. GitHub shows
the three as skipped.

The job after them, `checks`, always runs. It passes if all three passed, or if `changes`
found only documentation and all three were skipped. Anything else fails it, including a
cancelled check. It is the one to require for a merge, because GitHub
[counts a skipped job as passed](https://docs.github.com/en/pull-requests/collaborating-with-pull-requests/collaborating-on-repositories-with-code-quality-features/troubleshooting-required-status-checks#handling-skipped-but-required-checks),
whatever the reason. Pushes to `main`, manual runs and PRs to other
branches always run all three, and a release needs all three to have run and
passed.

PRs and manual dispatches build a debug APK, including dispatches on
`main`. Only PRs upload that APK as an optional one-day Actions artifact.
Unit and emulator test reports are also optional one-day uploads on PRs,
pushes to `main` and release runs. An upload quota failure on those runs cannot
mask a failed test or block an otherwise successful release. Other manual runs
use the repository retention default for test reports and fail if a report
upload fails.

A release is a manual run on `main` with the `release` option. Besides the
three checks it runs five jobs:

| Job | What it does | Access |
|---|---|---|
| `version` | Checks that the committed version may be released. | read |
| `release_build` | Packs the source of the terminal's programs from the commit. Builds the unsigned APK with Gradle, without any cache. Checks its version, ABI, shell and notice assets, ZIP alignment and 16 KiB ELF segments. | read |
| `sign` | Checks the APK's SHA-256, package and version, signs it, checks the certificate. | the signing key, no token permissions |
| `publish` | Checks the signature again, that signing changed no file, and the checksum of the source archive. Creates a draft release. | write to the repository |
| `cleanup` | Deletes the two artifacts of the run. | delete artifacts |

The APK passes between jobs as an Actions artifact, and its SHA-256 as a job
output, which other jobs cannot change. A failed upload or download fails the
release. In a public repository any signed-in user can download artifacts while
they exist, although nothing is published:

- The unsigned APK is there from the end of `release_build` until the end of the
  run. That includes the time `sign` waits for the checks and for approval.
- The signed APK is there from the end of `sign` until the end of the run,
  normally some minutes.

`cleanup` deletes both at the end of the run. It is set to run after a failure, a
rejected approval or a cancelled run too. While nobody approves or rejects `sign`, the
run does not end, so `cleanup` waits as well: GitHub fails a job that has waited
[30 days](https://docs.github.com/en/actions/reference/limits) for approval. Both
artifacts expire after one day, whatever happens to the run. Because the artifacts are
gone, "Re-run failed jobs" does not work for a
release. Start a new run.

Start one release at a time. `publish` checks the version again, so an older version that
arrives after a newer one is refused, and so is any release while a draft is waiting. After it
has made its draft it checks that there is no other. If two runs get there together, at least
one of them removes its draft and fails. No release job uses a
[concurrency group](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/control-workflow-concurrency),
because a group's name counts for the whole repository, pull requests included.

### Signing key

The key is stored only as two secrets of the `release` environment,
`FILEXPLORER_KEYSTORE_BASE64` and `FILEXPLORER_KEYSTORE_PASSWORD`. Only the `sign`
job names that environment. It has no checkout, no Gradle, no cache and no script
from the repository or an artifact: its steps are written out in the workflow, and
`apksigner` comes from Google with a pinned SHA-256. The certificate's SHA-256 is in
[`distribution-signing.json`](../distribution-signing.json) and in the workflow.
`tools/ci/test_workflow.py` fails if one of these rules is broken by mistake. It also pins the
SHA-256 of the whole `sign` job and of the values it takes from the top of the workflow, so that
any change to them needs a second, deliberate one.

A pushed tag starts nothing. Otherwise anyone who can push a tag could have any
commit signed, because a tag needs no review and can point anywhere.

The workflow file alone does not protect the key. Someone who can push a branch can
change the workflow on that branch. These repository settings stop that, and must be in
place **before** the secrets are stored and before the first release run. GitHub
[creates a missing environment without any protection](https://docs.github.com/en/actions/how-tos/deploy/configure-and-manage-deployments/manage-environments#creating-an-environment)
when a job names it.

1. **Environment `release`:** under "Deployment branches and tags" choose "Selected
   branches and tags" with one rule, of type branch: `main`. No tag rule, and nothing with a
   wildcard. Add a maintainer as required reviewer, so that each signing waits for approval.
   Leave "Prevent self-review" off if there is only one maintainer.
   Turn off "Allow administrators to bypass configured protection rules".
2. **Secrets:** the two secrets are in the environment only. There is no signing secret at
   repository or organisation level, under any name: every branch could read it.
3. **Ruleset for `main`:** changes only through a pull request, with the check `checks`
   required. It covers `build`, `integration` and `smoke`. Choose GitHub Actions as its expected
   source. Otherwise
   [anyone with write access can report it as passed](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-rulesets/available-rules-for-rulesets#require-status-checks-to-pass-before-merging).
   Force pushes and deletion are blocked, and the bypass list is empty. If anyone else has
   write access, also require an approving review.
4. **Two rulesets for tags `v*`:** one restricts updates and deletions and has an empty bypass
   list, so nobody can move or delete a version tag. The other restricts creation, with only
   the maintainers who publish releases on its bypass list. It takes two, because a bypass
   applies to every rule in a ruleset: in a single one, the publishers could also move and
   delete tags.
5. **Releases:** immutable releases on, so that a published tag and its files cannot change.
6. **Actions:** only actions created by GitHub and the others that the workflow and
   `tools/ci/setup` name may run, and "Require actions to be pinned to a full-length commit
   SHA" is on. Default workflow permissions read-only. GitHub Actions may not create or
   approve pull requests. Approval required for all external contributors. No self-hosted
   runners.

#### Check the settings

Do this before the key is loaded, and again after any change to the settings. Compare each
answer with the comment. An administrator has to run it, because GitHub hides some of these
values from others.

```bash
R=repos/muntedcrocodile/filexplorer
# 1. {"custom_branch_policies":true,"protected_branches":false}, then only: main branch
gh api $R/environments/release --jq .deployment_branch_policy
gh api $R/environments/release/deployment-branch-policies --jq '.branch_policies[] | "\(.name) \(.type)"'
#    a rule "required_reviewers" with only the expected maintainers
gh api $R/environments/release --jq '.protection_rules[] | {type, reviewers: [.reviewers[]?.reviewer.login]}'
#    false: administrators cannot bypass these rules
gh api $R/environments/release --jq .can_admins_bypass
# 2. no signing secret in the repository; in the environment none yet, later only the two
gh secret list
gh secret list --env release
# 3 and 4. three rulesets, each "active":
#    main:                deletion, non_fast_forward, pull_request, required_status_checks; bypass []
#    v* tags, changes:    deletion, update; bypass []
#    v* tags, creation:   creation; bypass only the maintainers who publish
gh api $R/rulesets --jq '.[].id' | while read -r id; do
  gh api "$R/rulesets/$id" --jq '{name, target, enforcement, refs: .conditions.ref_name, rules: [.rules[].type], bypass: .bypass_actors}'
done
#    only "checks", with the integration_id of GitHub Actions (15368)
gh api $R/rules/branches/main --jq '.[] | select(.type == "required_status_checks") | .parameters.required_status_checks'
# 5. true
gh api $R/immutable-releases --jq .enabled
# 6. "allowed_actions":"selected" and "sha_pinning_required":true, then the allowed actions
gh api $R/actions/permissions
gh api $R/actions/permissions/selected-actions
#    "read" and false, then all_external_contributors, then 0 self-hosted runners
gh api $R/actions/permissions/workflow
gh api $R/actions/permissions/fork-pr-contributor-approval
gh api $R/actions/runners --jq .total_count
```

GitHub's API documentation does not describe `can_admins_bypass`. If the answer is not `false`,
or there is none, look at **Settings → Environments → release**: "Allow administrators to bypass
configured protection rules" must be off. It is on by default.

#### Test the environment without a key

This shows that GitHub refuses other branches, while there is nothing to lose. On a new branch,
delete `.github/workflows/main-apk.yml`, so that the usual checks do not run, and add this file as
`.github/workflows/environment-test.yml`. Push the branch and open a pull request from it:

```yaml
name: Environment test
on: [push, pull_request]
permissions: {}
jobs:
  must-be-refused:
    runs-on: ubuntu-24.04
    environment: release
    steps:
      - run: echo 'The environment is NOT protected.'
```

Both runs must fail before their step starts, and the message must say that the branch is not
allowed to deploy to `release`. If a run prints the line or waits for approval, the branch
rule is wrong: reject it, and do not load the key. Afterwards close the pull request and
delete the branch. Never merge it.

#### Load the key

Load it only when the checks and the test above are right. `gh` reads each value from standard
input. Do not use `--body`, which puts the value in the process list and the shell history. The
file with the password holds only the password, on one line.

```bash
base64 -w0 < KEYSTORE.p12 | gh secret set FILEXPLORER_KEYSTORE_BASE64 --env release
gh secret set FILEXPLORER_KEYSTORE_PASSWORD --env release < PASSWORD_FILE
```

#### What remains

What this does not prevent:

- A malicious build dependency cannot reach the key, but it can put its own code in the APK
  before it is signed. The signature shows that the APK came from this workflow, not that
  every dependency is honest. Dependency verification and review are the defence.
- Whoever controls the maintainer's account, or a token with administrator rights, can remove
  every setting above and approve the signing. That includes any automation that uses the
  maintainer's account. Give automation an account or token of its own, without administrator
  rights.
- A pull request runs its own copy of the workflow and of `tools/ci`. It can therefore make its
  checks pass without testing anything. Someone must read every pull request from outside, and
  every change to `.github/` or `tools/ci/`, before it is merged. Never merge automatically
  because the checks are green.
- A run of a pull request that changes the workflow can cancel another run, also a release. That
  costs time and nothing else: start the release again. If a draft is left, delete it first. Runs
  from outside need approval, so while a release is running approve none that changes `.github/`.
- Whoever can merge to `main` can change the workflow and this protection with it. The
  required reviewer of the environment then has to approve the run, which helps only if that
  is someone else and they look at what they approve. A single maintainer approves their own
  runs. For their account, or anyone who takes it over, the approval is a deliberate second
  step and not a barrier.
- The `sign` job trusts GitHub's runner image and GitHub's own actions for uploading and
  downloading artifacts, which are pinned by commit.

### Versions

`versionCode` and `versionName` are literal values in `defaultConfig` in
`app/build.gradle.kts`, and nowhere else. CI and F-Droid read them as text, so
keep them plain. Building a release tag gives the version that was released.
Debug builds add `-dev` to the name. Both values go up with every release.
[ADR 0024](adr/0024-commit-the-release-version.md) gives the reasons.

### Make a release

A release run ends in a draft. A maintainer checks that exact APK and publishes the draft
by hand, because the signed APK does not exist before the run, and the automatic tests use
an emulator and a differently built APK. Pushing a commit or a tag never releases anything.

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

   It stops if the version is already released, or if its tag or a draft exists, and says
   what to do. In CI only the last job can see a draft, because GitHub shows drafts
   only to accounts and tokens with write access. So run it here first.
5. Start the workflow on `main` with its `release` option. GitHub asks for approval before
   the `sign` job. Before you approve, check on the page of the run that:

   - its commit is the one you mean to release, on `main`, and you know every change since the
     last release, above all in `.github/` and `tools/ci/`;
   - the seven jobs before `sign` succeeded: `changes`, `build`, `integration`, `smoke`,
     `checks`, `version` and `release_build`.

   Approve within a day of the build, before the unsigned APK expires. If anything is wrong,
   reject it.
6. Check the draft. Take the commit and the APK's SHA-256 from the log of the `publish` job, at
   the end of its step "Create the draft release". Anyone with write access can edit a draft, but
   not that log. Do not rely on the summary page of the run: every job can write to it, so a
   malicious build dependency could show false values there.

   ```bash
   gh release view vX.Y.Z --json isDraft,targetCommitish,assets
   git ls-remote origin refs/tags/vX.Y.Z    # must print nothing
   gh release download vX.Y.Z --dir release-check
   (cd release-check && sha256sum --check SHA256SUMS)
   sha256sum release-check/filexplorer-arm64-v8a.apk    # must be the value in the log
   apksigner verify --print-certs release-check/filexplorer-arm64-v8a.apk
   ```

   The target must be the commit in the log, and the certificate's SHA-256 the one in
   `distribution-signing.json`. Then install that APK on a phone, over the previous release if
   there is one, and use it.
7. Someone could have changed the draft while you tested. Right before you publish, repeat the
   first two commands of step 6 and compare the digest of the APK with the SHA-256 that the
   `publish` job printed:

   ```bash
   gh release view vX.Y.Z --json assets --jq '.assets[] | select(.name == "filexplorer-arm64-v8a.apk") | .digest'
   ```

   If anything differs, do not publish. Otherwise publish the draft, here or with **Publish
   release** on its web page:

   ```bash
   gh release edit vX.Y.Z --draft=false --latest
   ```

   GitHub now creates the tag on the draft's target. If the tag exists already,
   [GitHub ignores the target](https://docs.github.com/en/rest/releases/releases#update-a-release)
   and the release belongs to whatever the tag points at.
8. Check that the tag is on the commit in the log, that the release is marked "Latest", and
   that it holds the APK you tested, in `release-check` from step 6. The last two commands need
   immutable releases to be on.

   ```bash
   git ls-remote origin refs/tags/vX.Y.Z
   gh release view --json tagName
   gh release verify vX.Y.Z
   gh release verify-asset vX.Y.Z release-check/filexplorer-arm64-v8a.apk
   ```

   If one of them fails or shows something else, treat the release as a bad one, as described below.

To reject a draft, delete it with `gh release delete vX.Y.Z`. It has no tag yet, so the same
version can be used again. A failed run removes its own draft. The next release cannot start
while a draft is waiting.

GitHub does not let the workflow create a release for a commit whose workflow files differ
from those on `main`. If `main` changed them during the run, start a new one.

A published release is final. With
[immutable releases](https://docs.github.com/en/code-security/concepts/supply-chain-security/immutable-releases)
its files cannot change, its tag cannot be moved, or deleted while the release exists, and
the tag's name cannot be used again even after the release is deleted. If a release is bad:

- For an ordinary fault, mark it as a pre-release and say why in its notes. It is then no
  longer "Latest", but its files can still be downloaded.

  ```bash
  gh release edit vX.Y.Z --prerelease
  ```

- If nobody should install it, delete it with `gh release delete vX.Y.Z`. Leave the tag.
- In both cases release a new version from `main`, with `versionCode` and `versionName` above
  those of the bad one. CI checks this against the tag, which is why it must stay. Neither
  step reaches copies that are already installed.

An urgent fix is released from `main` in the same way.

If CI refuses because the tag exists without a release, raise the version. If that version was
never published, an administrator can remove the tag instead: disable the ruleset that blocks
deletion, delete the tag, and enable the ruleset again at once.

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
