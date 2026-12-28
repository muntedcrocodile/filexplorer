#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Create a draft release with the four files in distribution/. It publishes nothing and makes
# no tag: GitHub creates the tag on the draft's target when a maintainer publishes the draft.
# Call it last, after the APK's signature is checked.
#
# Needs:   the repository root of a full clone of main with tags, at the commit
#          that was built; distribution/ as verify-signed-release.sh fills it; gh, python3
# Env:     GH_TOKEN (contents: write), GITHUB_REPOSITORY (owner/name),
#          RELEASE_TAG (the tag that choose-version.sh printed)
# On failure it removes the draft it made, and nothing else, and exits non-zero.
set -euo pipefail
: "${GITHUB_REPOSITORY:?owner/name required}"
: "${RELEASE_TAG:?tag from choose-version.sh required}"
tools="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
commit="$(git rev-parse HEAD)"
releases="repos/$GITHUB_REPOSITORY/releases"
# The whole release. verify-signed-release.sh checked the APK and the source archive and made the rest.
expected=$'SHA256SUMS\napk-signature.txt\nfilexplorer-arm64-v8a.apk\nfilexplorer-terminal-sources.tar'
found="$(find distribution -mindepth 1 -type f -size +0 -printf '%f\n' -o -printf '%f (empty or not a file)\n' | LC_ALL=C sort)"
if [[ "$found" != "$expected" ]]; then
  echo "::error::distribution/ does not hold exactly the four files of a release. Nothing was drafted." >&2
  echo "$found" >&2
  exit 1
fi
work="$(mktemp -d)"
id=
finish() {
  status=$?
  rm -rf -- "$work"
  if [[ "$status" -eq 0 || -z "$id" ]]; then return; fi
  echo "::error::The draft of $RELEASE_TAG is not complete. Removing it." >&2
  # Someone may have published it in the meantime. Never delete a published release.
  if [[ "$(gh api "$releases/$id" --jq .draft)" != true ]] || ! gh api --method DELETE "$releases/$id"; then
    echo "::error::The draft of $RELEASE_TAG could not be removed. Look at it on the releases page." >&2
  fi
}
trap finish EXIT

# The version was chosen before the build, so check it against the releases of now.
# Drafts are listed only for a token that can write, so this is the first check that sees them.
gh api --paginate "$releases?per_page=100" > "$work/releases.json"
python3 "$tools/release_version_guard.py" "$work/releases.json" "$RELEASE_TAG"
python3 "$tools/release_notes.py" "$RELEASE_TAG" "$commit" > "$work/notes.md"

# Work with the draft's id from here on: a tag name could also match someone else's draft.
created="$(gh api "$releases" -f tag_name="$RELEASE_TAG" -f target_commitish="$commit" \
  -f name="FileXplorer ${RELEASE_TAG#v}" -F body=@"$work/notes.md" -F draft=true --jq .id)"
[[ "$created" =~ ^[0-9]+$ ]]
id="$created"
for file in distribution/*; do
  gh api --method POST "https://uploads.github.com/$releases/$id/assets?name=$(basename -- "$file")" \
    -H 'Content-Type: application/octet-stream' --input "$file" > /dev/null
done

# Read back what GitHub holds. If the tag exists, GitHub ignores the target. Another run can have
# made a draft since the first check. Of two runs, at least the later one sees both drafts here.
gh api --paginate "$releases?per_page=100" > "$work/releases.json"
gh api "$releases/$id" > "$work/draft.json"
gh api "repos/$GITHUB_REPOSITORY/git/matching-refs/tags/$RELEASE_TAG" > "$work/tags.json"
python3 "$tools/check_draft.py" "$work/draft.json" "$work/tags.json" "$work/releases.json" "$RELEASE_TAG" "$commit" distribution

tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}" <<SUMMARY
## Draft release $RELEASE_TAG

Nothing is published yet. Compare the draft with these values, test its APK, then publish it.
The steps are under "Make a release" in docs/development.md.

- Commit: \`$commit\`
- SHA-256 of filexplorer-arm64-v8a.apk: \`$(sha256sum < distribution/filexplorer-arm64-v8a.apk | cut -d ' ' -f 1)\`
SUMMARY
