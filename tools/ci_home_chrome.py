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


def exercise(tag):
    lang = tag.split("-")[0]
    token = "phone-" + secrets.token_hex(4)
    log = ci_ui.OUTPUT / f"home-chrome-{lang}.log"
    ci_ui.configure(SIZE, "440", 393, log)
    ci_ui.await_launcher()
    with log.open("ab") as out:
        result = subprocess.run(["adb", "-e", "shell", "am", "instrument", "-w", "-r", "-e", "class", CASE,
            "-e", "studioUi", "true", "-e", "studioHomeChrome", "true", "-e", "studioHomeTag", tag,
            "-e", "studioUiShots", "true", "-e", "studioCiProfile", token, ci_ui.RUNNER],
            stdout=out, stderr=subprocess.STDOUT, timeout=100)
    seen = ci_ui.screenshots(token, "phone", SIZE)
    result.check_returncode()
    ci_ui.check_instrumentation(log.read_text(encoding="utf-8"), 1, [CASE])
    if missing := {f"home-chrome-{lang}", f"home-add-{lang}"} - seen:
        raise RuntimeError(f"Missing real {tag} home screenshots: {sorted(missing)}")
    print(f"- {tag}: chat home and attachment menu passed, two 1080×2340 captures")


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
