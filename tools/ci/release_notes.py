#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Print the GitHub release notes for vX.Y.Z.

    release_notes.py v<X.Y.Z> COMMIT

Run from the repository root. The text is docs/releases/v<X.Y.Z>.md if that
file exists, otherwise the version's section of CHANGELOG.md. A line saying
where the source is follows, as AGPL section 6 asks.
"""
import re
import sys
from pathlib import Path

REPOSITORY = "https://github.com/muntedcrocodile/filexplorer"


def changelog_section(text, version):
    """The body below "## [version]", up to the next version or the link list."""
    lines = iter(text.splitlines())
    for line in lines:
        if re.match(rf"## \[{re.escape(version)}\]", line):
            break
    body = []
    for line in lines:
        if line.startswith("## ") or re.match(r"\[[^\]]+\]: ", line):
            break
        body.append(line)
    return "\n".join(body).strip()


def release_notes(tag, commit, root=Path(".")):
    page = root / "docs/releases" / f"{tag}.md"
    changelog = root / "CHANGELOG.md"
    if page.is_file():
        text = page.read_text(encoding="utf-8").strip()
    elif changelog.is_file():
        text = changelog_section(changelog.read_text(encoding="utf-8"), tag.removeprefix("v"))
    else:
        text = ""
    if not text:
        raise ValueError(f"no text for {tag!a} in docs/releases or CHANGELOG.md")
    if "TODO(" in text:
        raise ValueError(f"the release notes for {tag!a} still contain a TODO")
    return f"{text}\n\nSource code for this APK: {REPOSITORY}/tree/{commit} (AGPL-3.0-or-later).\n"


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    try:
        sys.stdout.write(release_notes(sys.argv[1], sys.argv[2]))
    except (ValueError, OSError) as error:
        sys.exit(f"Release notes refused: {error}")
