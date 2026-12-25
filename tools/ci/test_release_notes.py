# SPDX-License-Identifier: AGPL-3.0-or-later
import tempfile
import unittest
from pathlib import Path

from release_notes import release_notes

CHANGELOG = """# Changelog

## [Unreleased]

Later.

## [1.1.0] - 2030-01-02

### Added

- A thing.

## [1.0.0] - 2030-01-01

First.

[Unreleased]: https://example.invalid/
"""
SOURCE = "Source code for this APK: https://github.com/muntedcrocodile/filexplorer/tree/abc123 (AGPL-3.0-or-later).\n"


class ReleaseNotesTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        (self.root / "CHANGELOG.md").write_text(CHANGELOG)

    def notes(self, tag):
        return release_notes(tag, "abc123", self.root)

    def test_changelog_section_and_source_line(self):
        self.assertEqual("### Added\n\n- A thing.\n\n" + SOURCE, self.notes("v1.1.0"))
        self.assertEqual("First.\n\n" + SOURCE, self.notes("v1.0.0"))

    def test_page_for_the_tag_comes_first(self):
        (self.root / "docs/releases").mkdir(parents=True)
        (self.root / "docs/releases/v1.0.0.md").write_text("# Page\n")
        self.assertEqual("# Page\n\n" + SOURCE, self.notes("v1.0.0"))
        self.assertTrue(self.notes("v1.1.0").startswith("### Added"))

    def test_missing_or_unfinished_notes_are_refused(self):
        with self.assertRaisesRegex(ValueError, "no text for 'v1.0'"):
            self.notes("v1.0")
        (self.root / "CHANGELOG.md").write_text("## [1.0.0]\n\nTODO(release): write this\n")
        with self.assertRaisesRegex(ValueError, "TODO"):
            self.notes("v1.0.0")
        (self.root / "CHANGELOG.md").unlink()
        with self.assertRaisesRegex(ValueError, "no text"):
            self.notes("v1.0.0")


if __name__ == "__main__":
    unittest.main()
