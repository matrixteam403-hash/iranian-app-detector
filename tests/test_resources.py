"""Well-formedness checks for Android XML resources and the manifest."""
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

RES = Path(__file__).resolve().parent.parent / "app/src/main"


class ResourceXmlTest(unittest.TestCase):
    def test_all_xml_is_well_formed(self):
        files = list(RES.rglob("*.xml"))
        self.assertTrue(files)
        for f in files:
            with self.subTest(file=str(f.relative_to(RES))):
                ET.parse(f)

    def test_string_names_are_unique(self):
        for f in (RES / "res").glob("values*/strings.xml"):
            names = [e.get("name") for e in ET.parse(f).getroot().iter("string")]
            with self.subTest(file=str(f.relative_to(RES))):
                self.assertEqual(len(names), len(set(names)))

    def test_manifest_has_application(self):
        root = ET.parse(RES / "AndroidManifest.xml").getroot()
        self.assertIsNotNone(root.find("application"))


if __name__ == "__main__":
    unittest.main()
