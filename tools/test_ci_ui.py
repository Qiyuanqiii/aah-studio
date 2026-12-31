"""Launcher readiness checks for the disposable Android 15 runner."""
from contextlib import redirect_stdout
from io import StringIO
import os
from pathlib import Path
from subprocess import CompletedProcess, run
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


    def test_calendar_modal_and_checkpoint_evidence_require_both_languages(self):
        path = Path(self.enterContext(TemporaryDirectory()))
        self.enterContext(patch.object(ci_ui, "OUTPUT", path))
        self.enterContext(patch.object(ci_ui, "configure", side_effect=lambda s, d, w, log: log.write_bytes(b"")))
        self.enterContext(patch.object(ci_ui, "await_launcher"))
        self.enterContext(redirect_stdout(StringIO()))
        case = "StudioCalendarConfirmationDeviceTest#absolutePreviewCanBeDeclinedWithoutTouchingTheProvider"
        calendar_shots = {f"calendar-{part}-{lang}" for part in
                          ("confirmation", "status-rejected", "status-waiting") for lang in ("en", "zh")}
        required = ci_ui.SHARED_SHOTS | calendar_shots
        shots = self.enterContext(patch.object(ci_ui, "screenshots", return_value=set(required)))

        def instrument(command, *, stdout, **kwargs):
            self.assertEqual(command[command.index("class") + 1], "dev.aah." + case)
            cls, method = ("dev.aah." + case).split("#")
            for code in (1, 0):
                stdout.write((f"INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={method}\n"
                              f"INSTRUMENTATION_STATUS_CODE: {code}\n").encode())
            stdout.write(b"OK (1 test)\nINSTRUMENTATION_CODE: -1\n")
            return CompletedProcess(command, 0)

        self.enterContext(patch.object(ci_ui.subprocess, "run", side_effect=instrument))
        ci_ui.exercise("fixture", [case], "1080x2400", "420", 400, set())
        for omitted in sorted(calendar_shots):
            shots.return_value = required - {omitted}
            with self.assertRaisesRegex(ValueError, omitted):
                ci_ui.exercise("fixture", [case], "1080x2400", "420", 400, set())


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


    def test_main_keeps_seeded_history_out_of_regular_journeys(self):
        def shell(*args):
            return {("getprop", "ro.kernel.qemu"): "1",
                    ("getprop", "ro.product.cpu.abi"): "x86_64"}.get(args, "")
        self.enterContext(patch.object(ci_ui, "shell", side_effect=shell))
        self.enterContext(patch.object(ci_ui, "OUTPUT", Path(self.enterContext(TemporaryDirectory()))))
        exercise = self.enterContext(patch.object(ci_ui, "exercise"))
        ci_ui.main()
        self.assertEqual([call.args[0] for call in exercise.call_args_list], ["phone", "tablet"])
        self.assertTrue(all(not call.kwargs.get("save_fixture") for call in exercise.call_args_list))
        exercise.reset_mock()
        self.enterContext(patch.object(ci_ui, "has_private_language_host", return_value=False))
        ci_ui.main(save_fixture=True)
        seed, english, *boundary, chinese = exercise.call_args_list
        case = ["StudioMessageSaveDeviceTest#conversationFindUsesTheAvailableDialogWidth"]
        self.assertEqual(boundary, [
            call("phone", case, "1182x2400", "320", 591, {"find-559dp"},
                 save_fixture=True, surface_locale="zh-CN", find_content_dp=559),
            call("phone", case, "1184x2400", "320", 592, {"find-560dp"},
                 save_fixture=True, surface_locale="zh-CN", find_content_dp=560),
            call("phone", case, "1198x2400", "320", 599, {"find-567dp"},
                 save_fixture=True, surface_locale="zh-CN", find_content_dp=567),
        ])
        self.assertEqual(seed, call("phone", ["StudioMessageSaveDeviceTest#bookmarkAndTemplateAreSeparateDestinationsForTheSameMessage"],
                                   "1080x2340", "440", 393, {"message-actions-save", "message-save-choices"}, save_fixture=True))
        for actual, tag in [(english, "en-US"), (chinese, "zh-CN")]:
            lang = tag.split("-")[0]
            required = {f"locale-{lang}-{s}" for s in ("appearance", "message-actions", "save-destinations", "native-selection", "native-quote-toolbar", "selection-draft", "selection-removed", "clipped-selection-feedback", "conversation-find")}
            self.assertEqual(actual, call("phone", ["StudioMessageSaveDeviceTest#localizedSurfacesKeepOriginalMessageText"],
                                          "1080x2340", "440", 393, required, save_fixture=True, surface_locale=tag))

    def test_combined_tree_requires_both_opposite_locale_callback_journeys(self):
        def shell(*args):
            return {("getprop", "ro.kernel.qemu"): "1", ("getprop", "ro.product.cpu.abi"): "x86_64"}.get(args, "")
        self.enterContext(patch.object(ci_ui, "shell", side_effect=shell))
        self.enterContext(patch.object(ci_ui, "OUTPUT", Path(self.enterContext(TemporaryDirectory()))))
        self.enterContext(patch.object(ci_ui, "has_private_language_host", return_value=True))
        exercise = self.enterContext(patch.object(ci_ui, "exercise"))
        ci_ui.main(save_fixture=True)
        calls = exercise.call_args_list
        self.assertEqual(len(calls), 8)
        for actual, tag, opposite in [(calls[2], "en-US", "zh"), (calls[-1], "zh-CN", "en")]:
            self.assertEqual(actual, call("phone",
                ["StudioLocalizedCallbacksDeviceTest#templateLoadErrorFollowsPresentationLanguageNotActivityResources"],
                "1080x2340", "440", 393, {f"callback-locale-{opposite}", f"mixed-native-quote-{opposite}", f"mixed-native-toolbar-{opposite}", f"mixed-quote-removed-{opposite}"},
                save_fixture=True, surface_locale=tag, callback_fixture=True))

    def test_find_boundary_forwards_width_and_keeps_separate_evidence(self):
        directory = Path(self.enterContext(TemporaryDirectory()))
        self.enterContext(patch.object(ci_ui, "OUTPUT", directory))
        self.enterContext(patch.object(ci_ui, "configure", side_effect=lambda s, d, w, log: log.write_bytes(b"")))
        self.enterContext(patch.object(ci_ui, "await_launcher"))
        self.enterContext(redirect_stdout(StringIO()))
        case = "StudioMessageSaveDeviceTest#conversationFindUsesTheAvailableDialogWidth"
        shots = self.enterContext(patch.object(ci_ui, "screenshots", return_value={"find-560dp"}))
        def instrument(command, *, stdout, **kwargs):
            self.assertEqual(command[command.index("class") + 1], "dev.aah." + case)
            flag = command.index("studioFindContentDp")
            self.assertEqual(command[flag - 1:flag + 2], ["-e", "studioFindContentDp", "560"])
            self.assertNotIn("studioCallbackFixture", command)
            cls, method = ("dev.aah." + case).split("#")
            for code in (1, 0):
                stdout.write((f"INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={method}\n"
                              f"INSTRUMENTATION_STATUS_CODE: {code}\n").encode())
            stdout.write(b"OK (1 test)\nINSTRUMENTATION_CODE: -1\n")
            return CompletedProcess(command, 0)
        self.enterContext(patch.object(ci_ui.subprocess, "run", side_effect=instrument))
        (directory / "surface-zh-CN.log").write_text("original locale evidence")
        def run_boundary():
            ci_ui.exercise("phone", [case], "1184x2400", "320", 592, {"find-560dp"},
                           save_fixture=True, surface_locale="zh-CN", find_content_dp=560)
        run_boundary()
        self.assertEqual((directory / "surface-zh-CN.log").read_text(), "original locale evidence")
        self.assertIn(case.split("#")[1], (directory / "find-560dp.log").read_text())
        shots.return_value = set()
        with self.assertRaisesRegex(ValueError, "find-560dp"):
            run_boundary()

    def test_callback_opt_in_is_not_sent_to_other_journeys_and_skip_cannot_pass(self):
        directory = Path(self.enterContext(TemporaryDirectory()))
        self.enterContext(patch.object(ci_ui, "OUTPUT", directory))
        self.enterContext(patch.object(ci_ui, "configure", side_effect=lambda s, d, w, log: log.write_bytes(b"")))
        self.enterContext(patch.object(ci_ui, "await_launcher"))
        self.enterContext(redirect_stdout(StringIO()))
        case = "StudioLocalizedCallbacksDeviceTest#templateLoadErrorFollowsPresentationLanguageNotActivityResources"
        expected_shots = {"callback-locale-zh"}
        self.enterContext(patch.object(ci_ui, "screenshots", return_value=expected_shots))
        is_callback = False
        skipped = False
        def instrument(command, *, stdout, **kwargs):
            self.assertEqual(command[command.index("class") + 1], "dev.aah." + case)
            self.assertEqual("studioCallbackFixture" in command, is_callback)
            if is_callback:
                flag = command.index("studioCallbackFixture")
                self.assertEqual(command[flag - 1:flag + 2], ["-e", "studioCallbackFixture", "true"])
            cls, method = ("dev.aah." + case).split("#")
            for code in (1, -4 if skipped else 0):
                stdout.write((f"INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={method}\n"
                              f"INSTRUMENTATION_STATUS_CODE: {code}\n").encode())
            stdout.write(b"OK (1 test)\nINSTRUMENTATION_CODE: -1\n")
            return CompletedProcess(command, 0)
        self.enterContext(patch.object(ci_ui.subprocess, "run", side_effect=instrument))
        ci_ui.exercise("phone", [case], "1080x2340", "440", 393, expected_shots,
                       save_fixture=True, surface_locale="en-US")
        is_callback = True
        ci_ui.exercise("phone", [case], "1080x2340", "440", 393, expected_shots,
                       save_fixture=True, surface_locale="en-US", callback_fixture=True)
        skipped = True
        with self.assertRaisesRegex(ValueError, "Incomplete, skipped or failed"):
            ci_ui.exercise("phone", [case], "1080x2340", "440", 393, expected_shots,
                           save_fixture=True, surface_locale="en-US", callback_fixture=True)

    def test_isolated_locale_is_cleared_on_failed_journey(self):
        def shell(*args):
            return {("getprop", "ro.kernel.qemu"): "1", ("getprop", "ro.product.cpu.abi"): "x86_64"}.get(args, "")
        commands = self.enterContext(patch.object(ci_ui, "shell", side_effect=shell))
        self.enterContext(patch.object(ci_ui, "OUTPUT", Path(self.enterContext(TemporaryDirectory()))))
        self.enterContext(patch.object(ci_ui, "exercise", side_effect=[None, ValueError("screen mismatch")]))
        with self.assertRaisesRegex(ValueError, "screen mismatch"):
            ci_ui.main(save_fixture=True)
        self.assertEqual(commands.call_args_list[-1], call("cmd", "locale", "set-app-locales", "dev.aah"))

class IsolatedSaveRunnerTest(unittest.TestCase):
    """Exercise the shell guard without an attached device or installing anything."""
    def setUp(self):
        self.path = Path(self.enterContext(TemporaryDirectory()))
        self.log = self.path / "invocations"
        self.script = Path(ci_ui.__file__).with_name("ci_emulator.sh").resolve()
        bin_dir = self.path / "bin"
        bin_dir.mkdir()
        adb = bin_dir / "adb"
        adb.write_text('''#!/usr/bin/env bash
set -eu
printf '%s\n' "$*" >> "$CALL_LOG"
case "$*" in
  '-e shell getprop ro.kernel.qemu') echo 1 ;;
  '-e shell getprop ro.product.cpu.abi') echo x86_64 ;;
  '-e shell am wait-for-broadcast-idle') ;;
  '-e emu avd name') printf '%s\r\nOK\r\n' "$AVD" ;;
  '-e shell pm list packages') printf '%s\r\n' "$PACKAGES" ;;
  '-e install app/build/outputs/apk/debug/app-debug.apk') ;;
  '-e install -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk') ;;
  *) exit 3 ;;
esac
''')
        python = bin_dir / "python"
        python.write_text('''#!/usr/bin/env bash
printf 'python %s\n' "$*" >> "$CALL_LOG"
[[ "$*" == 'tools/ci_ui.py --message-save' || "$*" == 'tools/ci_device_receipts.py' ]]
''')
        for script in (adb, python):
            script.chmod(0o700)
        self.env = dict(os.environ, PATH=str(bin_dir) + os.pathsep + os.environ["PATH"],
                        CALL_LOG=str(self.log), GITHUB_STEP_SUMMARY=str(self.path / "summary"))

    def invoke(self, avd="aah-message-save-ci", packages="package:android"):
        return run(["bash", str(self.script), "--message-save"], cwd=self.path,
                   env=dict(self.env, AVD=avd, PACKAGES=packages), capture_output=True, text=True)

    def test_fresh_named_avd_runs_only_the_two_offline_fixture_journeys(self):
        result = self.invoke()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.log.read_text().splitlines(), [
            "-e shell getprop ro.kernel.qemu", "-e shell getprop ro.product.cpu.abi",
            "-e shell am wait-for-broadcast-idle", "-e emu avd name", "-e shell pm list packages",
            "-e install app/build/outputs/apk/debug/app-debug.apk",
            "-e install -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk",
            "python tools/ci_ui.py --message-save", "python tools/ci_device_receipts.py",
        ])

    def test_other_avd_or_existing_installation_is_refused_before_install(self):
        cases = [("test", "package:android"), ("aah-message-save-ci", "package:dev.aah"),
                 ("aah-message-save-ci", "package:dev.aah.test")]
        for avd, packages in cases:
            with self.subTest(avd=avd, packages=packages):
                self.log.write_text("")
                self.assertNotEqual(self.invoke(avd, packages).returncode, 0)
                log = self.log.read_text()
                self.assertNotIn("install", log)
                self.assertNotIn("python", log)
