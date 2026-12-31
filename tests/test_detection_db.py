"""Sanity checks for app/src/main/assets/detection_db.json (run: python3 -m unittest discover -s tests)."""
import json
import re
import unittest
from pathlib import Path

DB = Path(__file__).resolve().parent.parent / "app/src/main/assets/detection_db.json"
PKG = re.compile(r"^[a-z][a-z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$")
# Canonical stored form: uppercase hex, colon-separated byte pairs.
SHA256 = re.compile(r"^([0-9A-F]{2}:){31}[0-9A-F]{2}$")
SHA1 = re.compile(r"^([0-9A-F]{2}:){19}[0-9A-F]{2}$")


class DetectionDbTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.db = json.loads(DB.read_text(encoding="utf-8"))
        cls.apps = cls.db["apps"]

    def test_top_level_fields(self):
        for key in ("version", "updatedAt", "apps"):
            self.assertIn(key, self.db)
        self.assertTrue(self.apps)

    def test_required_fields(self):
        for a in self.apps:
            for key in ("packageName", "nameEn", "category", "verification"):
                self.assertTrue(a.get(key), f"{a.get('packageName')} missing {key}")

    def test_package_names_valid_and_unique(self):
        seen = set()
        for a in self.apps:
            for p in [a["packageName"], *a.get("alternativePackages", [])]:
                self.assertRegex(p, PKG)
                self.assertNotIn(p, seen, f"duplicate package {p}")
                seen.add(p)

    def test_website_is_https(self):
        for a in self.apps:
            if a.get("website"):
                self.assertTrue(a["website"].startswith("https://"), a["packageName"])

    def test_certificate_hashes_wellformed(self):
        for a in self.apps:
            for h in a.get("certificateSha256", []):
                self.assertRegex(h, SHA256, a["packageName"])
            for h in a.get("certificateSha1", []):
                self.assertRegex(h, SHA1, a["packageName"])

    def test_verification_value_is_known(self):
        for a in self.apps:
            self.assertIn(a["verification"], {"VERIFIED", "PROBABLE", "UNCERTAIN"}, a["packageName"])

    def test_domains_are_bare_lowercase_hostnames(self):
        host = re.compile(r"^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$")
        for a in self.apps:
            for d in a.get("domains", []):
                self.assertRegex(d, host, a["packageName"])

    def test_website_host_is_listed_in_domains(self):
        for a in self.apps:
            if a.get("website") and a.get("domains"):
                h = re.sub(r"^https://(www\.)?", "", a["website"]).split("/")[0].lower()
                self.assertTrue(any(h == d or h.endswith("." + d) for d in a["domains"]), a["packageName"])

    def test_no_duplicate_aliases_or_domains(self):
        for a in self.apps:
            for key in ("nameAliases", "domains", "alternativePackages"):
                vals = a.get(key, [])
                self.assertEqual(len(vals), len(set(vals)), f"{a['packageName']}: duplicate in {key}")


if __name__ == "__main__":
    unittest.main()
