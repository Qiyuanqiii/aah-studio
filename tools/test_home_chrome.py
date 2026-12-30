"""Translation and CI-evidence guardrails for the two-language chat shell."""
from collections import Counter
from pathlib import Path
import re
from unittest import TestCase
from unittest.mock import patch
import xml.etree.ElementTree as ET

try:
    from . import ci_home_chrome as runner, ci_home_plan as plan_runner
except ImportError:
    import ci_home_chrome as runner
    import ci_home_plan as plan_runner


ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / "engine-lab/src/main"


class CatalogTest(TestCase):
    def test_languages_share_unique_keys_and_positional_arguments(self):
        def load(folder):
            names = [n.get("name") for path in (BASE / "res" / folder).glob("*.xml")
                     for n in ET.parse(path).getroot() if n.tag == "string"]
            duplicates = [name for name, count in Counter(names).items() if count > 1 and name.startswith("studio_home_")]
            self.assertEqual([], duplicates)
            return {n.get("name"): n.text for n in ET.parse(BASE / "res" / folder / "studio_home_chrome.xml").getroot()}

        zh, en = load("values"), load("values-en")
        self.assertEqual(zh.keys(), en.keys())
        for key in zh:
            with self.subTest(key=key):
                self.assertTrue(zh[key] and en[key])
                self.assertNotRegex(en[key], r"[\u3400-\u9fff]")
                self.assertEqual(sorted(re.findall(r"%(\d+)\$([sd])", zh[key])),
                                 sorted(re.findall(r"%(\d+)\$([sd])", en[key])))
                self.assertNotRegex(en[key], r"%(?!\d+\$[sd]|%)")

    def test_the_measured_scenario_and_evidence_gate_are_wired(self):
        ui = ROOT / "app/src/androidTest/java/dev/aah/StudioHomeChromeDeviceTest.kt"
        cls, method = runner.CASE.split("#")
        self.assertEqual(cls.rsplit(".", 1)[-1], ui.stem)
        self.assertIn("@Test fun " + method + "()", ui.read_text())
        gate = (ROOT / ".github/workflows/android.yml").read_text()
        self.assertIn("bash tools/ci_emulator.sh --message-save && python tools/ci_home_chrome.py", gate)


class EmulatorGuardTest(TestCase):
    def select(self, avd="aah-message-save-ci", private="[]", fail_on=None):
        calls = []
        def shell(*args):
            calls.append(args)
            if args[0] == "getprop":
                return {"ro.kernel.qemu": "1", "ro.product.cpu.abi": "x86_64", "ro.build.version.sdk": "35"}[args[1]]
            if args == ("am", "get-current-user"):
                return "0"
            if args[2] == "get-app-locales":
                return "Locales for dev.aah for user 0 are " + private
            return ""
        def run(tag):
            calls.append(("run", tag))
            if tag == fail_on:
                raise RuntimeError("fixture")
        with patch.object(runner.ci_ui, "shell", side_effect=shell), \
                patch.object(runner.ci_ui, "adb", return_value=(avd + "\r\nOK\r\n").encode()), \
                patch.object(runner.ci_ui, "OUTPUT"), patch.object(runner, "exercise", side_effect=run):
            if avd != "aah-message-save-ci" or private != "[]":
                with self.assertRaises(SystemExit):
                    runner.main()
            elif fail_on:
                with self.assertRaisesRegex(RuntimeError, "fixture"):
                    runner.main()
            else:
                runner.main()
        return calls

    def test_refuses_other_device_or_existing_locale_before_mutation(self):
        for calls in [self.select(avd="ordinary"), self.select(private="[ja-JP]")]:
            self.assertFalse(any("set-app-locales" in call or "run" in call for call in calls))

    def test_runs_both_real_locales_restoring_the_initial_empty_setting_on_failure(self):
        for failure in (None, "zh-CN"):
            calls = self.select(fail_on=failure)
            self.assertEqual([("run", "en-US"), ("run", "zh-CN")], [c for c in calls if c[0] == "run"])
            self.assertEqual(("cmd", "locale", "set-app-locales", "dev.aah", "--user", "0"), calls[-1])

class PlanEmulatorGuardTest(TestCase):
    def run_fixture(self, name="aah-home-plan-ci", packages="", failure=False):
        calls = []
        def shell(*args):
            calls.append(args)
            if args[0] == "getprop":
                return {"ro.kernel.qemu": "1", "ro.product.cpu.abi": "x86_64", "ro.build.version.sdk": "35"}[args[1]]
            if args == ("am", "get-current-user"):
                return "0"
            if args == ("pm", "list", "packages"):
                return packages
            return ""
        def adb(*args):
            calls.append(args)
            if args == ("emu", "avd", "name"):
                return (name + "\r\nOK\r\n").encode()
            return b""
        def exercise(tag, case, profile, size, density, width, shots, log_prefix, **kwargs):
            self.assertEqual(plan_runner.CASE, case)
            self.assertEqual("studioHomePlan", kwargs["opt_in"])
            self.assertEqual({"home-plan-" + tag.split("-")[0]}, shots)
            calls.append(("exercise", tag, profile))
            if failure:
                raise RuntimeError("fixture failed")
        with patch.object(plan_runner.ci_ui, "shell", side_effect=shell), \
                patch.object(plan_runner.ci_ui, "adb", side_effect=adb), \
                patch.object(plan_runner.ci_ui, "OUTPUT"), \
                patch.object(plan_runner.ci_home_chrome, "exercise_case", side_effect=exercise):
            if name != "aah-home-plan-ci" or packages:
                with self.assertRaises(SystemExit):
                    plan_runner.main()
            elif failure:
                with self.assertRaisesRegex(RuntimeError, "fixture failed"):
                    plan_runner.main()
            else:
                plan_runner.main()
        return calls

    def test_no_install_or_locale_change_on_wrong_device_or_existing_app(self):
        for calls in (self.run_fixture(name="ordinary"), self.run_fixture(packages="package:dev.aah"),
                      self.run_fixture(packages="package:dev.aah.test")):
            self.assertFalse(any(c[0] in {"install", "exercise"} or "set-app-locales" in c for c in calls))

    def test_exact_phone_tablet_locales_and_always_restore_locale(self):
        calls = self.run_fixture()
        self.assertEqual([("exercise", tag, profile) for tag in ("en-US", "zh-CN") for profile in ("phone", "tablet")],
                         [c for c in calls if c[0] == "exercise"])
        restore = ("cmd", "locale", "set-app-locales", "dev.aah", "--user", "0")
        self.assertEqual(restore, calls[-1])
        self.assertEqual(restore, self.run_fixture(failure=True)[-1])


class SafChromeGateTest(TestCase):
    def test_both_languages_require_actual_text_zip_and_expired_artifacts(self):
        case = "dev.aah.StudioSafDeviceTest#selectedExpiredAndRemoveLabelsFollowTheUiLanguage"
        with patch.object(runner, "exercise_case") as execute:
            for tag, language in (("en-US", "en"), ("zh-CN", "zh")):
                execute.reset_mock()
                runner.exercise(tag)
                calls = [c for c in execute.call_args_list if c.args[1] == case]
                self.assertEqual(1, len(calls))
                self.assertEqual((tag, case, "phone", runner.SIZE, "440", 393,
                    {f"home-saf-{status}-{language}" for status in ("text", "zip", "expired", "restore-rejected")},
                    "home-saf"), calls[0].args)

    def test_both_languages_require_the_real_remove_and_restore_receipts(self):
        case = "dev.aah.StudioSafDeviceTest#newChatRestoresTheOriginalLocalAttachmentInBothLanguages"
        with patch.object(runner, "exercise_case") as execute:
            for tag, language in (("en-US", "en"), ("zh-CN", "zh")):
                execute.reset_mock()
                runner.exercise(tag)
                calls = [c for c in execute.call_args_list if c.args[1] == case]
                self.assertEqual(1, len(calls))
                self.assertEqual((tag, case, "phone", runner.SIZE, "440", 393,
                    {f"home-attachment-{status}-{language}" for status in ("removed", "restored")},
                    "home-attachment-undo"), calls[0].args)
