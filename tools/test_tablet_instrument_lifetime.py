"""Real host child processes, without a device, ADB server, or model account."""
import io
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

import run_tablet_benchmark as runner


class TabletInstrumentationLifetimeTest(unittest.TestCase):
    def invoke(self, script, *, timeout=1, options=()):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        out = Path(root.name) / "test.txt"
        argv = ["test", "--serial", "offline", "--output", str(out), "--source", "preflight",
                "--timeout-seconds", str(timeout), *options]
        children = []
        # Hold the actual constructor before patching the shared subprocess module.
        popen = subprocess.Popen

        def adb(cmd, **kwargs):
            self.assertIn("instrument", cmd)
            child = popen([sys.executable, "-u", "-c", script], **kwargs)
            children.append(child)
            return child

        def run():
            with patch.object(sys, "argv", argv), patch.object(runner, "sample"), \
                    patch.object(runner.subprocess, "check_output", return_value="package:dev.aah uid:10888\n"), \
                    patch.object(runner.subprocess, "Popen", side_effect=adb), patch("sys.stdout", new=io.StringIO()):
                runner.main()
        return run, out, children

    def test_partial_transcript_retained_and_stalled_client_reaped(self):
        run, out, children = self.invoke("import time; print('entered fixture'); time.sleep(20)")
        with self.assertRaisesRegex(RuntimeError, "timed out"):
            run()
        self.assertEqual("entered fixture\n", out.read_text())
        self.assertIsNotNone(children[0].returncode)

    def test_watches_client_even_after_it_closes_stdout(self):
        run, _, children = self.invoke("import os, time; os.close(1); time.sleep(20)")
        started = time.monotonic()
        with self.assertRaisesRegex(RuntimeError, "timed out"):
            run()
        self.assertLess(time.monotonic() - started, 10)
        self.assertIsNotNone(children[0].returncode)

    def test_invalid_live_frame_preserves_exception_and_does_not_wait_for_device(self):
        frame = "INSTRUMENTATION_STATUS: aahStep={not-json"
        run, out, children = self.invoke(f"import time; print({frame!r}); time.sleep(20)", timeout=30)
        started = time.monotonic()
        with self.assertRaises(runner.json.JSONDecodeError):
            run()
        self.assertLess(time.monotonic() - started, 10)
        self.assertEqual(frame + "\n", out.read_text())
        self.assertIsNotNone(children[0].returncode)

    def test_success_waits_for_real_exit_without_timing_out(self):
        frame = ("INSTRUMENTATION_STATUS: aahScreen=resumed\nINSTRUMENTATION_STATUS: aahPreflight=fixture\n"
                 "OK (1 test)\nINSTRUMENTATION_CODE: -1")
        run, out, children = self.invoke(f"print({frame!r})", timeout=20)
        run()
        self.assertEqual(frame + "\n", out.read_text())
        self.assertEqual(0, children[0].returncode)

    def test_invalid_deadline_is_rejected_before_adb(self):
        for value in ("0", "-1", "not-a-duration"):
            run, out, children = self.invoke("", options=("--timeout-seconds", value))
            with self.subTest(value=value), patch("sys.stderr", new=io.StringIO()), self.assertRaises(SystemExit):
                run()
            self.assertEqual([], children)
            self.assertFalse(out.exists())
