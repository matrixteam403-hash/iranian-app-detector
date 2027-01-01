"""Keep the README's published numbers in sync with the repository."""
import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
README = (ROOT / "README.md").read_text(encoding="utf-8")
DB = json.loads((ROOT / "app/src/main/assets/detection_db.json").read_text(encoding="utf-8"))


class ReadmeSyncTest(unittest.TestCase):
    def test_database_counts_match_readme(self):
        m = re.search(r"\((\d+) records, (\d+) package ids,\s+(\d+) vendor-published certificates\)", README)
        self.assertIsNotNone(m, "README database line not found")
        records = len(DB["apps"])
        pkgs = sum(1 + len(a.get("alternativePackages", [])) for a in DB["apps"])
        certs = sum(1 for a in DB["apps"] if a.get("certificateSha1") or a.get("certificateSha256"))
        self.assertEqual((records, pkgs), (int(m.group(1)), int(m.group(2))))
        self.assertEqual(certs, int(m.group(3)))

    def test_unit_test_count_matches_readme(self):
        actual = sum(p.read_text(encoding="utf-8").count("@Test")
                     for p in (ROOT / "app/src/test").rglob("*.kt"))
        badge = int(re.search(r"unit%20tests-(\d+)%20passing", README).group(1))
        self.assertEqual(actual, badge)

    def test_version_in_readme_not_stale(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        name = re.search(r'versionName\s*=\s*"([^"]+)"', gradle).group(1)
        self.assertRegex(name, r"^\d+\.\d+\.\d+$")


if __name__ == "__main__":
    unittest.main()
