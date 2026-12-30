"""Guard the user-visible English and Chinese strings scoped to message actions and Appearance."""
from collections import Counter
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET


RES = Path(__file__).resolve().parents[1] / "engine-lab/src/main/res"


class StudioSurfaceStringsTest(unittest.TestCase):
    @staticmethod
    def read(folder):
        entries = ET.parse(RES / folder / "studio_surface_strings.xml").getroot().findall("string")
        items = {entry.attrib["name"]: "".join(entry.itertext()) for entry in entries}
        if len(items) != len(entries):
            raise AssertionError(f"Duplicate string name in {folder}")
        return items

    def test_languages_cover_the_same_controls_without_mixed_english_labels(self):
        zh, en = self.read("values"), self.read("values-en")
        self.assertEqual(set(zh), set(en))
        self.assertTrue(zh)
        for key in zh:
            with self.subTest(key=key):
                self.assertRegex(zh[key], r"[\u3400-\u9fff]")
                self.assertRegex(en[key], r"[A-Za-z]")
                self.assertNotRegex(en[key], r"[\u3400-\u9fff]")

    def test_translators_can_reorder_but_not_drop_or_change_format_arguments(self):
        zh, en = self.read("values"), self.read("values-en")
        slots = re.compile(r"%(\d+\$[ds])")
        for key, source in zh.items():
            with self.subTest(key=key):
                self.assertEqual(Counter(slots.findall(source)), Counter(slots.findall(en[key])))
