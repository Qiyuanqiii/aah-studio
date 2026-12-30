"""Launcher readiness checks for the disposable Android 15 runner."""
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from subprocess import CompletedProcess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import call, patch

if __package__:
    from . import ci_ui
else:
    import ci_ui


HOME = "  mCurrentFocus=Window{abc u0 com.android.launcher3/.uioverrides.QuickstepLauncher}"
ANR = "  mCurrentFocus=Window{abc u0 Application Not Responding: com.android.launcher3}"


class LauncherTest(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.object(ci_ui.time, "sleep"))
        self.shell = self.enterContext(patch.object(ci_ui, "shell"))
        self.output = self.enterContext(redirect_stdout(StringIO()))

    def windows(self, *values):
        sequence = iter(values)
        self.shell.side_effect = lambda *args: next(sequence) if args[0] == "dumpsys" else ""

    def test_waits_for_stable_launcher_without_restarting_a_healthy_process(self):
        self.windows(HOME, "mCurrentFocus=null", HOME, HOME)
        ci_ui.await_launcher()
        self.assertEqual(self.shell.call_args_list, [call("am", "wait-for-broadcast-idle")] +
                         [call("dumpsys", "window", "displays")] * 4)

    def test_reports_a_launcher_restart_and_checks_the_new_window(self):
        self.windows(ANR, HOME, HOME)
        ci_ui.await_launcher()
        self.assertIn("Quickstep ANR", self.output.getvalue())
        self.assertIn(call("am", "force-stop", "com.android.launcher3"), self.shell.call_args_list)
        self.assertIn(call("am", "start", "-W", "-a", "android.intent.action.MAIN",
                           "-c", "android.intent.category.HOME"), self.shell.call_args_list)

    def test_a_second_launcher_anr_still_fails(self):
        self.windows(ANR, ANR)
        with self.assertRaisesRegex(RuntimeError, "Application Not Responding"):
            ci_ui.await_launcher()
        self.assertEqual(self.shell.call_args_list.count(call("am", "force-stop", "com.android.launcher3")), 1)

    def test_no_restart_or_dismissal_for_any_other_error(self):
        for package in ("dev.aah", "com.android.systemui", "com.android.launcher3.extra"):
            with self.subTest(package=package):
                self.shell.reset_mock()
                self.windows(ANR.replace("com.android.launcher3", package))
                with self.assertRaisesRegex(RuntimeError, "Application Not Responding"):
                    ci_ui.await_launcher()
                self.assertEqual(self.shell.call_count, 2)

    def test_missing_home_screen_cannot_pass(self):
        self.windows("mCurrentFocus=null")
        with patch.object(ci_ui.time, "monotonic", side_effect=[0, 1, 31]):
            with self.assertRaisesRegex(RuntimeError, "did not become ready"):
                ci_ui.await_launcher()


class SelectionGateTest(unittest.TestCase):
    def test_exercise_checks_the_exact_selector_passed_to_the_runner(self):
        path = Path(self.enterContext(TemporaryDirectory()))
        cases = ["One#keepsDraft", "Two#keepsDraft"]
        wrong_class = False

        def instrument(command, *, stdout, **kwargs):
            selected = command[command.index("class") + 1].split(",")
            self.assertEqual(["dev.aah.One#keepsDraft", "dev.aah.Two#keepsDraft"], selected)
            for case in selected:
                cls, name = case.split("#")
                if wrong_class:
                    cls = "example.other." + cls.rsplit(".", 1)[-1]
                for code in (1, 0):
                    stdout.write((f"INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={name}\n"
                                  f"INSTRUMENTATION_STATUS_CODE: {code}\n").encode())
            stdout.write(b"OK (2 tests)\nINSTRUMENTATION_CODE: -1\n")
            return CompletedProcess(command, 0)

        self.enterContext(patch.object(ci_ui, "OUTPUT", path))
        self.enterContext(patch.object(ci_ui, "configure", side_effect=lambda s, d, w, log: log.write_bytes(b"")))
        self.enterContext(patch.object(ci_ui, "await_launcher"))
        self.enterContext(patch.object(ci_ui, "screenshots", return_value={
            "draft", "tools", "approval-draft", "reasoning", "task-list", "settings-current-theme"}))
        self.enterContext(patch.object(ci_ui.subprocess, "run", side_effect=instrument))
        self.enterContext(redirect_stdout(StringIO()))
        ci_ui.exercise("fixture", cases, "1080x2400", 420, 400, set())
        wrong_class = True
        with self.assertRaises(ValueError):
            ci_ui.exercise("fixture", cases, "1080x2400", 420, 400, set())


    def test_seeded_save_case_keeps_separate_log_and_requires_both_artifacts(self):
        path = Path(self.enterContext(TemporaryDirectory()))
        self.enterContext(patch.object(ci_ui, "OUTPUT", path))
        self.enterContext(patch.object(ci_ui, "configure", side_effect=lambda s, d, w, log: log.write_bytes(b"")))
        self.enterContext(patch.object(ci_ui, "await_launcher"))
        self.enterContext(redirect_stdout(StringIO()))
        required = {"message-actions-save", "message-save-choices"}
        shots = self.enterContext(patch.object(ci_ui, "screenshots", return_value=set(required)))
        case = "StudioMessageSaveDeviceTest#bookmarkAndTemplateAreSeparateDestinationsForTheSameMessage"
        def instrument(command, *, stdout, **kwargs):
            self.assertEqual(command[command.index("class") + 1], "dev.aah." + case)
            flag = command.index("studioSaveFixture")
            self.assertEqual(command[flag - 1:flag + 2], ["-e", "studioSaveFixture", "true"])
            cls, method = ("dev.aah." + case).split("#")
            for code in (1, 0):
                stdout.write((f"INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={method}\n"
                              f"INSTRUMENTATION_STATUS_CODE: {code}\n").encode())
            stdout.write(b"OK (1 test)\nINSTRUMENTATION_CODE: -1\n")
            return CompletedProcess(command, 0)
        self.enterContext(patch.object(ci_ui.subprocess, "run", side_effect=instrument))
        (path / "phone.log").write_text("original phone evidence")
        ci_ui.exercise("phone", [case], "1080x2340", "440", 393, required, save_fixture=True)
        self.assertEqual((path / "phone.log").read_text(), "original phone evidence")
        self.assertIn(case.split("#")[1], (path / "message-save.log").read_text())
        shots.return_value = {"message-save-choices"}
        with self.assertRaisesRegex(ValueError, "message-actions-save"):
            ci_ui.exercise("phone", [case], "1080x2340", "440", 393, required, save_fixture=True)
