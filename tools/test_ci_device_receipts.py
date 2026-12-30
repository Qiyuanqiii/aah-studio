import subprocess
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

if __package__:
    from . import ci_device_receipts as target
else:
    import ci_device_receipts as target


class DeviceReceiptsPreview(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.object(target, "OUTPUT", Path(self.enterContext(TemporaryDirectory()))))
        self.props = self.enterContext(patch.object(target, "shell", side_effect=["1", "x86_64", "", ""]))
        self.avd = self.enterContext(patch.object(target, "adb", return_value=b"aah-message-save-ci\r\nOK\r\n"))
        self.run = self.enterContext(patch.object(target.subprocess, "run"))
        self.shots = self.enterContext(patch.object(target, "screenshots"))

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
        self.props.side_effect = ["1", "x86_64", "", ""]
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
        self.assertEqual([call.args[-1] for call in self.props.call_args_list
                          if call.args[0] == "cmd"][-2:], ["zh-CN", "en-US"])
