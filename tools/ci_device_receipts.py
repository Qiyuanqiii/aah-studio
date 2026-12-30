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
    test = "dev.aah.StudioDeviceOutcomeCardDeviceTest#foldedReceiptAndExpandedEvidenceSurviveReopening"
    token = f"phone-{secrets.token_hex(4)}"
    log = OUTPUT / "device-receipts.log"
    with log.open("w", encoding="utf-8") as out:
        result = subprocess.run(["adb", "-e", "shell", "am", "instrument", "-w", "-r",
                                 "-e", "class", test, "-e", "studioUi", "true",
                                 "-e", "studioDeviceReceipts", "true", "-e", "studioUiShots", "true",
                                 "-e", "studioCiProfile", token, RUNNER],
                                stdout=out, stderr=subprocess.STDOUT, timeout=180)
    seen = screenshots(token, "phone", "1080x2340")
    result.check_returncode()
    check_instrumentation(log.read_text(encoding="utf-8"), 1, [test])
    if not {"device-receipt-folded", "device-receipt-details"} <= seen:
        raise ValueError("Missing folded or expanded device receipt screenshot")
    print("- Device receipts: folded, expanded and reopened on a phone; no device tool dispatched.")


if __name__ == "__main__":
    main()
