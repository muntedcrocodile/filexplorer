# Commit the release version

Status: proposed.

## Context

An Android update needs a higher version code than the installed app. If CI
derives the version from its run number, a tag does not say which version it
is, and building it again gives a different one. Nobody can then check or
reproduce a release, and F-Droid, which reads the version from the source at a
tag, finds none. If every push to `main` publishes, users are also offered every
merge as an update.

## Decision

- **The version is committed.** `versionCode` and `versionName` are literals in
  `app/build.gradle.kts`, in the form F-Droid's parser reads, and nowhere else.
- **A release is started by hand on `main`.** CI checks, builds and signs that
  commit, then makes a draft release for it. A pushed tag starts nothing.
  Otherwise anyone who can push a tag could have any commit signed.
- **A maintainer publishes the draft by hand.** The signed APK exists only after
  the run, so this is the first time anyone can test the exact file that users
  will get. Publishing makes GitHub create the tag `vX.Y.Z` on the tested commit.
- **Versions only go up.** The code and the name must both be higher than those
  of every published release and every version tag. CI checks this before the build and again just
  before it makes the draft.
- **Doubt stops the release.** CI refuses a shallow clone, a commit that is not
  on `main`, an existing tag or draft, and a missing or moved tag of an earlier
  release. It never replaces a published release.

## Consequences

- Anyone can check out a release tag and build the same version. Identical
  bytes need further work on the build.
- A release needs a version commit and release notes. Merging to `main`
  publishes nothing.
- A draft is visible only to accounts with write access, and they can also change
  it. Whoever publishes it checks the target, the tag and the APK first, and the tag
  afterwards. One draft at a time: the next release waits until it is published
  or deleted.
- An urgent fix is released from `main`, with whatever else is there. There are
  no fixes for older versions.
- Published tags must not be moved or deleted. Repository settings should block it,
  because CI notices only at the next release. A bad release is not repaired: it is
  marked as a pre-release or deleted, and a new version follows.

## Rejected options

- **Put the code in the tag.** The source would still not know its version, so
  every rebuild and F-Droid's recipe would have to edit it.
- **Count commits**, as in `git rev-list --count HEAD`. It needs no version
  commit, but a shallow clone silently gives a wrong code, and F-Droid cannot
  read it from the source.
- **Start a release by pushing a tag.** See the decision above.
- **Publish at the end of the run.** Users would be offered an APK that nobody has
  installed.
