import unittest
from release_version_guard import main_code, newer_test_build, newer_than_published, read_pages, stale_test_drafts, test_build_code


def release(tag, draft=False, prerelease=False, **extra):
    return {"tag_name": tag, "draft": draft, "prerelease": prerelease, **extra}


class ReleaseVersionGuardTest(unittest.TestCase):
    def test_older_run_rerun_and_same_counter_cannot_replace_a_newer_update(self):
        pages = [[release("main-101001")], [release("main-103001")]]
        self.assertFalse(newer_than_published("main-101099", pages))
        self.assertFalse(newer_than_published("main-103001", pages))
        self.assertTrue(newer_than_published("main-103002", pages))

    def test_pagination_checks_higher_release_even_when_not_first_page(self):
        self.assertFalse(newer_than_published("main-104001", [[release("main-102001")], [release("main-105001")]]))

    def test_source_assets_drafts_and_prereleases_do_not_define_normal_update_counter(self):
        pages = [[release("build-sources-v1"), release("main-199999", draft=True), release("main-200001", prerelease=True)]]
        self.assertTrue(newer_than_published("main-101001", pages))
        self.assertTrue(newer_than_published("main-101001", []))

    def test_invalid_metadata_cannot_silently_authorize_publication(self):
        for pages in ({}, [{}], [[{}]], [[release("main-not-a-counter")]], [[{"tag_name": "main-101001", "draft": 0, "prerelease": False}]]):
            with self.subTest(pages=pages), self.assertRaises(ValueError):
                newer_than_published("main-102001", pages)

    def test_cli_page_stream_requires_complete_json_and_checks_every_page(self):
        pages = read_pages('[{"tag_name":"main-103001","draft":false,"prerelease":false}]\n[]\n')
        self.assertFalse(newer_than_published("main-102001", pages))
        for text in ("", "   ", "[] trailing", "[{", "[] [] broken"):
            with self.subTest(text=text), self.assertRaises(ValueError):
                read_pages(text)

    def test_candidate_requires_android_range_and_exact_ascii_tag(self):
        for tag in ("main-0", "main-2100000001", "main-١٠١٠٠١", "other-101001", "main-101001\n", "test-101001"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                main_code(tag)
        self.assertEqual(2_100_000_000, main_code("main-2100000000"))
        for tag in ("test-0", "test-2100000001", "test-101001\n", "main-101001", "xtest-101001"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                test_build_code(tag)
        self.assertEqual(114_101, test_build_code("test-114101"))

    def test_main_release_must_exceed_installed_test_builds_including_drafts(self):
        published = [release("main-103801")]
        for draft in (True, False):
            pages = [published + [release("test-114101", draft=draft)]]
            with self.subTest(draft=draft):
                self.assertFalse(newer_than_published("main-114001", pages))
                self.assertFalse(newer_than_published("main-114101", pages))
                self.assertTrue(newer_than_published("main-114201", pages))

    def test_test_build_must_exceed_latest_release_and_every_test_build(self):
        pages = [[release("main-103801"), release("main-199999", draft=True), release("main-200001", prerelease=True)]]
        self.assertFalse(newer_test_build("test-103801", pages))
        self.assertTrue(newer_test_build("test-114101", pages))
        pages[0].append(release("test-114101", draft=True))
        self.assertFalse(newer_test_build("test-114101", pages))
        self.assertFalse(newer_test_build("test-114001", pages))
        self.assertTrue(newer_test_build("test-114102", pages))
        for tag in ("main-114201", "test-x"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                newer_test_build(tag, pages)

    def test_stale_test_drafts_keep_the_two_highest_codes_and_ignore_everything_else(self):
        pages = [[release("test-114101", draft=True, id=11), release("main-114001", draft=True, id=1),
                  release("test-114301", id=2), release("test-114301", prerelease=True, id=3)],
                 [release("test-114401", draft=True, id=14), release("test-113901", draft=True, id=9),
                  release("test-114201", draft=True, id=12)]]
        self.assertEqual([11, 9], stale_test_drafts(pages))
        self.assertEqual([], stale_test_drafts([[release("test-114101", draft=True, id=11)]]))
        for bad in (None, "11", True, 0):
            with self.subTest(id=bad), self.assertRaises(ValueError):
                stale_test_drafts([[release("test-114101", draft=True, id=bad)]])
        with self.assertRaises(ValueError):
            stale_test_drafts([[release("test-latest", draft=True, id=5)]])


if __name__ == "__main__":
    unittest.main()
