#!/usr/bin/env python3
"""Reject an automatic main release counter that would move backwards.

Input is gh api --paginate's stream of release pages, never credentials.
Exit 3 means an older/equal rebuild remains an Actions artifact, not an update.
"""
import json
import re
import sys
from pathlib import Path


def main_code(tag):
    match = re.fullmatch(r"main-([0-9]+)", tag)
    if match is None:
        raise ValueError("Invalid automatic main release tag")
    code = int(match.group(1))
    if not 100_001 <= code <= 2_100_000_000:
        raise ValueError("Automatic Android version code outside supported range")
    return code


def newer_than_published(tag, pages):
    candidate = main_code(tag)
    if not isinstance(pages, list):
        raise ValueError("Expected paginated release arrays")
    highest = 0
    for page in pages:
        if not isinstance(page, list):
            raise ValueError("Invalid release page")
        for release in page:
            if (not isinstance(release, dict)
                    or type(release.get("draft")) is not bool
                    or type(release.get("prerelease")) is not bool
                    or not isinstance(release.get("tag_name"), str)):
                raise ValueError("Incomplete release metadata")
            if release["draft"] or release["prerelease"]:
                continue
            if release["tag_name"].startswith("main-"):
                highest = max(highest, main_code(release["tag_name"]))
    return candidate > highest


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
        raise ValueError("Expected candidate tag and release metadata path")
    if not newer_than_published(sys.argv[1], read_pages(Path(sys.argv[2]).read_text())):
        print("Older/equal automatic main build: keeping the verified Actions artifact; no release/update published.")
        return 3
    print("Automatic main release counter is newer than all published automatic main releases.")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(run())
    except (ValueError, OSError) as error:
        # No input JSON or credentials are echoed into the log.
        print(f"Release counter guard refused: {type(error).__name__}", file=sys.stderr)
        sys.exit(1)
