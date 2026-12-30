"""Verify the app-owned chat chrome in both Android locales on the existing isolated CI AVD."""
import re
import secrets
import subprocess

if __package__:
    from . import ci_ui
else:
    import ci_ui


CASE = "dev.aah.StudioHomeChromeDeviceTest#chatAndAttachmentMenuUseOneLanguage"
PACKAGE = "dev.aah"
SIZE = "1080x2340"
TAGS = ("en-US", "zh-CN")


def exercise_case(tag, case, profile, size, density, width, shots, log_prefix, opt_in="studioHomeChrome"):
    lang = tag.split("-")[0]
    token = f"{profile}-" + secrets.token_hex(4)
    log = ci_ui.OUTPUT / f"{log_prefix}-{profile}-{lang}.log"
    ci_ui.configure(size, density, width, log)
    ci_ui.await_launcher()
    with log.open("ab") as out:
        result = subprocess.run(["adb", "-e", "shell", "am", "instrument", "-w", "-r", "-e", "class", case,
            "-e", "studioUi", "true", "-e", opt_in, "true", "-e", "studioHomeTag", tag,
            "-e", "studioUiShots", "true", "-e", "studioCiProfile", token, ci_ui.RUNNER],
            stdout=out, stderr=subprocess.STDOUT, timeout=160)
    seen = ci_ui.screenshots(token, profile, size)
    result.check_returncode()
    ci_ui.check_instrumentation(log.read_text(encoding="utf-8"), 1, [case])
    if missing := shots - seen:
        raise RuntimeError(f"Missing real {tag} {profile} screenshots: {sorted(missing)}")
    print(f"- {tag}: {case} passed on {profile}, {len(shots)} {size} captures")


def exercise(tag):
    lang = tag.split("-")[0]
    exercise_case(tag, CASE, "phone", SIZE, "440", 393,
                  {f"home-chrome-{lang}", f"home-add-{lang}", f"home-clear-{lang}"}, "home-chrome")
    exercise_case(tag, "dev.aah.StudioSafDeviceTest#selectedExpiredAndRemoveLabelsFollowTheUiLanguage",
                  "phone", SIZE, "440", 393,
                  {f"home-saf-text-{lang}", f"home-saf-zip-{lang}", f"home-saf-expired-{lang}",
                   f"home-saf-restore-rejected-{lang}"}, "home-saf")
    exercise_case(tag, "dev.aah.StudioSafDeviceTest#newChatRestoresTheOriginalLocalAttachmentInBothLanguages",
                  "phone", SIZE, "440", 393,
                  {f"home-attachment-removed-{lang}", f"home-attachment-restored-{lang}"}, "home-attachment-undo")
    if lang == "en":
        exercise_case(tag, "dev.aah.StudioHomeChromeDeviceTest#wideRecentChatsAndHistoryShowTheSameDraftBadge",
                      "tablet", "1920x1200", "240", 1280,
                      {"home-wide-draft", "home-wide-history-draft"}, "home-draft")


def main():
    # Only the separate disposable emulator freshly installed by ci_emulator.sh --message-save.
    # Never install, reset or seed a device here; do not overwrite an existing language choice.
    sh = ci_ui.shell
    if (sh("getprop", "ro.kernel.qemu") != "1" or sh("getprop", "ro.product.cpu.abi") != "x86_64"
            or sh("getprop", "ro.build.version.sdk") != "35" or sh("am", "get-current-user") != "0"
            or ci_ui.adb("emu", "avd", "name").decode().splitlines()[:1] != ["aah-message-save-ci"]):
        raise SystemExit("An isolated Android 15 x86_64 message-save CI emulator is required")
    if not re.fullmatch(r"Locales for dev\.aah for user 0 are \[\]\.?", sh("cmd", "locale", "get-app-locales", PACKAGE, "--user", "0")):
        raise SystemExit("Expected a fresh CI install with no per-app locale")
    ci_ui.OUTPUT.mkdir(parents=True, exist_ok=True)
    try:
        for tag in TAGS:
            sh("cmd", "locale", "set-app-locales", PACKAGE, "--user", "0", "--locales", tag)
            exercise(tag)
    finally:
        sh("cmd", "locale", "set-app-locales", PACKAGE, "--user", "0")


if __name__ == "__main__":
    main()
