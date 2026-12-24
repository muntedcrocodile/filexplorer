# SPDX-License-Identifier: AGPL-3.0-or-later
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from release_version_guard import GRADLE_FILE, Refused, committed_version, plan_release, published_versions, read_pages

HERE = Path(__file__).resolve().parent


def release(tag, draft=False, **extra):
    return {"tag_name": tag, "draft": draft, **extra}


def gradle(code, name):
    return f'defaultConfig {{\n    versionCode = {code}\n    versionName = "{name}"\n}}\n'


class RepositoryTest(unittest.TestCase):
    """Runs in a throwaway repository that is ready to release 1.0.0, code 200000."""

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.temp = Path(temporary.name)
        self.root = self.temp / "repository"
        self.root.mkdir()
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(self.root)
        self.published = [release("build-sources-v1")]
        self.git("init", "-q", "-b", "main")
        self.prepare_version(200000, "1.0.0")

    def git(self, *arguments):
        environment = {**os.environ, "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1"}
        for role in ("AUTHOR", "COMMITTER"):
            environment[f"GIT_{role}_NAME"] = "Test"
            environment[f"GIT_{role}_EMAIL"] = "test@example.invalid"
        result = subprocess.run(["git", *arguments], env=environment, check=True, capture_output=True, text=True)
        return result.stdout.strip()

    def prepare_version(self, code, name):
        path = self.root / GRADLE_FILE
        path.parent.mkdir(exist_ok=True)
        path.write_text(gradle(code, name))
        self.git("add", ".")
        self.git("commit", "-q", "-m", "version")
        self.git("update-ref", "refs/remotes/origin/main", "main")

    def plan(self):
        return plan_release([self.published])

    def publish(self, tag):
        self.assertEqual(tag, self.plan()[0])
        self.git("tag", tag)
        self.published.append(release(tag))

    def refused(self, text):
        return self.assertRaisesRegex(Refused, text)


class ReleaseTest(RepositoryTest):
    def test_first_release_and_the_next(self):
        self.assertEqual(("v1.0.0", (200000, "1.0.0")), plan_release([[]]))
        # A failed run leaves nothing behind, so it can run again.
        self.assertEqual(self.plan(), self.plan())
        self.publish("v1.0.0")
        self.prepare_version(201000, "1.10.0")
        self.publish("v1.10.0")

    def test_published_version_is_final_even_if_its_tag_moved(self):
        self.publish("v1.0.0")
        with self.refused("already published"):
            self.plan()
        self.git("commit", "-q", "--allow-empty", "-m", "change")
        self.git("update-ref", "refs/remotes/origin/main", "main")
        self.git("tag", "-f", "v1.0.0")
        with self.refused("already published"):
            self.plan()

    def test_codes_and_names_only_go_up(self):
        self.publish("v1.0.0")
        self.prepare_version(201000, "1.10.0")
        self.publish("v1.10.0")
        for code, name in ((201000, "1.11.0"), (200500, "1.11.0"), (202000, "1.9.0"), (202000, "1.0.1")):
            self.prepare_version(code, name)
            with self.subTest(code=code, name=name), self.refused(r"not newer than published release 1\.10\.0"):
                self.plan()

    def test_existing_tag_without_a_release_is_refused(self):
        self.git("tag", "v1.0.0")
        with self.refused("already exists without a release"):
            self.plan()

    def test_commit_must_be_on_main(self):
        self.git("commit", "-q", "--allow-empty", "-m", "not pushed")
        with self.refused("not on main"):
            self.plan()
        self.git("update-ref", "-d", "refs/remotes/origin/main")
        with self.refused("not on main"):
            self.plan()

    def test_moved_or_deleted_release_tag_stops_the_next_release(self):
        self.publish("v1.0.0")
        self.prepare_version(201000, "1.1.0")
        self.git("tag", "-f", "v1.0.0")
        with self.refused("points at version 1.1.0"):
            self.plan()
        self.git("tag", "-d", "v1.0.0")
        with self.refused("missing from this clone"):
            self.plan()
        # GitHub turns the release into a draft when its tag is deleted.
        self.published = [release("v1.0.0", draft=True)]
        with self.refused("is a draft"):
            self.plan()

    def test_shallow_clone_is_refused(self):
        self.prepare_version(201000, "1.1.0")
        shallow = self.temp / "shallow"
        self.git("clone", "-q", "--depth", "1", self.root.as_uri(), str(shallow))
        os.chdir(shallow)
        with self.refused("full clone"):
            self.plan()


class MetadataTest(unittest.TestCase):
    def test_this_repository_commits_a_readable_version(self):
        committed_version((HERE.parents[1] / GRADLE_FILE).read_text())

    def test_committed_version_must_be_literal_and_unique(self):
        self.assertEqual((201000, "1.2.3"), committed_version(gradle(201000, "1.2.3")))
        for text in ("", gradle("code", "1.2.3"), gradle(201000, "1.2.3-dev"), gradle(201000, "1.2"),
                     gradle("201_000", "1.2.3"), gradle(1, "1.2.3") * 2, gradle(2_100_000_001, "1.2.3")):
            with self.subTest(text=text), self.assertRaises(Refused):
                committed_version(text)

    def test_invalid_metadata_is_refused(self):
        for pages in ([{}], [[{}]], [[{"tag_name": "v1.0.0", "draft": 0}]],
                      [[release("v1.0")]], [[release("v1.0.0\n")]]):
            with self.subTest(pages=pages), self.assertRaises(ValueError):
                published_versions(pages)

    def test_page_stream_requires_complete_json(self):
        self.assertEqual([[1], []], read_pages("[1]\n[]\n"))
        for text in ("", "   ", "[] trailing", "[{", "[] [] broken"):
            with self.subTest(text=text), self.assertRaises(ValueError):
                read_pages(text)


GH = r"""#!/bin/sh
# Answers from files and logs every change. FAIL names the change that fails.
change() { echo "$1" >> "$FAKE/log"; [ "$1" != "$FAIL" ]; }
case "$*" in
  *'releases?per_page=100') cat "$FAKE/releases.json" ;;
  *'--method DELETE'*'/git/refs/tags/v1.0.0') change delete-tag ;;
  *'/git/refs -f ref=refs/tags/v1.0.0 -f sha='*) change create-tag ;;
  'release delete v1.0.0 '*) change delete-release ;;
  'release create v1.0.0 '*) printf '%s\n' "$@" > "$FAKE/created"; change create-release ;;
  *) exit 9 ;;
esac
"""


class ReleaseScriptsTest(RepositoryTest):
    def setUp(self):
        super().setUp()
        (self.temp / "bin").mkdir()
        (self.temp / "bin/gh").write_text(GH)
        (self.temp / "bin/gh").chmod(0o755)
        (self.root / "CHANGELOG.md").write_text("## [1.0.0]\n\nFirst.\n")
        (self.root / "distribution").mkdir()
        for name in ("filexplorer-arm64-v8a.apk", "SHA256SUMS"):
            (self.root / "distribution" / name).write_text("x")

    def script(self, name, fail="", tag="v1.0.0"):
        """Exit status, output and the changes made on GitHub."""
        log = self.temp / "log"
        log.write_text("")
        (self.temp / "releases.json").write_text(json.dumps(self.published) + "\n[]\n")
        env = {**os.environ, "PATH": f"{self.temp / 'bin'}:{os.environ['PATH']}", "FAKE": str(self.temp),
               "FAIL": fail, "GITHUB_REPOSITORY": "owner/app", "RELEASE_TAG": tag}
        result = subprocess.run(["bash", str(HERE / name)], env=env, capture_output=True, text=True)
        return result.returncode, result.stdout, log.read_text().split()

    def test_choose_version(self):
        self.assertEqual((0, "tag=v1.0.0\nversion_code=200000\nversion_name=1.0.0\n", []),
                         self.script("choose-version.sh"))
        (self.root / "CHANGELOG.md").unlink()
        self.assertEqual((1, "", []), self.script("choose-version.sh"))

    def test_publish_release(self):
        status, _, changes = self.script("publish-release.sh")
        self.assertEqual((0, ["create-tag", "create-release"]), (status, changes))
        created = (self.temp / "created").read_text().splitlines()
        self.assertIn("distribution/filexplorer-arm64-v8a.apk", created)
        self.assertIn("--verify-tag", created)
        self.assertEqual("FileXplorer 1.0.0", created[created.index("--title") + 1])

    def test_failed_publication_is_undone(self):
        status, _, changes = self.script("publish-release.sh", fail="create-release")
        self.assertEqual((1, ["create-tag", "create-release", "delete-release", "delete-tag"]), (status, changes))
        # A tag that someone else made is left alone.
        status, _, changes = self.script("publish-release.sh", fail="create-tag")
        self.assertEqual((1, ["create-tag"]), (status, changes))

    def test_publication_repeats_the_checks_first(self):
        self.assertEqual((1, []), self.script("publish-release.sh", tag="v1.0.1")[::2])
        (self.root / "distribution/SHA256SUMS").unlink()
        self.assertEqual((1, []), self.script("publish-release.sh")[::2])
        (self.root / "distribution/SHA256SUMS").write_text("x")
        self.publish("v1.0.0")
        self.assertEqual((1, []), self.script("publish-release.sh")[::2])


if __name__ == "__main__":
    unittest.main()
