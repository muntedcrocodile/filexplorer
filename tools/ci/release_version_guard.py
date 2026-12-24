#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Keep automatic release and test-build version codes increasing.

Input is gh api --paginate's stream of release pages, never credentials.

    release_version_guard.py main-<code> RELEASES   main release check
    release_version_guard.py test-<code> RELEASES   draft test build check
    release_version_guard.py --stale-test-drafts RELEASES
        print the ids of test drafts beyond the newest KEEP_TEST_DRAFTS

Exit 3 means the candidate is older than or equal to a build that devices
may already have installed.
"""
import json
import re
import sys
from pathlib import Path

KEEP_TEST_DRAFTS = 2


class TagError(ValueError):
    """An invalid release tag; the message names only the tag, escaped for the log."""


def release_code(tag, channel):
    match = re.fullmatch(channel + r"-([0-9]+)", tag)
    if match is None:
        raise TagError(f"invalid automatic {channel} release tag {tag!a}")
    code = int(match.group(1))
    if not 100_001 <= code <= 2_100_000_000:
        raise TagError(f"version code outside supported range in tag {tag!a}")
    return code


def main_code(tag):
    return release_code(tag, "main")


def test_build_code(tag):
    return release_code(tag, "test")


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


def highest_published_main(pages):
    highest = 0
    for release in releases(pages):
        if release["draft"] or release["prerelease"]:
            continue
        if release["tag_name"].startswith("main-"):
            highest = max(highest, main_code(release["tag_name"]))
    return highest


def highest_test(pages):
    # Every test build, draft or not, may already be installed on a device.
    highest = 0
    for release in releases(pages):
        if release["tag_name"].startswith("test-"):
            highest = max(highest, test_build_code(release["tag_name"]))
    return highest


def newer_than_published(tag, pages):
    """A main release must also replace any test build installed over an earlier release."""
    candidate = main_code(tag)
    return candidate > max(highest_published_main(pages), highest_test(pages))


def newer_test_build(tag, pages):
    """A test build must install over the latest release and be the newest test build."""
    candidate = test_build_code(tag)
    return candidate > max(highest_published_main(pages), highest_test(pages))


def stale_test_drafts(pages, keep=KEEP_TEST_DRAFTS):
    """Ids of draft test builds other than the `keep` highest version codes."""
    drafts = []
    for release in releases(pages):
        if not (release["draft"] and release["tag_name"].startswith("test-")):
            continue
        release_id = release.get("id")
        if type(release_id) is not int or release_id <= 0:
            raise ValueError("Incomplete release metadata")
        drafts.append((test_build_code(release["tag_name"]), release_id))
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


def run():
    if len(sys.argv) != 3:
        raise ValueError("Expected candidate tag or --stale-test-drafts, and release metadata path")
    pages = read_pages(Path(sys.argv[2]).read_text())
    if sys.argv[1] == "--stale-test-drafts":
        for release_id in stale_test_drafts(pages):
            print(release_id)
        return 0
    if sys.argv[1].startswith("test-"):
        if not newer_test_build(sys.argv[1], pages):
            print("The test build is older than or equal to a published release or test build.")
            return 3
        print("Test build counter is newer than all published releases and test builds.")
        return 0
    if not newer_than_published(sys.argv[1], pages):
        print("The verified build is older than or equal to the latest version. Skipping publication.")
        return 3
    print("Automatic main release counter is newer than all published automatic main releases and test builds.")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(run())
    except TagError as error:
        print(f"Release counter guard refused: {error}", file=sys.stderr)
        sys.exit(1)
    except (ValueError, OSError) as error:
        # No input JSON or credentials are echoed into the log.
        print(f"Release counter guard refused: {type(error).__name__}", file=sys.stderr)
        sys.exit(1)
