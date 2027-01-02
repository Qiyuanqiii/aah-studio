"""Keep the read-only archive comparison usable in either application language."""
from collections import Counter
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET


RES = Path(__file__).resolve().parents[1] / "engine-lab/src/main/res"
SLOTS = re.compile(r"%(\d+\$[ds])")


def strings(locale):
    root = ET.parse(RES / locale / "studio_version_comparison.xml").getroot()
    items = {entry.attrib["name"]: entry for entry in root}
    if len(items) != len(root):
        raise ValueError(f"Duplicate comparison resource in {locale}")
    return items


class ArchiveComparisonStringsTest(unittest.TestCase):
    def test_comparison_messages_and_format_arguments_match(self):
        zh, en = strings("values"), strings("values-en")
        self.assertEqual(zh.keys(), en.keys())
        for name, item in zh.items():
            with self.subTest(name=name):
                self.assertEqual(item.tag, en[name].tag)
                if item.tag == "string":
                    self.assertEqual(Counter(SLOTS.findall(item.text)), Counter(SLOTS.findall(en[name].text)))
                self.assertNotRegex("".join(en[name].itertext()), r"[\u3400-\u9fff]")
        for resources in (zh, en):
            # Do not label two wholly unavailable snapshots as two matching archives.
            self.assertNotEqual(resources["studio_version_compare_no_content_either"].text,
                                resources["studio_version_compare_partial_equal"].text)

    def test_archived_count_has_a_singular_and_plural_in_english(self):
        for locale, required in (("values", {"other"}), ("values-en", {"one", "other"})):
            entries = strings(locale)["studio_version_archived_files"]
            forms = {entry.attrib["quantity"]: entry.text for entry in entries}
            self.assertTrue(required.issubset(forms))
            for value in forms.values():
                self.assertEqual(["1$d"], SLOTS.findall(value))
