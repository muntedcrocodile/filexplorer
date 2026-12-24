#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Create the tag on HEAD and publish the release with every file in distribution/.
# Call it last, after the APK's signature is checked.
#
# Needs:   the repository root of a full clone of main with tags, at the commit
#          that was built; distribution/ with the signed APK and SHA256SUMS; gh, python3
# Env:     GH_TOKEN (contents: write), GITHUB_REPOSITORY (owner/name),
#          RELEASE_TAG (the tag that choose-version.sh printed)
# On failure it removes the release and the tag it made, and exits non-zero.
set -euo pipefail
: "${GITHUB_REPOSITORY:?owner/name required}"
: "${RELEASE_TAG:?tag from choose-version.sh required}"
tools="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
commit="$(git rev-parse HEAD)"
test -s distribution/filexplorer-arm64-v8a.apk
test -s distribution/SHA256SUMS
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
# The version was chosen before the build, so check it against the releases of now.
gh api --paginate "repos/$GITHUB_REPOSITORY/releases?per_page=100" > "$work/releases.json"
python3 "$tools/release_version_guard.py" "$work/releases.json" "$RELEASE_TAG"
python3 "$tools/release_notes.py" "$RELEASE_TAG" "$commit" > "$work/notes.md"

# GitHub refuses this if the tag exists, so everything undone below is ours.
gh api "repos/$GITHUB_REPOSITORY/git/refs" -f ref="refs/tags/$RELEASE_TAG" -f sha="$commit" > /dev/null
undo() {
  rm -rf -- "$work"
  echo "::error::Publishing $RELEASE_TAG failed. Removing its release and tag." >&2
  gh release delete "$RELEASE_TAG" --repo "$GITHUB_REPOSITORY" --yes || true
  gh api --method DELETE "repos/$GITHUB_REPOSITORY/git/refs/tags/$RELEASE_TAG" ||
    echo "::error::Tag $RELEASE_TAG could not be removed. Delete it, and any release for it, by hand." >&2
}
trap undo EXIT
# gh uploads the files to a draft and publishes it only when all are there.
gh release create "$RELEASE_TAG" distribution/* --repo "$GITHUB_REPOSITORY" --verify-tag \
  --title "FileXplorer ${RELEASE_TAG#v}" --notes-file "$work/notes.md" --latest
trap 'rm -rf -- "$work"' EXIT
