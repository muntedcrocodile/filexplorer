#!/usr/bin/env python3
"""Choose and check the version of a release or a draft test build.

    release_version_guard.py release v<X.Y.Z> RELEASES
    release_version_guard.py test RUN_NUMBER RUN_ATTEMPT RELEASES
    release_version_guard.py stale-test-drafts RELEASES

RELEASES is a file with gh api --paginate's stream of release pages, never
credentials. Run it in a full clone: the version of HEAD and of each published
release is read from app/build.gradle.kts in the commit.

"release" and "test" print tag, version_code and version_name for
GITHUB_OUTPUT. "stale-test-drafts" prints the ids of test drafts beyond the
newest KEEP_TEST_DRAFTS. Exit 1 with one line on stderr means no build may be
made: devices could not install it over what they may already have.

ADR 0024 explains the scheme.
"""
import json
import re
import subprocess
import sys
from pathlib import Path
from typing import NamedTuple

GRADLE_FILE = "app/build.gradle.kts"
MAIN = "refs/remotes/origin/main"
# The gap between two releases leaves room for the test builds between them.
RELEASE_STEP = 1000
MAX_CODE = 2_100_000_000
KEEP_TEST_DRAFTS = 2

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


def require_full_history():
    if git("rev-parse", "--is-shallow-repository").stdout.strip() != "false":
        raise Refused("a full clone with tags is required")


def contains(revision, ancestor):
    status = git("merge-base", "--is-ancestor", ancestor, revision).returncode
    if status not in (0, 1):
        raise Refused(f"cannot compare {ancestor!a} with {revision!a}")
    return status == 0


def counter_code(tag, channel):
    """The version code in a main-<code> or test-<code> tag."""
    match = re.fullmatch(channel + r"-([0-9]+)", tag)
    if match is None:
        raise Refused(f"invalid {channel} release tag {tag!a}")
    code = int(match.group(1))
    if not 100_001 <= code <= MAX_CODE:
        raise Refused(f"version code outside supported range in tag {tag!a}")
    return code


def releases(pages):
    if not isinstance(pages, list):
        raise ValueError("Expected paginated release arrays")
    for page in pages:
        if not isinstance(page, list):
            raise ValueError("Invalid release page")
        for release in page:
            if (not isinstance(release, dict)
                    or type(release.get("draft")) is not bool
                    or type(release.get("prerelease")) is not bool
                    or not isinstance(release.get("tag_name"), str)):
                raise ValueError("Incomplete release metadata")
            yield release


def highest_counter_code(pages):
    """Highest code from the run-number scheme and from test builds."""
    highest = 0
    for release in releases(pages):
        tag = release["tag_name"]
        # Every test build, draft or not, may already be installed on a device.
        if tag.startswith("test-"):
            highest = max(highest, counter_code(tag, "test"))
        elif tag.startswith("main-") and not release["draft"] and not release["prerelease"]:
            highest = max(highest, counter_code(tag, "main"))
    return highest


def published_versions(pages):
    """The committed version of each published vX.Y.Z release, by tag."""
    versions = {}
    for release in releases(pages):
        tag = release["tag_name"]
        if not re.match(r"v[0-9]", tag):
            continue
        if not re.fullmatch("v" + NAME, tag):
            raise Refused(f"invalid release tag {tag!a}")
        if release["draft"]:
            # GitHub turns a published release into a draft when its tag is deleted.
            raise Refused(f"release {tag!a} is a draft. If it was ever published, restore its tag and "
                          "publish it again. Otherwise delete the draft")
        version = version_at(f"refs/tags/{tag}")
        if tag != "v" + version.name:
            raise Refused(f"tag {tag!a} points at version {version.name}; move it back to the released commit")
        versions[tag] = version
    return versions


def plan_release(tag, pages):
    """The tag's version, if HEAD may be published under it."""
    if not re.fullmatch("v" + NAME, tag):
        raise Refused(f"invalid release tag {tag!a}")
    require_full_history()
    version = version_at("HEAD")
    if tag != "v" + version.name:
        raise Refused(f"tag {tag!a} does not match the committed version {version.name}")
    if version.code % RELEASE_STEP:
        raise Refused(f"release version code {version.code} is not a multiple of {RELEASE_STEP}")
    if not contains(MAIN, "HEAD"):
        raise Refused("the tagged commit is not on main")
    published = published_versions(pages)
    if tag in published:
        raise Refused(f"{tag} is already published. Releases do not change; prepare a new version")
    for other in published.values():
        if other.order >= version.order or other.code >= version.code:
            raise Refused(f"{version.name} ({version.code}) is not newer than "
                          f"published release {other.name} ({other.code})")
    highest = highest_counter_code(pages)
    if version.code <= highest:
        raise Refused(f"version code {version.code} is not above existing build {highest}")
    return tag, version


def plan_test_build(run, attempt, pages):
    """A version above every existing build and below the next release."""
    require_full_history()
    published = published_versions(pages)
    if published:
        tag, last = max(published.items(), key=lambda item: item[1].code)
        if not contains("HEAD", f"refs/tags/{tag}"):
            raise Refused(f"this commit does not contain release {tag}; start a new run on current main")
        # First parents only: one per merge to main, not one per commit in it.
        result = git("rev-list", "--count", "--first-parent", f"refs/tags/{tag}..HEAD")
        if result.returncode != 0:
            raise Refused(f"cannot count the commits since {tag}")
        count = int(result.stdout)
        if count == 0:
            raise Refused(f"this commit is release {tag}; install that")
        if count >= RELEASE_STEP:
            raise Refused(f"{count} commits on main since {tag} leave no version code; publish a release")
        code = last.code + count
        # Obtainium ignores what follows "+", so it does not offer the older release as an update.
        name = f"{last.name}+test.{code}"
    else:
        # Until the first vX.Y.Z release, continue the run numbers of the main- builds.
        if not 1 <= run <= 20_000_000 or not 1 <= attempt <= 99:
            raise Refused("run number or attempt outside supported range")
        code = 100_000 + run * 100 + attempt
        first = version_at("HEAD")
        if code >= first.code:
            raise Refused(f"test build {code} is not below the first release, {first.code}; publish that first")
        name = f"{first.name}-test.{code}"
    highest = highest_counter_code(pages)
    if code <= highest:
        raise Refused(f"test build {code} is not above existing build {highest}. "
                      "Download that one, or start a new run on a newer commit")
    return f"test-{code}", Version(code, name)


def stale_test_drafts(pages, keep=KEEP_TEST_DRAFTS):
    """Ids of draft test builds other than the `keep` highest version codes."""
    drafts = []
    for release in releases(pages):
        if not (release["draft"] and release["tag_name"].startswith("test-")):
            continue
        release_id = release.get("id")
        if type(release_id) is not int or release_id <= 0:
            raise ValueError("Incomplete release metadata")
        drafts.append((counter_code(release["tag_name"], "test"), release_id))
    drafts.sort(reverse=True)
    return [release_id for _, release_id in drafts[keep:]]


def read_pages(text):
    # Older supported gh clients emit one JSON array per page, not one outer array.
    decoder = json.JSONDecoder()
    pages = []
    offset = 0
    while offset < len(text):
        while offset < len(text) and text[offset].isspace():
            offset += 1
        if offset == len(text):
            break
        page, offset = decoder.raw_decode(text, offset)
        pages.append(page)
    if not pages:
        raise ValueError("Missing release metadata")
    return pages


def run(arguments):
    match arguments:
        case ["release", tag, path]:
            tag, version = plan_release(tag, read_pages(Path(path).read_text()))
        case ["test", number, attempt, path]:
            tag, version = plan_test_build(int(number), int(attempt), read_pages(Path(path).read_text()))
        case ["stale-test-drafts", path]:
            for release_id in stale_test_drafts(read_pages(Path(path).read_text())):
                print(release_id)
            return
        case _:
            raise Refused("unknown arguments; see the top of this script")
    print(f"tag={tag}\nversion_code={version.code}\nversion_name={version.name}")


if __name__ == "__main__":
    try:
        run(sys.argv[1:])
    except Refused as error:
        print(f"Release version guard refused: {error}", file=sys.stderr)
        sys.exit(1)
    except (ValueError, OSError) as error:
        # No input JSON or credentials are echoed into the log.
        print(f"Release version guard refused: {type(error).__name__}", file=sys.stderr)
        sys.exit(1)
