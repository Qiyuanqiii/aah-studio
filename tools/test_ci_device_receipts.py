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
        self.props = self.enterContext(patch.object(target, "shell", side_effect=["1", "x86_64"]))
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
        self.shots.return_value = {"device-receipt-folded"}
        with self.assertRaisesRegex(ValueError, "Missing folded or expanded"):
            target.main()
        self.props.side_effect = ["1", "x86_64"]
        self.shots.return_value.add("device-receipt-details")
        target.main()
        self.assertTrue((target.OUTPUT / "device-receipts.log").is_file())
