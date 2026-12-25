#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Check that HEAD may be released, and print its version.

    release_version_guard.py RELEASES [TAG]

RELEASES is a file with gh api --paginate's stream of release pages, never
credentials. TAG is the tag chosen earlier, when repeating the check. Run it in
a full clone of main with tags: versions are read from app/build.gradle.kts in
HEAD and in the tag of each published release.

Prints tag, version_code and version_name for GITHUB_OUTPUT. Exit 1 with one
line on stderr means there must be no release. ADR 0024 explains the scheme.
"""
import json
import re
import subprocess
import sys
from pathlib import Path
from typing import NamedTuple

GRADLE_FILE = "app/build.gradle.kts"
MAX_CODE = 2_100_000_000
NUMBER = r"(?:0|[1-9][0-9]*)"
NAME = rf"{NUMBER}\.{NUMBER}\.{NUMBER}"


class Refused(ValueError):
    """The message is ours and safe to log; tags in it are escaped."""


class Version(NamedTuple):
    code: int
    name: str

    @property
    def order(self):
        return tuple(int(part) for part in self.name.split("."))


def git(*arguments):
    return subprocess.run(["git", *arguments], capture_output=True, text=True)


def committed_version(text):
    codes = re.findall(r"^ *versionCode = ([1-9][0-9]*)$", text, re.MULTILINE)
    names = re.findall(rf'^ *versionName = "({NAME})"$', text, re.MULTILINE)
    if len(codes) != 1 or len(names) != 1:
        raise Refused(f"{GRADLE_FILE} must contain one literal versionCode and one literal X.Y.Z versionName")
    version = Version(int(codes[0]), names[0])
    if version.code > MAX_CODE:
        raise Refused("committed version code is above Android's limit")
    return version


def version_at(revision):
    result = git("show", f"{revision}:{GRADLE_FILE}")
    if result.returncode != 0:
        raise Refused(f"cannot read {GRADLE_FILE} at {revision!a}; the commit or tag is missing from this clone")
    return committed_version(result.stdout)


def published_versions(pages):
    """The committed version of each vX.Y.Z release, by tag."""
    versions = {}
    for page in pages:
        if not isinstance(page, list):
            raise ValueError("Invalid release page")
        for release in page:
            if (not isinstance(release, dict) or type(release.get("draft")) is not bool
                    or not isinstance(release.get("tag_name"), str)):
                raise ValueError("Incomplete release metadata")
            tag = release["tag_name"]
            if not re.match(r"v[0-9]", tag):
                continue
            if not re.fullmatch("v" + NAME, tag):
                raise Refused(f"invalid release tag {tag!a}")
            if release["draft"]:
                # GitHub turns a published release into a draft when its tag is deleted.
                raise Refused(f"a draft release {tag} exists. Publish it, or delete it with "
                              f"gh release delete {tag}, before a new run. If this version was ever "
                              "published, delete the draft and prepare a new version")
            version = version_at(f"refs/tags/{tag}")
            if tag != "v" + version.name:
                raise Refused(f"tag {tag!a} points at version {version.name}, so its release is not what was "
                              f"built. Delete the release with gh release delete {tag}, leave the tag and "
                              "prepare a new version")
            versions[tag] = version
    return versions


def unreleased_versions(published):
    """The version of each vX.Y.Z tag without a release: the tag's name and the commit's code."""
    result = git("tag", "--list", "v*")
    if result.returncode != 0:
        raise Refused("cannot list the tags of this clone")
    versions = {}
    for tag in result.stdout.split():
        if tag in published or not re.fullmatch("v" + NAME, tag):
            continue
        try:
            code = version_at(f"refs/tags/{tag}").code
        except Refused:
            raise Refused(f"tag {tag} has no release, and its commit has no readable version. See 'Make a "
                          "release' in docs/development.md") from None
        versions[tag] = Version(code, tag.removeprefix("v"))
    return versions


def plan_release(pages):
    """The tag to create and the committed version, if HEAD may be released."""
    if git("rev-parse", "--is-shallow-repository").stdout.strip() != "false":
        raise Refused("a full clone with tags is required")
    if git("merge-base", "--is-ancestor", "HEAD", "refs/remotes/origin/main").returncode != 0:
        raise Refused("this commit is not on main")
    version = version_at("HEAD")
    tag = "v" + version.name
    published = published_versions(pages)
    if tag in published:
        raise Refused(f"{tag} is already published. Releases do not change; prepare a new version")
    for other in published.values():
        if other.order >= version.order or other.code >= version.code:
            raise Refused(f"{version.name} ({version.code}) is not newer than "
                          f"published release {other.name} ({other.code})")
    # A deleted release leaves its tag, and its APK may still be installed somewhere.
    for other_tag, other in unreleased_versions(published).items():
        if other_tag != tag and (other.order >= version.order or other.code >= version.code):
            raise Refused(f"{version.name} ({version.code}) is not newer than tag {other_tag} ({other.code}), "
                          "which has no release. Prepare a version above it, or see 'Make a release' in "
                          "docs/development.md if that tag was never published")
    if git("rev-parse", "--verify", "--quiet", f"refs/tags/{tag}").returncode == 0:
        raise Refused(f"tag {tag} already exists without a release. Prepare a new version. Only if {version.name} "
                      "was never published can an administrator remove the tag instead; the tag rules "
                      "must be disabled for that. See 'Make a release' in docs/development.md")
    return tag, version


def read_pages(text):
    # gh emits one JSON array per page, not one outer array.
    decoder = json.JSONDecoder()
    pages = []
    text = text.strip()
    while text:
        page, end = decoder.raw_decode(text)
        pages.append(page)
        text = text[end:].lstrip()
    if not pages:
        raise ValueError("Missing release metadata")
    return pages


def run(path, expected=None):
    tag, version = plan_release(read_pages(Path(path).read_text()))
    if expected not in (None, tag):
        raise Refused(f"this commit is {tag}, not {expected!a}")
    print(f"tag={tag}\nversion_code={version.code}\nversion_name={version.name}")


if __name__ == "__main__":
    if len(sys.argv) not in (2, 3):
        sys.exit(__doc__)
    try:
        run(*sys.argv[1:])
    except Refused as error:
        sys.exit(f"Release refused: {error}")
    except (ValueError, OSError) as error:
        # No input JSON is echoed into the log.
        sys.exit(f"Release refused: {type(error).__name__}")
