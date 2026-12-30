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

    def test_callback_text_uses_composition_resources_not_the_device_context(self):
        source = RES.parent / "java/dev/aah/lab"
        actions = (source / "StudioMessageActionsUi.kt").read_text()
        editor = (source / "StudioPromptLibraryDialog.kt").read_text()
        selectable = (source / "StudioSelectableMessageText.kt").read_text()
        for data in (actions, editor, selectable):
            self.assertNotRegex(data, r"context\.getString\(R\.string\.")
            self.assertNotRegex(data, r"Toast\.makeText\(context,\s*R\.string\.")
        for key in ("copied", "copy_error", "share_error", "share_title"):
            self.assertIn(f"stringResource(R.string.studio_message_{key})", actions)
        self.assertIn("stringResource(R.string.studio_message_quote_selection)", selectable)
        for key in ("selection_copy", "selection_select_all", "share"):
            self.assertIn(f"stringResource(R.string.studio_message_{key})", selectable)
        for action in ("copy", "shareText", "selectAll"):
            self.assertIn(f"relabel(android.R.id.{action},", selectable)

        self.assertIn("stringResource(R.string.studio_message_selection_limit, QUOTE_LIMIT)", selectable)
        self.assertIn("rememberUpdatedState(LocalResources.current)", editor)
        self.assertIn("resources.getString(R.string.studio_message_template_saved)", editor)
        self.assertIn("errorRes = R.string.studio_template_read_error", editor)
        self.assertIn("errorRes = R.string.studio_template_save_error", editor)
