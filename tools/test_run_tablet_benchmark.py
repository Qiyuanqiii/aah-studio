"""Capture am instrument arguments at the adb boundary; never contact a device."""
import io
import sys
import tempfile
import unittest
from contextlib import redirect_stderr
from pathlib import Path
from unittest.mock import patch

import run_tablet_benchmark as runner


class InstrumentationCaptured(Exception):
    pass


class TabletBenchmarkArgumentsTest(unittest.TestCase):
    def command(self, cases, allow=False):
        with tempfile.TemporaryDirectory() as temp:
            argv = ["run_tablet_benchmark.py", "--serial", "fixture-device", "--source", "fixture",
                    "--cases", cases, "--output", str(Path(temp) / "log.txt")]
            if allow:
                argv.append("--allow-project-fixture")
            with patch.object(sys, "argv", argv), patch.object(runner, "sample"), \
                    patch.object(runner.subprocess, "check_output", return_value="package:dev.aah uid:10888\n"), \
                    patch.object(runner.subprocess, "Popen", side_effect=InstrumentationCaptured) as launch:
                with self.assertRaises(InstrumentationCaptured):
                    runner.main()
                cmd = launch.call_args.args[0]
                self.assertEqual(cmd[cmd.index("aahCases") + 1], cases)
                return cmd

    def test_authorized_project_cases_forward_device_opt_in(self):
        for cases in ("rebuild", "apk", "read,rebuild", "apk,rebuild"):
            with self.subTest(cases=cases):
                cmd = self.command(cases, allow=True)
                self.assertEqual(cmd.count("projectRecovery"), 1)
                i = cmd.index("projectRecovery")
                self.assertEqual(cmd[i - 1:i + 2], ["-e", "projectRecovery", "true"])

    def test_ordinary_cases_do_not_need_or_forward_opt_in(self):
        for allow in (False, True):
            with self.subTest(allow=allow):
                self.assertNotIn("projectRecovery", self.command("read,java", allow))

    def test_missing_opt_in_rejected_before_device_or_output_access(self):
        for cases in ("rebuild", "apk", "java,rebuild"):
            with self.subTest(cases=cases), tempfile.TemporaryDirectory() as temp:
                output = Path(temp) / "log.txt"
                argv = ["run_tablet_benchmark.py", "--serial", "fixture-device", "--source", "fixture",
                        "--cases", cases, "--output", str(output)]
                errors = io.StringIO()
                with patch.object(sys, "argv", argv), patch.object(runner.subprocess, "check_output",
                        side_effect=AssertionError("unexpected adb call")) as adb, \
                        redirect_stderr(errors), self.assertRaises(SystemExit) as stopped:
                    runner.main()
                self.assertEqual(stopped.exception.code, 2)
                self.assertIn("--allow-project-fixture", errors.getvalue())
                adb.assert_not_called()
                self.assertFalse(output.exists())
