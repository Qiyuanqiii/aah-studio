"""Launcher readiness checks for the disposable Android 15 runner."""
from contextlib import redirect_stdout
from io import StringIO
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
