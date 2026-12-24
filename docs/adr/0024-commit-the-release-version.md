# Commit the release version and publish from version tags

Status: proposed. The scheme and the first version number wait for the owner's
decision. The number is set only in `app/build.gradle.kts`.

## Context

Until now CI gave each build the version code
`100000 + run_number × 100 + run_attempt`, while the source said version code
`1` and name `0.2.0-dev`. With publishing switched on, every push to `main`
became the "latest" release, `main-<code>`. This has three faults:

- a tag does not say which version it is, and building it again gives a
  different one, so nobody can check or reproduce a release;
- F-Droid reads the version from the source at a tag and finds none;
- users are offered every merge as an update.

Draft test builds are signed with the release key and installed on real
phones. Android refuses an update with a lower version code, so releases and
test builds need one shared order. The last published build is `103801`.

## Decision

- **The version is committed.** `versionCode` and `versionName` are literals in
  `app/build.gradle.kts`, in the form F-Droid's parser reads. Release codes are
  multiples of 1000, starting at `200000`. The run-number scheme reaches that only at
  run 1000, so no earlier build is higher.
- **A release comes from a tag.** The tag `vX.Y.Z` must match the committed
  name and point at a commit on `main`. The full checks must pass in the same
  run, and `PUBLISH_RELEASES` must be `true`. Both the code and the name must
  be higher than those of every published release.
- **Test builds take the codes in between.** A test build has the code of the
  last published release plus the number of first-parent commits on `main`
  since its tag, 1 to 999. The count starts from the published release, not
  the committed version. A version commit, or a tag whose release is held or
  failed, therefore cannot push a test build past the release it precedes.
- **Before the first release, test builds keep the run number.** Those codes
  are above every existing build and must stay below the committed code.
- **Doubt stops the build.** CI refuses a shallow clone, a missing or moved
  release tag, a draft release with a version tag, and any code that is not
  above every existing build. It never replaces a published release.

## Consequences

- Anyone can check out a release tag and build the same version. Identical
  bytes need further work on the build.
- A release needs a version commit, a changelog section and a tag. Merging to
  `main` publishes nothing.
- After the first release, a commit has only one test build, and at most 999
  merges fit between two releases.
- Urgent fixes can branch only from the newest release, because devices cannot
  go back to a lower code.
- Published tags must not be moved or deleted. Until the repository protects
  `v*` tags, only care prevents it, and CI stops when it finds the damage.
- Obtainium follows the new tags with its default settings, which sort by date.
  Its "smart name" sorting compares `103801` with the `0` of `v0.2.0`, so anyone
  who chose it sees `main-103801` as newest until the old releases are withdrawn.

## Rejected options

- **Put the code in the tag**, as in `main-103801`. The source would still not
  know its version, so every rebuild and F-Droid's recipe would have to edit it.
- **Count all commits for every build**, as in `200000 + git rev-list --count HEAD`.
  It needs no version commit, but a shallow clone silently gives a wrong code,
  and F-Droid cannot read it from the source.
- **Keep run numbers for test builds after the first release.** They stay near
  `120000` and could not be installed over a release at `200000`.
