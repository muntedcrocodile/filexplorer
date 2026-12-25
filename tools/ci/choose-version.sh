#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Check that HEAD may be released, before anything is built. Changes nothing.
#
# Needs:   the repository root of a full clone of main with tags; gh, python3
# Env:     GH_TOKEN (contents: read), GITHUB_REPOSITORY (owner/name)
# Stdout:  tag=vX.Y.Z, version_code=N, version_name=X.Y.Z; append it to GITHUB_OUTPUT
# Fails if the version is not above every published release and version tag, if its tag exists,
# or if there are no release notes for it. The reason is on stderr.
# A draft release stops it too, but GitHub lists drafts only for a token that can write.
# CI runs this with a read-only token, so there draft-release.sh is the first to see a draft.
set -euo pipefail
: "${GITHUB_REPOSITORY:?owner/name required}"
tools="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
gh api --paginate "repos/$GITHUB_REPOSITORY/releases?per_page=100" > "$work/releases.json"
version="$(python3 "$tools/release_version_guard.py" "$work/releases.json")"
tag="$(sed -n 's/^tag=//p' <<< "$version")"
python3 "$tools/release_notes.py" "$tag" "$(git rev-parse HEAD)" > /dev/null
printf '%s\n' "$version"
