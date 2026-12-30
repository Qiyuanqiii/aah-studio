"""A plan-enabled debug APK is tested only on its own fresh, credential-free, disposable Android AVD."""
if __package__:
    from . import ci_ui, ci_home_chrome
else:
    import ci_ui
    import ci_home_chrome

CASE = "dev.aah.StudioHomePlanDeviceTest#configuredPlanKeepsTheModelNameInBothLayouts"


def main():
    shell = ci_ui.shell
    if (shell("getprop", "ro.kernel.qemu") != "1" or shell("getprop", "ro.product.cpu.abi") != "x86_64"
            or shell("getprop", "ro.build.version.sdk") != "35" or shell("am", "get-current-user") != "0"
            or ci_ui.adb("emu", "avd", "name").decode().splitlines()[:1] != ["aah-home-plan-ci"]):
        raise SystemExit("Use the fresh dedicated Android 15 x86_64 plan-label AVD")
    if {"package:dev.aah", "package:dev.aah.test"} & set(shell("pm", "list", "packages").splitlines()):
        raise SystemExit("Refusing to replace a pre-existing installation")
    shell("am", "wait-for-broadcast-idle")
    ci_ui.adb("install", "app/build/outputs/apk/debug/app-debug.apk")
    ci_ui.adb("install", "-t", "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk")
    ci_ui.OUTPUT.mkdir(parents=True, exist_ok=True)
    try:
        for tag in ci_home_chrome.TAGS:
            shell("cmd", "locale", "set-app-locales", "dev.aah", "--user", "0", "--locales", tag)
            for profile, size, density, width in [
                ("phone", ci_home_chrome.SIZE, "440", 393), ("tablet", "1920x1200", "240", 1280)
            ]:
                ci_home_chrome.exercise_case(tag, CASE, profile, size, density, width,
                    {"home-plan-" + tag.split("-")[0]}, "home-plan", opt_in="studioHomePlan")
    finally:
        shell("cmd", "locale", "set-app-locales", "dev.aah", "--user", "0")


if __name__ == "__main__":
    main()
