import subprocess
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import call, patch

if __package__:
    from . import ci_device_receipts as target
else:
    import ci_device_receipts as target


class DeviceReceiptsPreview(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.object(target, "OUTPUT", Path(self.enterContext(TemporaryDirectory()))))
        self.locale = ""
        self.props = self.enterContext(patch.object(target, "shell", side_effect=self.shell))
        self.avd = self.enterContext(patch.object(target, "adb", return_value=b"aah-message-save-ci\r\nOK\r\n"))
        self.run = self.enterContext(patch.object(target.subprocess, "run"))
        self.shots = self.enterContext(patch.object(target, "screenshots"))

    def shell(self, *args):
        props = {("getprop", "ro.kernel.qemu"): "1", ("getprop", "ro.product.cpu.abi"): "x86_64",
                 ("getprop", "ro.build.version.sdk"): "35", ("am", "get-current-user"): "0"}
        if args in props:
            return props[args]
        if args == ("cmd", "locale", "get-app-locales", "dev.aah", "--user", "0"):
            return f"Locales for dev.aah for user 0 are [{self.locale}]."
        base = ("cmd", "locale", "set-app-locales", "dev.aah", "--user", "0")
        if args == base:
            self.locale = ""
        elif args[:6] == base and args[6:] in (("--locales", "en-US"), ("--locales", "zh-CN")):
            self.locale = args[-1]
        else:
            self.fail(f"Unexpected shell command: {args}")
        return ""

    def writes(self):
        return [c.args for c in self.props.call_args_list if c.args[:3] == ("cmd", "locale", "set-app-locales")]

    def test_existing_locale_refused_without_reset_or_exercise(self):
        self.locale = "fr-CA"
        with self.assertRaisesRegex(SystemExit, "no per-app locale"):
            target.main()
        self.assertEqual(self.writes(), [])
        self.assertEqual(self.locale, "fr-CA")
        self.run.assert_not_called()

    def test_restores_locale_after_second_instrumentation_fails(self):
        with patch.object(target, "exercise", side_effect=[None, RuntimeError("test failure")]) as exercise:
            with self.assertRaisesRegex(RuntimeError, "test failure"):
                target.main()
        self.assertEqual(exercise.call_args_list, [call("zh"), call("en")])
        self.assertEqual(self.locale, "")
        base = ("cmd", "locale", "set-app-locales", "dev.aah", "--user", "0")
        self.assertEqual(self.writes(), [base + ("--locales", "zh-CN"), base + ("--locales", "en-US"), base])

    def test_refuses_even_an_emulator_unless_it_is_the_disposable_fixture(self):
        self.avd.return_value = b"user-emulator\nOK\n"
        with self.assertRaises(SystemExit):
            target.main()
        self.run.assert_not_called()
        self.shots.assert_not_called()

    def test_requires_both_screenshots_and_exact_instrumentation_result(self):
        def instrumentation(cmd, *, stdout, **kwargs):
            self.assertEqual(cmd[cmd.index("studioDeviceReceipts") + 1], "true")
            case = cmd[cmd.index("class") + 1]
            cls, method = case.split("#")
            for code in (1, 0):
                stdout.write(f"INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={method}\n"
                             f"INSTRUMENTATION_STATUS_CODE: {code}\n")
            stdout.write("OK (1 test)\nINSTRUMENTATION_CODE: -1\n")
            return subprocess.CompletedProcess(cmd, 0)

        self.run.side_effect = instrumentation
        self.shots.return_value = {"device-receipt-zh-folded"}
        with self.assertRaisesRegex(ValueError, "Missing folded or expanded"):
            target.main()
        self.assertEqual(self.locale, "")
        self.props.reset_mock()
        self.shots.side_effect = [
            {"device-receipt-zh-folded", "device-receipt-zh-details"},
            {"device-receipt-en-folded", "device-receipt-en-details"},
        ]
        self.run.reset_mock()
        target.main()
        for language in ["zh", "en"]:
            self.assertTrue((target.OUTPUT / f"device-receipts-{language}.log").is_file())
        self.assertEqual([call.args[0][call.args[0].index("studioReceiptLanguage") + 1]
                          for call in self.run.call_args_list], ["zh", "en"])
        base = ("cmd", "locale", "set-app-locales", "dev.aah", "--user", "0")
        self.assertEqual(self.writes(), [base + ("--locales", "zh-CN"), base + ("--locales", "en-US"), base])
        self.assertEqual(self.locale, "")
