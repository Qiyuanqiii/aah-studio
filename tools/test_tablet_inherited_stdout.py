"""Run the unmodified CLI against a fake adb executable, not a device or a provider."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import unittest


class InheritedStdoutTest(unittest.TestCase):
    def test_successful_wrapper_exit_is_not_eof_or_permission_to_ignore_the_deadline(self):
        self.check_inherited_writer("instrument", "instrumentation client timed out")

    def test_resource_sampler_cannot_keep_an_otherwise_finished_cli_alive(self):
        self.check_inherited_writer("sample", "resource sampling incomplete")

    def check_inherited_writer(self, owner, failure):
        cli = Path(__file__).with_name("run_tablet_benchmark.py").resolve()
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            # "adb -s <serial> shell ..." is also valid as "python -s <script> shell ...".
            # On Windows a real .exe is needed; a .cmd shim would introduce another shell.
            adb = root / ("adb.exe" if os.name == "nt" else "adb")
            env = dict(os.environ, FIXTURE_HOLD_PIPE=owner)
            env["PATH"] = os.pathsep.join((temp, str(Path(sys.executable).parent), env["PATH"]))
            if os.name == "nt":
                shutil.copy2(Path(sys.base_prefix) / "python.exe", adb)
                env["PATH"] += os.pathsep + sys.base_prefix
                env["PYTHONHOME"] = sys.base_prefix
            else:
                adb.symlink_to(sys.executable)
            fake = root / "fake_device.py"
            fake.write_text("""
import os, subprocess, sys, time
from pathlib import Path

def inherit_stdout(owner):
    if os.environ["FIXTURE_HOLD_PIPE"] == owner:
        subprocess.Popen([sys.executable, str(Path(__file__).with_name("holder.py"))],
                         stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

args = sys.argv[1:]
if args[-1].startswith("pm list packages"):
    print("package:dev.aah uid:10888")
elif "instrument" in args:
    # Let the sampler begin its check before a normal instrumentation exit.
    if os.environ["FIXTURE_HOLD_PIPE"] == "sample":
        time.sleep(0.3)
    print("INSTRUMENTATION_STATUS: aahScreen=resumed")
    print("INSTRUMENTATION_STATUS: aahPreflight=fixture")
    print("OK (1 test)")
    print("INSTRUMENTATION_CODE: -1", flush=True)
    inherit_stdout("instrument")
elif args[-1].startswith("cat /proc/uptime"):
    inherit_stdout("sample")
    print("1.00 0.00\\n10888 123\\n1.10 0.00")
""", encoding="utf-8")
            (root / "holder.py").write_text("""
import time
from pathlib import Path
root = Path(__file__).parent
until = time.monotonic() + 6
while not (root / "release").exists() and time.monotonic() < until:
    time.sleep(0.025)
(root / "holder-done").touch()
""", encoding="utf-8")
            out = root / "run.txt"
            start = time.monotonic()
            try:
                result = subprocess.run([sys.executable, str(cli), "--serial", str(fake),
                                         "--source", "preflight", "--output", str(out),
                                         "--timeout-seconds", "1"], env=env, capture_output=True,
                                        text=True, timeout=15)
                elapsed = time.monotonic() - start
                self.assertNotEqual(0, result.returncode, f"accepted after {elapsed:.2f}s")
                self.assertIn(failure, result.stderr)
                self.assertIn("OK (1 test)", out.read_text(encoding="utf-8"))
                self.assertLess(elapsed, 5, "waited for the inherited writer instead of the deadline")
            finally:
                # Only the fixture releases its descendant. The runner must not kill unrelated
                # processes or assume it can stop the test on the tablet.
                (root / "release").touch()
                until = time.monotonic() + 2
                while not (root / "holder-done").exists() and time.monotonic() < until:
                    time.sleep(0.025)
            self.assertTrue((root / "holder-done").exists())
