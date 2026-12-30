"""Read-only conversation receipt journey in CI's already seeded disposable message-fixture AVD."""
import re
import secrets
import subprocess

if __package__:
    from .ci_ui import OUTPUT, RUNNER, adb, screenshots, shell
    from .verify_ci_results import check_instrumentation
else:
    from ci_ui import OUTPUT, RUNNER, adb, screenshots, shell
    from verify_ci_results import check_instrumentation


PACKAGE = "dev.aah"


def require_empty_locale():
    raw = shell("cmd", "locale", "get-app-locales", PACKAGE, "--user", "0")
    if not re.fullmatch(r"Locales for dev\.aah for user 0 are \[\]\.?", raw):
        raise SystemExit("The disposable receipt fixture must have no per-app locale")


def main():
    if (shell("getprop", "ro.kernel.qemu") != "1" or shell("getprop", "ro.product.cpu.abi") != "x86_64"
            or shell("getprop", "ro.build.version.sdk") != "35" or shell("am", "get-current-user") != "0"
            or adb("emu", "avd", "name").decode().splitlines()[:1] != ["aah-message-save-ci"]):
        raise SystemExit("The isolated CI fixture emulator is required")
    # The two passes share only the guarded synthetic AAH fixture. Fail closed before
    # writing any locale, then return this same installation to its original [] state.
    require_empty_locale()
    try:
        for language, locale in (("zh", "zh-CN"), ("en", "en-US")):
            shell("cmd", "locale", "set-app-locales", PACKAGE, "--user", "0", "--locales", locale)
            exercise(language)
    finally:
        shell("cmd", "locale", "set-app-locales", PACKAGE, "--user", "0")
        require_empty_locale()


def exercise(language):
    test = "dev.aah.StudioDeviceOutcomeCardDeviceTest#foldedReceiptAndExpandedEvidenceSurviveReopening"
    token = f"phone-{secrets.token_hex(4)}"
    log = OUTPUT / f"device-receipts-{language}.log"
    with log.open("w", encoding="utf-8") as out:
        result = subprocess.run(["adb", "-e", "shell", "am", "instrument", "-w", "-r",
                                 "-e", "class", test, "-e", "studioUi", "true",
                                 "-e", "studioDeviceReceipts", "true", "-e", "studioUiShots", "true",
                                 "-e", "studioReceiptLanguage", language, "-e", "studioCiProfile", token, RUNNER],
                                stdout=out, stderr=subprocess.STDOUT, timeout=180)
    seen = screenshots(token, "phone", "1080x2340")
    result.check_returncode()
    check_instrumentation(log.read_text(encoding="utf-8"), 1, [test])
    if not {f"device-receipt-{language}-folded", f"device-receipt-{language}-details"} <= seen:
        raise ValueError(f"Missing folded or expanded device receipt screenshot ({language})")
    print(f"- Device receipts ({language}): folded, expanded and reopened on a phone; no device tool dispatched.")


if __name__ == "__main__":
    main()
