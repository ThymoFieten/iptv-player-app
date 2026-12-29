import json, unittest

import release


class ReleaseTest(unittest.TestCase):
    def test_only_app_changes_reach_phones(self):
        self.assertFalse(release.reaches_phones(["README.md", ".github/workflows/checks.yml", "app/src/test/java/A.kt"]))
        self.assertTrue(release.reaches_phones(["README.md", "app/src/main/AndroidManifest.xml"]))

    def test_changed_checks_are_noticed(self):
        self.assertEqual(["ci/release.py", "REVIEW.md"], release.guards_changed(["ci/release.py", "REVIEW.md", "app/src/main/java/A.kt"]))

    def test_version_goes_up(self):
        self.assertEqual((23, "0.23"), release.next_version({"code": 22, "name": "0.22"}))
        self.assertEqual((100, "0.100"), release.next_version({"code": 99}))

    def test_every_commit_needs_a_passed_review(self):
        pulls = {
            "good": [{"merged_at": "x", "merge_commit_sha": "good", "head": {"sha": "h1"}}],
            "failed": [{"merged_at": "x", "merge_commit_sha": "failed", "head": {"sha": "h2"}}],
            "open": [{"merged_at": None, "merge_commit_sha": "open", "head": {"sha": "h1"}}],
            "other": [{"merged_at": "x", "merge_commit_sha": "good", "head": {"sha": "h1"}}],
            "direct": [],
        }
        checks = {"h1": [{"name": "Review", "conclusion": "success"}], "h2": [{"name": "Review", "conclusion": "failure"}, {"name": "Code", "conclusion": "success"}]}
        self.assertEqual(["failed", "open", "other", "direct"], release.unreviewed(pulls, pulls.get, checks.get))

    def test_readme_links(self):
        old = "[new](https://github.com/ThymoFieten/iptv-player/raw/main/iptv-player-0.22.apk) [iptv-player-0.22.apk](https://github.com/ThymoFieten/iptv-player/raw/main/iptv-player-0.22.apk) https://github.com/ThymoFieten/iptv-player/raw/main/iptv-cast-0.21.apk"
        new = release.readme(old, "0.23")
        link = "https://github.com/ThymoFieten/iptv-player/releases/download/v0.23/iptv-player.apk"
        self.assertEqual(f"[new]({link}) [iptv-player.apk]({link}) https://github.com/ThymoFieten/iptv-player/raw/main/iptv-cast-0.21.apk", new)
        self.assertIn("/v0.24/iptv-player.apk", release.readme(new, "0.24"))
        self.assertRaises(SystemExit, release.readme, "no link", "0.23")

    def test_description_is_what_the_app_reads(self):
        self.assertEqual({"code": 23, "name": "0.23", "apk": "https://x/a.apk", "sha256": "ab", "commit": "c1", "source": "s1"},
                         json.loads(release.describe(23, "0.23", "ab", "https://x/a.apk", "c1", "s1")))

    def test_bringing_back_a_version_judges_nothing_on_main(self):
        self.assertEqual(("head", "head"), release.origin({"commit": "last"}, "head", None))
        self.assertEqual(("last", "tagged"), release.origin({"commit": "last"}, "head", "tagged"))


if __name__ == "__main__":
    unittest.main()
