import base64
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from release_version_guard import (
    GRADLE_FILE, RELEASE_STEP, Refused, committed_version, counter_code, highest_counter_code,
    plan_release, plan_test_build, read_pages, stale_test_drafts)

HERE = Path(__file__).resolve().parent


def release(tag, draft=False, prerelease=False, **extra):
    return {"tag_name": tag, "draft": draft, "prerelease": prerelease, **extra}


def gradle(code, name):
    return f'defaultConfig {{\n    versionCode = {code}\n    versionName = "{name}"\n}}\n'


class RepositoryTest(unittest.TestCase):
    """Runs in a throwaway repository. Its first release is 1.0.0, code 200000."""

    published = ()

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.temp = Path(temporary.name)
        self.root = self.temp / "repository"
        self.root.mkdir()
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(self.root)
        self.git("init", "-q", "-b", "main")
        self.commit()
        self.prepare_version(200000, "1.0.0")

    def git(self, *arguments):
        environment = {**os.environ, "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1"}
        for role in ("AUTHOR", "COMMITTER"):
            environment[f"GIT_{role}_NAME"] = "Test"
            environment[f"GIT_{role}_EMAIL"] = "test@example.invalid"
        result = subprocess.run(["git", *arguments], env=environment, check=True, capture_output=True, text=True)
        return result.stdout.strip()

    def commit(self, count=1):
        for _ in range(count):
            self.git("commit", "-q", "--allow-empty", "-m", "change")
        self.push_main()

    def push_main(self):
        self.git("update-ref", "refs/remotes/origin/main", "main")

    def prepare_version(self, code, name):
        path = self.root / GRADLE_FILE
        path.parent.mkdir(exist_ok=True)
        path.write_text(gradle(code, name))
        self.git("add", ".")
        self.commit()

    def publish(self, tag):
        """What a release run leaves behind: the tag on HEAD and a published release."""
        self.assertEqual(tag, plan_release(tag, self.pages())[0])
        self.git("tag", tag)
        self.published = [*self.published, release(tag)]

    def pages(self, *others):
        return [[release("main-103801"), *others],
                [release("build-sources-v1", prerelease=True), *self.published]]

    def draft_build(self, *others, run=200, attempt=1):
        tag, version = plan_test_build(run, attempt, self.pages(*others))
        self.assertEqual(tag, f"test-{version.code}")
        return version

    def refused(self, text):
        return self.assertRaisesRegex(Refused, text)


class ReleaseTest(RepositoryTest):
    def test_release_uses_the_committed_version_and_must_match_its_tag(self):
        self.assertEqual(("v1.0.0", (200000, "1.0.0")), plan_release("v1.0.0", self.pages()))
        with self.refused("does not match the committed version 1.0.0"):
            plan_release("v1.0.1", self.pages())
        for tag in ("1.0.0", "v1.0", "v1.0.0-rc1", "v01.0.0", "v1.0.0\n", "v١.0.0", "main-200000"):
            with self.subTest(tag=tag), self.refused("invalid release tag"):
                plan_release(tag, self.pages())

    def test_failed_release_can_run_again_but_a_published_one_cannot(self):
        self.git("tag", "v1.0.0")
        plan_release("v1.0.0", self.pages())
        plan_release("v1.0.0", self.pages())
        with self.refused("already published"):
            plan_release("v1.0.0", self.pages(release("v1.0.0")))
        with self.refused("already published"):
            plan_release("v1.0.0", self.pages(release("v1.0.0", prerelease=True)))

    def test_moved_tag_cannot_replace_the_published_release(self):
        self.publish("v1.0.0")
        self.commit()
        self.git("tag", "-f", "v1.0.0")
        with self.refused("already published"):
            plan_release("v1.0.0", self.pages())

    def test_commit_must_be_on_main(self):
        self.git("switch", "-q", "-c", "side")
        self.commit()
        with self.refused("not on main"):
            plan_release("v1.0.0", self.pages())
        self.git("switch", "-q", "main")
        self.git("merge", "-q", "--no-ff", "-m", "merge", "side")
        self.push_main()
        self.git("switch", "-q", "--detach", "side")
        plan_release("v1.0.0", self.pages())
        self.git("update-ref", "-d", "refs/remotes/origin/main")
        with self.refused("cannot compare"):
            plan_release("v1.0.0", self.pages())

    def test_codes_and_names_only_go_up(self):
        self.publish("v1.0.0")
        for code, name in ((200000, "1.1.0"), (199000, "1.1.0"), (201000, "0.9.0")):
            self.prepare_version(code, name)
            with self.subTest(code=code, name=name), self.refused("not newer than published release 1.0.0"):
                plan_release(f"v{name}", self.pages())
        self.prepare_version(200500, "1.1.0")
        with self.refused("not a multiple"):
            plan_release("v1.1.0", self.pages())
        self.prepare_version(201000, "1.10.0")
        self.publish("v1.10.0")
        self.prepare_version(202000, "1.9.0")
        with self.refused("not newer than published release 1.10.0"):
            plan_release("v1.9.0", self.pages())

    def test_release_must_exceed_old_main_builds_and_every_test_build(self):
        with self.refused("not above existing build 200001"):
            plan_release("v1.0.0", self.pages(release("main-200001")))
        for draft in (True, False):
            with self.subTest(draft=draft), self.refused("not above existing build 200000"):
                plan_release("v1.0.0", self.pages(release("test-200000", draft=draft)))
        plan_release("v1.0.0", self.pages(release("test-199999", draft=True)))

    def test_hotfix_from_an_older_tag(self):
        self.publish("v1.0.0")
        self.commit(5)
        before = self.draft_build()
        self.git("switch", "-q", "-c", "hotfix", "v1.0.0")
        self.prepare_version(201000, "1.0.1")
        with self.refused("not on main"):
            plan_release("v1.0.1", self.pages())
        self.git("switch", "-q", "main")
        self.git("merge", "-q", "--no-ff", "-m", "merge", "hotfix")
        self.push_main()
        self.git("switch", "-q", "--detach", "hotfix")
        self.publish("v1.0.1")
        self.git("switch", "-q", "main")
        after = self.draft_build()
        self.assertLess(before.code, 201000)
        self.assertEqual((201006, "1.0.1+test.201006"), after)

    def test_hotfix_below_a_newer_release_is_refused(self):
        self.publish("v1.0.0")
        self.prepare_version(201000, "1.1.0")
        self.publish("v1.1.0")
        self.prepare_version(202000, "1.0.1")
        with self.refused("not newer than published release 1.1.0"):
            plan_release("v1.0.1", self.pages())


class DraftTestBuildTest(RepositoryTest):
    def test_before_the_first_release_run_numbers_continue(self):
        self.assertEqual((120001, "1.0.0-test.120001"), self.draft_build())
        # Two builds of one commit still differ.
        self.assertEqual(120101, self.draft_build(release("test-120001", draft=True), run=201).code)
        # A tag alone is not a release: a held or failed release must install over this build.
        self.git("tag", "v1.0.0")
        self.commit()
        self.assertEqual(120101, self.draft_build(run=201).code)

    def test_before_the_first_release_codes_stay_between_existing_builds_and_that_release(self):
        with self.refused("not above existing build 103801"):
            self.draft_build(run=38, attempt=1)
        with self.refused("not above existing build 120001"):
            self.draft_build(release("test-120001", draft=True), run=199, attempt=99)
        self.assertEqual(199999, self.draft_build(run=999, attempt=99).code)
        with self.refused("not below the first release"):
            self.draft_build(run=1000, attempt=1)
        for run, attempt in ((0, 1), (200, 0), (200, 100)):
            with self.subTest(run=run, attempt=attempt), self.refused("outside supported range"):
                self.draft_build(run=run, attempt=attempt)

    def test_builds_and_releases_install_over_each_other_in_order(self):
        order = [103801, self.draft_build().code]
        drafts = [release("test-120001", draft=True)]
        self.publish("v1.0.0")
        order.append(200000)
        for _ in range(2):
            self.commit()
            version = self.draft_build(*drafts)
            self.assertEqual(f"1.0.0+test.{version.code}", version.name)
            drafts.append(release(f"test-{version.code}", draft=True))
            order.append(version.code)
        # The version commit of the next release does not move its test builds past it.
        self.prepare_version(201000, "1.1.0")
        order.append(self.draft_build(*drafts).code)
        drafts.append(release(f"test-{order[-1]}", draft=True))
        plan_release("v1.1.0", self.pages(*drafts))
        self.publish("v1.1.0")
        order.append(201000)
        self.commit()
        order.append(self.draft_build(*drafts).code)
        self.assertEqual([103801, 120001, 200000, 200001, 200002, 200003, 201000, 201001], order)

    def test_two_builds_of_one_commit(self):
        self.publish("v1.0.0")
        with self.refused("this commit is release v1.0.0"):
            self.draft_build()
        self.commit()
        self.assertEqual(200001, self.draft_build().code)
        with self.refused("not above existing build 200001. Download that one"):
            self.draft_build(release("test-200001", draft=True))

    def test_range_is_one_to_999_merges_to_main(self):
        self.publish("v1.0.0")
        self.git("switch", "-q", "-c", "side")
        self.commit(3)
        self.git("switch", "-q", "main")
        self.git("merge", "-q", "--no-ff", "-m", "merge", "side")
        self.assertEqual(200001, self.draft_build().code)
        stream = "".join(
            f"commit refs/heads/main\ncommitter T <t@example.invalid> {1_800_000_000 + n} +0000\ndata 0\n"
            + ("from refs/heads/main^0\n" if n == 0 else "") + "\n" for n in range(998))
        subprocess.run(["git", "fast-import", "--quiet"], input=stream, text=True, check=True)
        self.assertEqual(200999, self.draft_build().code)
        self.commit()
        with self.refused("1000 commits on main since v1.0.0"):
            self.draft_build()

    def test_commit_must_contain_the_latest_release(self):
        old = self.git("rev-parse", "HEAD")
        self.publish("v1.0.0")
        self.prepare_version(201000, "1.1.0")
        self.publish("v1.1.0")
        self.git("switch", "-q", "--detach", old)
        with self.refused("does not contain release v1.1.0"):
            self.draft_build()

    def test_moved_or_deleted_release_tag_stops_builds(self):
        self.publish("v1.0.0")
        self.prepare_version(201000, "1.1.0")
        self.git("tag", "-f", "v1.0.0")
        with self.refused("points at version 1.1.0"):
            self.draft_build()
        self.git("tag", "-d", "v1.0.0")
        with self.refused("missing from this clone"):
            self.draft_build()
        # GitHub turns the release into a draft when its tag is deleted.
        self.published = [release("v1.0.0", draft=True)]
        for plan in (self.draft_build, lambda: plan_release("v1.1.0", self.pages())):
            with self.refused("is a draft"):
                plan()

    def test_release_tag_moved_forward_cannot_lower_a_test_build(self):
        self.publish("v1.0.0")
        self.commit(3)
        drafts = [release(f"test-{self.draft_build().code}", draft=True)]
        self.git("tag", "-f", "v1.0.0")
        self.commit()
        with self.refused("not above existing build 200003"):
            self.draft_build(*drafts)

    def test_shallow_clone_is_refused(self):
        self.publish("v1.0.0")
        self.commit(2)
        shallow = self.temp / "shallow"
        self.git("clone", "-q", "--depth", "1", self.root.as_uri(), str(shallow))
        os.chdir(shallow)
        with self.refused("full clone"):
            self.draft_build()
        with self.refused("full clone"):
            plan_release("v1.0.0", self.pages())


class MetadataTest(unittest.TestCase):
    def test_this_repository_commits_a_version_that_can_be_released(self):
        version = committed_version((HERE.parents[1] / GRADLE_FILE).read_text())
        self.assertEqual(0, version.code % RELEASE_STEP)
        self.assertGreater(version.code, 103801)

    def test_committed_version_must_be_literal_and_unique(self):
        self.assertEqual((201000, "1.2.3"), committed_version(gradle(201000, "1.2.3")))
        for text in ("", gradle("code", "1.2.3"), gradle(201000, "1.2.3-dev"), gradle(201000, "1.2"),
                     gradle("201_000", "1.2.3"), gradle(1, "1.2.3") * 2, gradle(2_100_001_000, "1.2.3")):
            with self.subTest(text=text), self.assertRaises(Refused):
                committed_version(text)

    def test_highest_code_ignores_source_assets_and_unpublished_main_builds(self):
        self.assertEqual(0, highest_counter_code([]))
        pages = [[release("build-sources-v1"), release("main-199999", draft=True)],
                 [release("main-103801"), release("main-200001", prerelease=True), release("main-103701")]]
        self.assertEqual(103801, highest_counter_code(pages))
        pages.append([release("test-114101", draft=True)])
        self.assertEqual(114101, highest_counter_code(pages))

    def test_invalid_metadata_cannot_silently_authorize_a_build(self):
        for pages in ({}, [{}], [[{}]], [[release("main-not-a-counter")]], [[release("test-latest", draft=True)]],
                      [[{"tag_name": "main-101001", "draft": 0, "prerelease": False}]]):
            with self.subTest(pages=pages), self.assertRaises(ValueError):
                highest_counter_code(pages)

    def test_counter_tags_require_android_range_and_exact_ascii(self):
        for channel in ("main", "test"):
            for rest in ("0", "2100000001", "١٠١٠٠١", "101001\n"):
                with self.subTest(channel=channel, rest=rest), self.assertRaises(Refused):
                    counter_code(f"{channel}-{rest}", channel)
            self.assertEqual(2_100_000_000, counter_code(f"{channel}-2100000000", channel))
        for tag in ("main-101001", "xtest-101001"):
            with self.subTest(tag=tag), self.assertRaises(Refused):
                counter_code(tag, "test")

    def test_page_stream_requires_complete_json(self):
        self.assertEqual([[1], []], read_pages("[1]\n[]\n"))
        for text in ("", "   ", "[] trailing", "[{", "[] [] broken"):
            with self.subTest(text=text), self.assertRaises(ValueError):
                read_pages(text)

    def test_stale_test_drafts_keep_the_two_highest_codes_and_ignore_everything_else(self):
        pages = [[release("test-114101", draft=True, id=11), release("main-114001", draft=True, id=1),
                  release("test-114301", id=2), release("test-114301", prerelease=True, id=3)],
                 [release("test-200001", draft=True, id=14), release("test-113901", draft=True, id=9),
                  release("test-114201", draft=True, id=12), release("v1.0.0", draft=True, id=20)]]
        self.assertEqual([11, 9], stale_test_drafts(pages))
        self.assertEqual([], stale_test_drafts([[release("test-114101", draft=True, id=11)]]))
        for bad in (None, "11", True, 0):
            with self.subTest(id=bad), self.assertRaises(ValueError):
                stale_test_drafts([[release("test-114101", draft=True, id=bad)]])
        with self.assertRaises(ValueError):
            stale_test_drafts([[release("test-latest", draft=True, id=5)]])


class ReleaseScriptsTest(RepositoryTest):
    """The exit codes and outputs that main-apk.yml relies on."""

    def guard(self, *arguments, releases=()):
        path = self.temp / "releases.json"
        path.write_text(json.dumps(list(releases)) + "\n[]\n")
        return subprocess.run([sys.executable, str(HERE / "release_version_guard.py"), *arguments, str(path)],
                              capture_output=True, text=True)

    def test_guard_names_an_invalid_tag_on_one_line(self):
        for tag in ("test-latest", "test-1\n::error::x", "v1\n::error::x"):
            with self.subTest(tag=tag):
                result = self.guard("release", "v1.0.0", releases=[release(tag, draft=True)])
                self.assertEqual((1, ""), (result.returncode, result.stdout))
                self.assertIn(ascii(tag), result.stderr)
                self.assertEqual(1, len(result.stderr.splitlines()))

    def test_guard_rejects_unknown_arguments(self):
        for arguments in ((), ("main-114201",), ("test", "x", "1")):
            with self.subTest(arguments=arguments):
                self.assertEqual(1, self.guard(*arguments).returncode)

    def test_guard_prints_only_stale_draft_ids(self):
        drafts = [release(f"test-{code}", draft=True, id=code) for code in (114101, 114301, 114201)]
        result = self.guard("stale-test-drafts", releases=drafts)
        self.assertEqual((0, "114101\n"), (result.returncode, result.stdout))
        result = self.guard("stale-test-drafts", releases=drafts[:2])
        self.assertEqual((0, ""), (result.returncode, result.stdout))

    def prepare(self, channel, *releases, **extra):
        output, store, notes = (self.temp / name for name in ("output", "filexplorer-release.p12", "release-notes.md"))
        for path in (output, store, notes):
            path.unlink(missing_ok=True)
        (self.temp / "releases.json").write_text(json.dumps(list(releases)))
        env = {**os.environ, "RUNNER_TEMP": str(self.temp), "GITHUB_OUTPUT": str(output), "GITHUB_REF_NAME": "main",
               "GITHUB_RUN_NUMBER": "142", "GITHUB_RUN_ATTEMPT": "1", "FILEXPLORER_RELEASE_CHANNEL": channel,
               "FILEXPLORER_KEYSTORE_BASE64": base64.b64encode(b"dummy").decode(), **extra}
        result = subprocess.run(["bash", str(HERE / "prepare-release.sh")], env=env, capture_output=True, text=True)
        return (result.returncode, output.read_text() if output.exists() else "", store.exists(),
                notes.read_text() if notes.exists() else "")

    def test_prepare_release_for_each_channel(self):
        refused = (1, "", False, "")
        old = release("main-103801")
        self.assertEqual((0, "tag=test-114201\nversion_code=114201\nversion_name=1.0.0-test.114201\n", True, ""),
                         self.prepare("test", old))
        self.assertEqual(refused, self.prepare("test", release("test-114201", draft=True)))
        self.assertEqual(refused, self.prepare("main", old))
        self.assertEqual(refused, self.prepare("release", old))
        # Without release notes there is no release.
        self.assertEqual(refused, self.prepare("release", old, GITHUB_REF_NAME="v1.0.0"))
        (self.root / "CHANGELOG.md").write_text("## [1.0.0]\n\nFirst.\n")
        status, output, stored, notes = self.prepare("release", old, GITHUB_REF_NAME="v1.0.0")
        self.assertEqual((0, "tag=v1.0.0\nversion_code=200000\nversion_name=1.0.0\n", True), (status, output, stored))
        self.assertTrue(notes.startswith("First.\n"))
        self.assertIn(self.git("rev-parse", "HEAD"), notes)


if __name__ == "__main__":
    unittest.main()
