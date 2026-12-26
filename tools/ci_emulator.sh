#!/usr/bin/env bash
set -euo pipefail

# Only install on the single disposable x86_64 emulator created by the runner.
[[ "$(adb -e shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$(adb -e shell getprop ro.product.cpu.abi | tr -d '\r')" == x86_64 ]]
# sys.boot_completed can precede the launcher's first package broadcasts.
adb -e shell am wait-for-broadcast-idle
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
