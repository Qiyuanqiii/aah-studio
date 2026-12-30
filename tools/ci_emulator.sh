#!/usr/bin/env bash
set -euo pipefail

case "${1:-}" in
    ""|--message-save) ;;
    *) echo "Unknown emulator test profile" >&2; exit 2 ;;
esac
[[ $# -le 1 ]]
# Only install on the single disposable x86_64 emulator created by the runner.
[[ "$(adb -e shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$(adb -e shell getprop ro.product.cpu.abi | tr -d '\r')" == x86_64 ]]
# sys.boot_completed can precede the launcher's first package broadcasts.
adb -e shell am wait-for-broadcast-idle
if [[ "${1:-}" == --message-save ]]; then
    # A fresh AVD separate from the regular journeys is mandatory. Refuse an
    # existing installation rather than clearing its data or replacing its APK.
    avd=$(adb -e emu avd name | tr -d '\r')
    [[ "${avd%%$'\n'*}" == aah-message-save-ci ]]
    packages=$(adb -e shell pm list packages | tr -d '\r')
    if grep -Fxq -e 'package:dev.aah' -e 'package:dev.aah.test' <<< "$packages"; then
        echo "Refusing to seed a pre-existing AAH installation" >&2
        exit 1
    fi
    adb -e install app/build/outputs/apk/debug/app-debug.apk
    adb -e install -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
    mkdir -p output/device
    python tools/ci_ui.py --message-save | tee -a "$GITHUB_STEP_SUMMARY"
    python tools/ci_device_receipts.py | tee -a "$GITHUB_STEP_SUMMARY"
    exit 0
fi

adb -e install -r app/build/outputs/apk/debug/app-debug.apk
adb -e install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

mkdir -p output/device
python tools/ci_ui.py | tee -a "$GITHUB_STEP_SUMMARY"
runner=dev.aah.test/androidx.test.runner.AndroidJUnitRunner
adb -e shell am instrument -w -r -e class dev.aah.DualEngineBoundaryDeviceTest \
    -e aahDual true "$runner" | tee output/device/boundaries.log
adb -e shell am instrument -w -r -e class dev.aah.DualEngineDeviceTest \
    -e aahBench fixture -e aahCases read,java,kotlin -e aahPairs 1 "$runner" \
    | tee output/device/workloads.log
python tools/verify_ci_results.py --device output/device | tee -a "$GITHUB_STEP_SUMMARY"
