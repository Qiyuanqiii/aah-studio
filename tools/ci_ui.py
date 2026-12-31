"""Run the opted-in Studio UI tests on one disposable, model-free Android 15 emulator."""
import argparse
from pathlib import Path
import re
import secrets
import struct
import subprocess
import time

if __package__:
    from .verify_ci_results import check_instrumentation
else:
    from verify_ci_results import check_instrumentation


SHARED = [
    "StudioCalendarConfirmationDeviceTest#absolutePreviewCanBeDeclinedWithoutTouchingTheProvider",
    "StudioDeviceAssistantDeviceTest#newTaskPreferenceChangesOnlyPersonalDeviceSchemas",
    "StudioInteractionPolishDeviceTest#longDraftSurvivesBothMenusAndTheSendActionFollowsInput",
    "StudioSelectorsDeviceTest#modelChoicesAreExclusiveAndCancellingApprovalRestoresTheSavedMode",
    "StudioTaskListDeviceTest#completedTasksKeepTheirSelectionAndPosition",
    "StudioThemeDeviceTest#settingsNavigationShowsCurrentThemeAndDescription",
]
PHONE = [
    "StudioThemeDeviceTest#builtInLandscapeCanBeHiddenWithoutChangingWallpaperOrTheme",
    "StudioUiLanguageDeviceTest#switchingLanguageKeepsTheDraftAndRestoresTheDeviceDefault",
    "StudioNavigationDeviceTest#phoneTabHighlightMovesWithBothIconAndLabel",
    "StudioNavigationDeviceTest#singleComposerKeepsDraftAcrossDestinations",
    "StudioNavigationDeviceTest#settingsSubpagesReturnToTheSameIndex",
    "StudioInteractionPolishDeviceTest#taskGroupsExposeOnlyTheActiveTabAndKeepItAfterCancellingBudget",
    "StudioInteractionPolishDeviceTest#firstSendOpensModelDirectlyAndInvalidSettingsKeepTheDraft",
    "StudioThemeDeviceTest#switchingThemesIsImmediateExclusiveAndSurvivesRelaunch",
    "StudioThemeDeviceTest#advancedPhotoAndSystemControlsKeepBothCropsAndEffects",
] + SHARED
TABLET = [
    "StudioDeskDockDeviceTest#cancellingProjectCreationKeepsTheSelectedTaskGroup",
    "StudioDeskDockDeviceTest#dockingAndFoldingKeepTheSameDraftAndReachableActions",
    "StudioInteractionPolishDeviceTest#wideComposerResizesWithoutLosingDraftOrCoveringActions",
    "StudioNavigationDeviceTest#wideSettingsKeepTheSelectedSectionInTheRail",
] + SHARED
OUTPUT = Path("output/device")
RUNNER = "dev.aah.test/androidx.test.runner.AndroidJUnitRunner"


def adb(*args):
    return subprocess.run(["adb", "-e", *args], stdout=subprocess.PIPE, timeout=30, check=True).stdout


def shell(*args):
    return adb("shell", *args).decode("utf-8").strip()


def await_launcher():
    """Require a responsive home screen before starting instrumentation on the API 35 image."""
    shell("am", "wait-for-broadcast-idle")
    deadline = time.monotonic() + 30
    restarted = False
    ready = False
    focus = ""
    while time.monotonic() < deadline:
        windows = shell("dumpsys", "window", "displays")
        focus = next((line.strip() for line in windows.splitlines() if "mCurrentFocus=" in line), "")
        if " u0 com.android.launcher3/" in focus:
            if ready:
                return
            ready = True
        else:
            ready = False
            # Only the disposable AOSP launcher may be recovered. Never dismiss an app failure.
            if focus.endswith(" u0 Application Not Responding: com.android.launcher3}") and not restarted:
                print("- Quickstep ANR before instrumentation. Restarting the emulator launcher once.", flush=True)
                restarted = True
                shell("am", "force-stop", "com.android.launcher3")
                shell("am", "start", "-W", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME")
            elif "Application Not Responding:" in focus or "Application Error:" in focus:
                raise RuntimeError(f"Blocked by a system error before instrumentation: {focus}")
        time.sleep(0.5)
    raise RuntimeError(f"Emulator home screen did not become ready: {focus}")


def configure(size, density, width, log):
    shell("wm", "user-rotation", "lock", "0")
    shell("wm", "size", size)
    shell("wm", "density", density)
    pixels = "x".join(map(str, sorted(map(int, size.split("x")), reverse=True)))
    orientation = "port" if width < 600 else "land"
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        config = shell("am", "get-config").splitlines()[0]
        log.write_text(config + "\n", encoding="utf-8")
        if all(item in config for item in (f"-w{width}dp-", f"-{orientation}-", f"-{pixels}-")):
            return
        time.sleep(0.25)
    raise RuntimeError(f"Display did not switch to {size} at {density} dpi: {config}")


def screenshots(token, profile, size):
    # Only read files from this invocation. Never upload the app's entire cache.
    names = set()
    issues = []
    for file in shell("run-as", "dev.aah", "ls", "cache").splitlines():
        if match := re.fullmatch(rf"studio-ui-{token}-([a-z0-9-]+)\.png", file):
            name = match[1]
            data = adb("exec-out", "run-as", "dev.aah", "cat", f"cache/{file}")
            if not data.startswith(b"\x89PNG\r\n\x1a\n") or len(data) < 24:
                issues.append(f"{name}: invalid PNG")
                continue
            (OUTPUT / f"{profile}-{name}.png").write_bytes(data)
            actual = "x".join(map(str, struct.unpack(">II", data[16:24])))
            if actual != size:
                issues.append(f"{name}: expected {size}, got {actual}")
            names.add(name)
    if issues:
        raise ValueError(", ".join(issues))
    return names


SHARED_SHOTS = {"draft", "tools", "approval-draft", "reasoning", "task-list", "settings-current-theme"}


def exercise(profile, cases, size, density, width, extra_shots, *, save_fixture=False, surface_locale=None,
             callback_fixture=False, find_content_dp=None):
    if surface_locale is not None and (not save_fixture or surface_locale not in {"en-US", "zh-CN"}):
        raise ValueError("Locale evidence requires the isolated message fixture")
    if callback_fixture and not surface_locale:
        raise ValueError("Callback evidence requires a host locale")
    if find_content_dp is not None and (not surface_locale or callback_fixture or not 0 < find_content_dp < width):
        raise ValueError("Find layout evidence requires a separate locale fixture with a content width")
    token = f"{profile}-{secrets.token_hex(4)}"
    log = OUTPUT / (f"find-{find_content_dp}dp.log" if find_content_dp is not None else
                    f"callback-{surface_locale}.log" if callback_fixture else
                    f"surface-{surface_locale}.log" if surface_locale else
                    "message-save.log" if save_fixture else f"{profile}.log")
    configure(size, density, width, log)
    await_launcher()
    selection = ",".join("dev.aah." + case for case in cases)
    with log.open("ab") as out:
        result = subprocess.run([
            "adb", "-e", "shell", "am", "instrument", "-w", "-r", "-e", "class", selection,
            "-e", "studioUi", "true", "-e", "studioUiEmpty", "true", "-e", "studioUiShots", "true",
            "-e", "studioCiProfile", token, *(["-e", "studioSaveFixture", "true"] if save_fixture else []),
            *(["-e", "studioSurfaceLocale", surface_locale] if surface_locale else []),
            *(["-e", "studioCallbackFixture", "true"] if callback_fixture else []),
            *(["-e", "studioFindContentDp", str(find_content_dp)] if find_content_dp is not None else []), RUNNER,
        ], stdout=out, stderr=subprocess.STDOUT, timeout=480)
    seen = screenshots(token, profile, size)
    result.check_returncode()
    check_instrumentation(log.read_text(encoding="utf-8"), len(cases), selection.split(","))
    required = set() if save_fixture else SHARED_SHOTS
    if "StudioCalendarConfirmationDeviceTest#absolutePreviewCanBeDeclinedWithoutTouchingTheProvider" in cases:
        required = required | {f"calendar-{part}-{lang}" for part in
                               ("confirmation", "status-rejected", "status-waiting") for lang in ("en", "zh")}
    if missing := (required | extra_shots) - seen:
        raise ValueError(f"Missing {profile} screenshots: {sorted(missing)}")
    print(f"- {profile} · {size} · {len(cases)} interaction tests passed · {len(seen)} screenshots")


def has_private_language_host():
    source = Path(__file__).resolve().parents[1] / "engine-lab/src/main/java/dev/aah/lab/StudioUiLanguageHost.kt"
    return source.is_file()


def main(*, save_fixture=False):
    if shell("getprop", "ro.kernel.qemu") != "1" or shell("getprop", "ro.product.cpu.abi") != "x86_64":
        raise SystemExit("A disposable x86_64 emulator is required")
    OUTPUT.mkdir(parents=True, exist_ok=True)
    shell("settings", "put", "secure", "show_ime_with_hard_keyboard", "1")
    if save_fixture:
        # This mode runs alone, on the separate CI AVD; a regular invocation
        # never seeds history. The fixture itself still refuses existing data.
        exercise("phone", ["StudioMessageSaveDeviceTest#bookmarkAndTemplateAreSeparateDestinationsForTheSameMessage"],
                 "1080x2340", "440", 393, {"message-actions-save", "message-save-choices"}, save_fixture=True)
        # Android's per-app configuration only, on the fresh CI install; no system-wide switch,
        # pm clear, real data, model call, or second history seed. Keep each run's own log and PNGs.
        try:
            for tag in ("en-US", "zh-CN"):
                shell("cmd", "locale", "set-app-locales", "dev.aah", "--locales", tag)
                lang = tag.split("-")[0]
                if lang == "zh":
                    # At 2 px/dp the frame insets and the 560dp content threshold are exact.
                    # The normal locale run following these restores the phone for receipt tests.
                    for width in (591, 592, 599):
                        content = width - 32
                        exercise("phone", ["StudioMessageSaveDeviceTest#conversationFindUsesTheAvailableDialogWidth"],
                                 f"{width * 2}x2400", "320", width, {f"find-{content}dp"},
                                 save_fixture=True, surface_locale=tag, find_content_dp=content)
                shots = {f"locale-{lang}-{part}" for part in ("appearance", "message-actions", "save-destinations", "native-selection", "native-quote-toolbar", "selection-draft", "selection-removed", "clipped-selection-feedback", "conversation-find")}
                exercise("phone", ["StudioMessageSaveDeviceTest#localizedSurfacesKeepOriginalMessageText"],
                         "1080x2340", "440", 393, shots, save_fixture=True, surface_locale=tag)
                if has_private_language_host():
                    # Opposite UI-locale/real-host tests are required once the locale host is in this tree.
                    # A missing, skipped or failed instrumentation case still fails the normal exact gate.
                    opposite = "zh" if lang == "en" else "en"
                    exercise("phone", ["StudioLocalizedCallbacksDeviceTest#templateLoadErrorFollowsPresentationLanguageNotActivityResources"],
                             "1080x2340", "440", 393, {f"callback-locale-{opposite}", f"mixed-native-quote-{opposite}", f"mixed-native-toolbar-{opposite}", f"mixed-quote-removed-{opposite}"},
                             save_fixture=True, surface_locale=tag, callback_fixture=True)
        finally:
            shell("cmd", "locale", "set-app-locales", "dev.aah")
        return

    failures = []
    for args in [
        ("phone", PHONE, "1080x2340", "440", 393,
         {"conversation", "settings-compact-model", "task-pending", "invalid-endpoint",
          "language-zh", "language-en", "landscape-default", "landscape-hidden"}),
        ("tablet", TABLET, "1920x1200", "240", 1280,
         {"settings-wide-appearance", "dock-open", "dock-moved", "dock-folded", "composer-expanded"}),
    ]:
        try:
            exercise(*args)
        except (RuntimeError, ValueError, subprocess.SubprocessError) as error:
            failures.append(f"{args[0]}: {error}")
    if failures:
        raise SystemExit("\n".join(failures))

if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--message-save", action="store_true", help="Run only the fresh-AVD message save scenario")
    main(save_fixture=cli.parse_args().message_save)
