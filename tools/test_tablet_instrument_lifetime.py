"""Real host child processes, without a device, ADB server, or model account."""
import asyncio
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
        launch = asyncio.BaseEventLoop.subprocess_exec

        async def adb(loop, protocol, *cmd, **kwargs):
            self.assertIn("instrument", cmd)
            result = await launch(loop, protocol, sys.executable, "-u", "-c", script, **kwargs)
            children.append(result[0])
            return result

        def run():
            with patch.object(sys, "argv", argv), patch.object(runner, "sample"), \
                    patch.object(runner, "read_shell", return_value="package:dev.aah uid:10888\n"), \
                    patch.object(asyncio.BaseEventLoop, "subprocess_exec", new=adb), patch("sys.stdout", new=io.StringIO()):
                runner.main()
        return run, out, children

    def test_partial_transcript_retained_and_stalled_client_reaped(self):
        run, out, children = self.invoke("import time; print('entered fixture'); time.sleep(20)")
        with self.assertRaisesRegex(RuntimeError, "timed out"):
            run()
        self.assertEqual("entered fixture\n", out.read_text())
        self.assertIsNotNone(children[0].get_returncode())

    def test_timeout_preserves_an_unterminated_frame_without_parsing_it(self):
        fragment = "INSTRUMENTATION_STATUS: aahStep={"
        run, out, children = self.invoke(f"import sys, time; sys.stdout.write({fragment!r}); sys.stdout.flush(); time.sleep(20)")
        with self.assertRaisesRegex(RuntimeError, "timed out"):
            run()
        self.assertEqual(fragment, out.read_text())
        self.assertIsNotNone(children[0].get_returncode())

    def test_watches_client_even_after_it_closes_stdout(self):
        run, _, children = self.invoke("import os, time; os.close(1); time.sleep(20)")
        started = time.monotonic()
        with self.assertRaisesRegex(RuntimeError, "timed out"):
            run()
        self.assertLess(time.monotonic() - started, 10)
        self.assertIsNotNone(children[0].get_returncode())

    def test_invalid_live_frame_preserves_exception_and_does_not_wait_for_device(self):
        frame = "INSTRUMENTATION_STATUS: aahStep={not-json"
        run, out, children = self.invoke(f"import time; print({frame!r}); time.sleep(20)", timeout=30)
        started = time.monotonic()
        with self.assertRaises(runner.json.JSONDecodeError):
            run()
        self.assertLess(time.monotonic() - started, 10)
        self.assertEqual(frame + "\n", out.read_text())
        self.assertIsNotNone(children[0].get_returncode())

    def test_success_waits_for_real_exit_without_timing_out(self):
        frame = ("INSTRUMENTATION_STATUS: aahScreen=resumed\nINSTRUMENTATION_STATUS: aahPreflight=fixture\n"
                 "OK (1 test)\nINSTRUMENTATION_CODE: -1")
        run, out, children = self.invoke(f"print({frame!r})", timeout=20)
        run()
        self.assertEqual(frame + "\n", out.read_text())
        self.assertEqual(0, children[0].get_returncode())

    def test_stalled_foreground_launcher_obeys_the_same_deadline(self):
        run, out, children = self.invoke("import time; print('INSTRUMENTATION_STATUS: aahScreen=opening'); time.sleep(20)")
        launch = subprocess.run

        def stalled_launcher(cmd, **opts):
            self.assertIn("am start", cmd[-1])
            return launch([sys.executable, "-c", "import time; time.sleep(10)"], **opts)

        start = time.monotonic()
        with patch.object(runner.subprocess, "run", side_effect=stalled_launcher), self.assertRaisesRegex(RuntimeError, "timed out"):
            run()
        self.assertLess(time.monotonic() - start, 5)
        self.assertIn("aahScreen=opening", out.read_text())
        self.assertIsNotNone(children[0].get_returncode())

    def test_chunk_boundaries_preserve_utf8_newlines_long_lines_and_unterminated_tail(self):
        async def chunks():
            lines = []
            protocol = runner._ClientOutput(lines.append, asyncio.get_running_loop(), "replace")
            for chunk in [b"\xe6", b"\x98", b"\x9f\r", b"\nA\rB", b"\n", b"x" * 180_000, b"\n", b"tail\xff"]:
                protocol.pipe_data_received(1, chunk)
            protocol.pipe_connection_lost(1, None)
            protocol.connection_lost(None)
            protocol.result.result()
            return lines

        self.assertEqual(["星\n", "A\n", "B\n", "x" * 180_000 + "\n", "tail\ufffd"], asyncio.run(chunks()))

    def test_invalid_deadline_is_rejected_before_adb(self):
        for value in ("0", "-1", "not-a-duration"):
            run, out, children = self.invoke("", options=("--timeout-seconds", value))
            with self.subTest(value=value), patch("sys.stderr", new=io.StringIO()), self.assertRaises(SystemExit):
                run()
            self.assertEqual([], children)
            self.assertFalse(out.exists())
