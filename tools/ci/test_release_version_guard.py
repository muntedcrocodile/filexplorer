# SPDX-License-Identifier: AGPL-3.0-or-later
import hashlib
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
        with self.refused("already exists without a release. Prepare a new version") as caught:
            self.plan()
        # The tag rules refuse this command, so do not advise it.
        self.assertNotIn("git push", str(caught.exception))
        self.prepare_version(201000, "1.0.1")
        self.assertEqual("v1.0.1", self.plan()[0])

    def test_version_must_be_above_a_deleted_release(self):
        self.prepare_version(203000, "1.3.0")
        self.publish("v1.3.0")
        self.published = []
        for code, name in ((202000, "1.2.1"), (204000, "1.2.1"), (203000, "1.4.0")):
            self.prepare_version(code, name)
            with self.subTest(code=code, name=name), self.refused(r"not newer than tag v1\.3\.0 \(203000\)"):
                self.plan()
        self.prepare_version(204000, "1.3.1")
        self.assertEqual("v1.3.1", self.plan()[0])

    def test_version_tag_that_cannot_be_read_is_refused(self):
        self.git("tag", "v1.0")  # not a version tag of ours
        self.assertEqual("v1.0.0", self.plan()[0])
        empty = self.git("commit-tree", self.git("hash-object", "-t", "tree", "-w", os.devnull), "-m", "empty")
        self.git("tag", "v0.1.0", empty)
        with self.refused("v0.1.0 has no release, and its commit has no readable version"):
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
        with self.refused("points at version 1.1.0.*gh release delete v1.0.0, leave the tag"):
            self.plan()
        # Following that advice clears the way, for a version above everything the tag shows.
        published, self.published = self.published, []
        with self.refused(r"not newer than tag v1\.0\.0 \(201000\)"):
            self.plan()
        self.prepare_version(202000, "1.1.0")
        self.assertEqual("v1.1.0", self.plan()[0])
        self.published = published
        self.git("tag", "-d", "v1.0.0")
        with self.refused("missing from this clone"):
            self.plan()
        # GitHub turns the release into a draft when its tag is deleted.
        self.published = [release("v1.0.0", draft=True)]
        with self.refused("a draft release v1.0.0 exists.*gh release delete v1.0.0.*prepare a new version"):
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
  *'releases?per_page=100')
    if grep -q create-draft "$FAKE/log"; then cat "$FAKE/releases-after.json"; else cat "$FAKE/releases.json"; fi ;;
  'api repos/owner/app/releases -f tag_name=v1.0.0 -f target_commitish='*' -F draft=true --jq .id')
    printf '%s\n' "$@" > "$FAKE/created"; change create-draft && echo 7 ;;
  'api --method POST https://uploads.github.com/repos/owner/app/releases/7/assets?name='*) change upload ;;
  'api repos/owner/app/releases/7 --jq .draft') cat "$FAKE/still-draft" ;;
  'api repos/owner/app/releases/7') cat "$FAKE/draft.json" ;;
  'api repos/owner/app/git/matching-refs/tags/v1.0.0') cat "$FAKE/tags.json" ;;
  'api --method DELETE repos/owner/app/releases/7') change delete-draft ;;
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
        for name in ("filexplorer-arm64-v8a.apk", "SHA256SUMS", "apk-signature.txt",
                     "filexplorer-terminal-sources.tar"):
            (self.root / "distribution" / name).write_text("x")

    def script(self, name, fail="", tag="v1.0.0"):
        """Exit status, output and the changes made on GitHub."""
        log = self.temp / "log"
        log.write_text("")
        (self.temp / "releases.json").write_text(json.dumps(self.published) + "\n[]\n")
        env = {**os.environ, "PATH": f"{self.temp / 'bin'}:{os.environ['PATH']}", "FAKE": str(self.temp),
               "FAIL": fail, "GITHUB_REPOSITORY": "owner/app", "RELEASE_TAG": tag}
        result = subprocess.run(["bash", str(HERE / name)], env=env, capture_output=True, text=True)
        self.stderr = result.stderr
        return result.returncode, result.stdout, log.read_text().split()

    def test_choose_version(self):
        self.assertEqual((0, "tag=v1.0.0\nversion_code=200000\nversion_name=1.0.0\n", []),
                         self.script("choose-version.sh"))
        (self.root / "CHANGELOG.md").unlink()
        self.assertEqual((1, "", []), self.script("choose-version.sh"))

    def draft(self, drafts=(7,), **changes):
        """What GitHub returns for a good draft, with changes. DRAFTS are the ids of all drafts at the end."""
        assets = [{"name": path.name, "state": "uploaded",
                   "digest": "sha256:" + hashlib.sha256(path.read_bytes()).hexdigest()}
                  for path in (self.root / "distribution").iterdir()]
        (self.temp / "tags.json").write_text(json.dumps([{"ref": "refs/tags/v1.0.0-other"}]))
        (self.temp / "still-draft").write_text("true\n")
        after = [[{"id": 1, "draft": False}], [{"id": number, "draft": True} for number in drafts]]
        (self.temp / "releases-after.json").write_text("\n".join(map(json.dumps, after)))
        (self.temp / "draft.json").write_text(json.dumps({
            "id": 7, "draft": True, "tag_name": "v1.0.0", "target_commitish": self.git("rev-parse", "HEAD"),
            "assets": assets, **changes}))
        return assets

    def test_draft_release(self):
        self.draft()
        status, output, changes = self.script("draft-release.sh")
        self.assertEqual((0, ["create-draft", "upload", "upload", "upload", "upload"]), (status, changes))
        commit = self.git("rev-parse", "HEAD")
        created = (self.temp / "created").read_text().splitlines()
        self.assertIn(f"target_commitish={commit}", created)
        self.assertIn("name=FileXplorer 1.0.0", created)
        self.assertIn(commit, output)
        self.assertEqual("", self.git("tag"))

    def test_incomplete_draft_is_removed(self):
        self.draft()
        self.assertEqual((1, ["create-draft"]), self.script("draft-release.sh", fail="create-draft")[::2])
        self.assertEqual((1, ["create-draft", "upload", "delete-draft"]),
                         self.script("draft-release.sh", fail="upload")[::2])

    def test_draft_that_reads_back_wrong_is_removed(self):
        removed = (1, ["create-draft", "upload", "upload", "upload", "upload", "delete-draft"])
        good = self.draft()
        for changes in ({"target_commitish": "main"}, {"draft": False}, {"tag_name": "v1.0.1"},
                        {"assets": good[1:]}, {"assets": good + good[:1]},
                        {"assets": [{**good[0], "digest": None}, *good[1:]]},
                        {"assets": [{**good[0], "digest": good[0]["digest"][:-1] + "g"}, *good[1:]]},
                        {"assets": [{**good[0], "state": "starter"}, *good[1:]]}):
            with self.subTest(changes=changes):
                self.draft(**changes)
                self.assertEqual(removed, self.script("draft-release.sh")[::2])
                self.assertIn("Draft refused: ", self.stderr)
        with self.subTest("a tag appeared"):
            self.draft()
            (self.temp / "tags.json").write_text(json.dumps([{"ref": "refs/tags/v1.0.0"}]))
            self.assertEqual(removed, self.script("draft-release.sh")[::2])
            self.assertIn("Draft refused: tag v1.0.0 was created during this run", self.stderr)

    def test_two_runs_cannot_both_leave_a_draft(self):
        for drafts in ((7, 8), (8, 7), (8,), ()):
            with self.subTest(drafts=drafts):
                self.draft(drafts)
                self.assertEqual((1, ["create-draft", "upload", "upload", "upload", "upload", "delete-draft"]),
                                 self.script("draft-release.sh")[::2])
                self.assertIn("Draft refused: it must be the only draft", self.stderr)

    def test_published_release_is_never_removed(self):
        self.draft(draft=False)
        (self.temp / "still-draft").write_text("false\n")
        self.assertEqual((1, ["create-draft", "upload", "upload", "upload", "upload"]), self.script("draft-release.sh")[::2])

    def test_release_holds_only_the_four_files(self):
        self.draft()
        folder = self.root / "distribution"

        def refused():
            self.assertEqual((1, []), self.script("draft-release.sh")[::2])
            self.assertIn("does not hold exactly the four files", self.stderr)

        for name in ("apk-badging.txt", ".hidden", "SHA256SUMS\nx"):
            with self.subTest(extra=name):
                (folder / name).write_text("x")
                refused()
                (folder / name).unlink()
        (folder / "folder").mkdir()
        refused()
        (folder / "folder").rmdir()
        for path in list(folder.iterdir()):
            with self.subTest(path.name):
                path.write_text("")
                refused()
                path.unlink()
                refused()
                path.symlink_to(self.root / "CHANGELOG.md")
                refused()
                path.unlink()
                path.write_text("x")
        self.assertEqual(0, self.script("draft-release.sh")[0])

    def test_drafting_repeats_the_checks_first(self):
        self.draft()
        self.assertEqual((1, []), self.script("draft-release.sh", tag="v1.0.1")[::2])
        self.published.append(release("v1.0.0", draft=True))
        self.assertEqual((1, []), self.script("draft-release.sh")[::2])
        self.assertEqual((1, "", []), self.script("choose-version.sh"))


if __name__ == "__main__":
    unittest.main()
