"""Read-only conversation receipt journey in CI's already seeded disposable message-fixture AVD."""
import secrets
import subprocess

if __package__:
    from .ci_ui import OUTPUT, RUNNER, adb, screenshots, shell
    from .verify_ci_results import check_instrumentation
else:
    from ci_ui import OUTPUT, RUNNER, adb, screenshots, shell
    from verify_ci_results import check_instrumentation


def main():
    if (shell("getprop", "ro.kernel.qemu") != "1" or shell("getprop", "ro.product.cpu.abi") != "x86_64"
            or adb("emu", "avd", "name").decode().splitlines()[0].strip() != "aah-message-save-ci"):
        raise SystemExit("The isolated CI fixture emulator is required")
    # No reset of real state: both passes share this disposable seeded AVD. Only the first
    # pass creates the synthetic example, and the second pass reopens that same record.
    for language, locale in (("zh", "zh-CN"), ("en", "en-US")):
        shell("cmd", "locale", "set-app-locales", "dev.aah", "--user", "0", "--locales", locale)
        exercise(language)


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
