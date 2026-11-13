import unittest
from release_version_guard import main_code, newer_than_published, read_pages


def release(tag, draft=False, prerelease=False):
    return {"tag_name": tag, "draft": draft, "prerelease": prerelease}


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
        for tag in ("main-0", "main-2100000001", "main-١٠١٠٠١", "other-101001", "main-101001\n"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                main_code(tag)
        self.assertEqual(2_100_000_000, main_code("main-2100000000"))


if __name__ == "__main__":
    unittest.main()
