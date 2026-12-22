#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C
export GIT_AUTHOR_NAME='AAH validation' GIT_AUTHOR_EMAIL=validation@localhost
export GIT_COMMITTER_NAME='AAH validation' GIT_COMMITTER_EMAIL=validation@localhost
umask 022
readonly REF=refs/heads/dot-verify/aah-35-36-device
readonly CONTROL="$(git rev-parse --show-toplevel)"
readonly EVIDENCE="$RUNNER_TEMP/aah-gate-evidence"
readonly WORK="$RUNNER_TEMP/aah-source"
readonly HARNESS="$CONTROL/.github/dot-aah-gate/AahMergeGateDeviceTest.kt"
mkdir -p "$EVIDENCE"
ADB_BIN="$ANDROID_HOME/platform-tools/adb"
AAPT_BIN="$ANDROID_HOME/build-tools/$BUILD_TOOLS/aapt"
APK_SIGNER="$ANDROID_HOME/build-tools/$BUILD_TOOLS/apksigner"
EMULATOR="$ANDROID_HOME/emulator/emulator"

frozen() {
  test "$GITHUB_REF" = "$REF"
  test "$GITHUB_EVENT_NAME" = push
  test "${GITHUB_REPOSITORY,,}" = qiyuanqiii/aah-studio
  test "$(git rev-parse HEAD)" = "$GITHUB_SHA"
  test "$(git cat-file -p HEAD | sed -n 's/^parent //p')" = "$MAIN_SHA"
  local origin
  origin="$(git remote get-url origin)"
  origin="${origin%.git}"
  test "${origin,,}" = https://github.com/qiyuanqiii/aah-studio
}

compare_remote() {
  local got
  got="$(git ls-remote --refs origin refs/heads/main refs/pull/35/head refs/pull/36/head)" || return 1
  printf '%s\n' "$got"
  for ref in "refs/heads/main:$MAIN_SHA" "refs/pull/35/head:$HEAD_35" "refs/pull/36/head:$HEAD_36"; do
    test "$(printf '%s\n' "$got" | awk -v r="${ref%:*}" '$2==r{print $1}')" = "${ref#*:}" || return 1
  done
}

freeze() {
  frozen
  compare_remote | tee "$EVIDENCE/remote-before.tsv"
  git fetch --no-tags --no-recurse-submodules origin refs/heads/main refs/pull/35/head refs/pull/36/head
  test "$(git show -s --format=%P "$HEAD_35")" = "$MAIN_SHA"
  test "$(git show -s --format=%P "$HEAD_36")" = "$MAIN_SHA"
  test "$(git rev-parse "$HEAD_35^{tree}")" = "$TREE_35"
  git worktree add --detach "$WORK" "$MAIN_SHA"
  for pr in 35 36; do
    local head tree parent
    parent="$(git -C "$WORK" rev-parse HEAD)"
    if [[ $pr = 35 ]]; then head=$HEAD_35; tree=$TREE_35; else head=$HEAD_36; tree=$TREE_36; fi
    git -C "$WORK" merge --squash "$head"
    test "$(git -C "$WORK" write-tree)" = "$tree"
    git -C "$WORK" -c user.name='AAH validation' -c user.email=validation@localhost -c commit.gpgsign=false commit -m "Local verification squash PR $pr"
    test "$(git -C "$WORK" rev-parse HEAD^{tree})" = "$tree"
    test "$(git -C "$WORK" show -s --format=%P HEAD)" = "$parent"
    git -C "$WORK" diff --quiet HEAD
    {
      printf 'PR=%s\nHEAD=%s\nTREE=%s\nORIGINAL_MAIN=%s\nPARENT=%s\nLOCAL_COMMIT=%s\n' "$pr" "$head" "$tree" "$MAIN_SHA" "$parent" "$(git -C "$WORK" rev-parse HEAD)"
      git -C "$WORK" diff --name-status "$parent" HEAD
    } | tee "$EVIDENCE/source-$pr.txt"
    git -C "$WORK" rev-parse HEAD > "$EVIDENCE/local-$pr.oid"
  done
  sha256sum "$HARNESS" | sed "s|$CONTROL/||" > "$EVIDENCE/test-harness.sha256"
}

sdk() {
  frozen
  test "$(uname -m)" = "$ANDROID_ABI"
  test -c /dev/kvm
  if [[ ! -r /dev/kvm || ! -w /dev/kvm ]]; then
    echo 'KVM is present but not accessible; granting access only on this ephemeral Actions runner.'
    sudo chmod 0666 /dev/kvm
  fi
  local manager="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
  test -x "$manager"
  test -s "$ANDROID_HOME/licenses/android-sdk-license"
  df -h "$ANDROID_HOME" "$RUNNER_TEMP" | tee "$EVIDENCE/disk-before-sdk.txt"
  "$manager" "platforms;android-36" "build-tools;$BUILD_TOOLS" "ndk;$NDK_VERSION" emulator platform-tools "$ANDROID_IMAGE" </dev/null | tee "$EVIDENCE/sdk-setup.log"
  test -s "$ANDROID_HOME/platforms/android-36/android.jar"
  test -x "$ADB_BIN"
  test -s "$ANDROID_HOME/ndk/$NDK_VERSION/source.properties"
  test -s "$ANDROID_HOME/system-images/android-30/google_apis/$ANDROID_ABI/system.img"
  df -h "$ANDROID_HOME" "$RUNNER_TEMP" | tee "$EVIDENCE/disk-after-sdk.txt"
  test "$(df -B1 --output=avail "$RUNNER_TEMP" | tail -n1)" -ge $((6 * 1024 * 1024 * 1024))
  "$EMULATOR" -accel-check | tee "$EVIDENCE/kvm.log"
  grep -qi 'KVM.*usable' "$EVIDENCE/kvm.log"
  "$EMULATOR" -version > "$EVIDENCE/emulator-version.txt"
  printf 'no\n' | "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd --force -n dot-aah-gate -k "$ANDROID_IMAGE" --device pixel_2
}

adb_run() { "$ADB_BIN" -s "$ANDROID_SERIAL" "$@"; }

instrument() {
  local method=$1 log="$EVIDENCE/$2-instrumentation.txt" rc
  set +e
  timeout 900 "$ADB_BIN" -s "$ANDROID_SERIAL" shell am instrument -w -r     -e class "dev.aah.AahMergeGateDeviceTest#$method"     dev.aah.test/androidx.test.runner.AndroidJUnitRunner | tr -d '\r' | tee "$log"
  rc=${PIPESTATUS[0]}
  set -e
  test "$rc" -eq 0
  test "$(grep -c '^INSTRUMENTATION_STATUS_CODE: 1$' "$log")" = 1
  test "$(grep -c '^INSTRUMENTATION_STATUS_CODE: 0$' "$log")" = 1
  test "$(grep -c '^INSTRUMENTATION_STATUS: numtests=1$' "$log")" -ge 1
  grep -Fx "INSTRUMENTATION_STATUS: test=$method" "$log"
  grep -Fx 'INSTRUMENTATION_STATUS: class=dev.aah.AahMergeGateDeviceTest' "$log"
  grep -Fx 'OK (1 test)' "$log"
  grep -Fx 'INSTRUMENTATION_CODE: -1' "$log"
  if grep -Eq 'INSTRUMENTATION_STATUS_CODE: -|INSTRUMENTATION_FAILED|FAILURES!!!|Process crashed|AssumptionViolated|ignored:|skipped:' "$log"; then return 1; fi
}

build_install() {
  local pr=$1 tree oid target app test_apk
  oid="$(cat "$EVIDENCE/local-$pr.oid")"
  if [[ $pr = 35 ]]; then tree=$TREE_35; else tree=$TREE_36; fi
  git -C "$WORK" checkout --detach "$oid"
  test "$(git -C "$WORK" rev-parse HEAD^{tree})" = "$tree"
  git -C "$WORK" diff --quiet HEAD
  target="$WORK/app/src/androidTest/java/dev/aah/AahMergeGateDeviceTest.kt"
  if git -C "$WORK" ls-files --error-unmatch app/src/androidTest/java/dev/aah/AahMergeGateDeviceTest.kt >/dev/null 2>&1; then return 1; fi
  cp "$HARNESS" "$target"
  if [[ $pr = 35 ]]; then
    (cd "$WORK" && python -m unittest discover -s tools -p 'test_gradle_worker.py' -v 2>&1) | tee "$EVIDENCE/35-host-zip.log"
    grep -Fx 'OK' "$EVIDENCE/35-host-zip.log"
    grep -E '^test_epoch_dated_cache_exports_and_checks_from_cli .* ok$' "$EVIDENCE/35-host-zip.log"
  fi
  (cd "$WORK"
   python engine-lab/tools/prepare_codex.py --abi "$ANDROID_ABI"
   ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$NDK_VERSION" ./gradlew --no-daemon --max-workers=2 --stacktrace \
     -P"labAbi=$ANDROID_ABI" :app:assembleDebug :app:assembleDebugAndroidTest) 2>&1 | tee "$EVIDENCE/$pr-build.log"
  git -C "$WORK" diff --quiet HEAD
  test "$(git -C "$WORK" rev-parse HEAD^{tree})" = "$tree"
  app="$WORK/app/build/outputs/apk/debug/app-debug.apk"
  test_apk="$WORK/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
  (cd "$WORK" && sha256sum "${app#"$WORK/"}" "${test_apk#"$WORK/"}") | tee "$EVIDENCE/$pr-apks.sha256"
  "$AAPT_BIN" dump badging "$app" | tee "$EVIDENCE/$pr-app-badging.txt"
  grep -Fx "native-code: '$ANDROID_ABI'" "$EVIDENCE/$pr-app-badging.txt"
  "$APK_SIGNER" verify --print-certs "$app" > "$EVIDENCE/$pr-app-signing.txt"
  "$APK_SIGNER" verify --print-certs "$test_apk" > "$EVIDENCE/$pr-test-signing.txt"
  local app_cert test_cert
  app_cert="$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' "$EVIDENCE/$pr-app-signing.txt")"
  test_cert="$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' "$EVIDENCE/$pr-test-signing.txt")"
  [[ "$app_cert" =~ ^[0-9a-fA-F]{64}$ ]]
  test "$app_cert" = "$test_cert"
  adb_run install -t "$app" | tee "$EVIDENCE/$pr-install-app.txt"; grep -Fx Success "$EVIDENCE/$pr-install-app.txt"
  adb_run install -t "$test_apk" | tee "$EVIDENCE/$pr-install-test.txt"; grep -Fx Success "$EVIDENCE/$pr-install-test.txt"
  adb_run shell pm list instrumentation | tr -d '\r' | grep -F 'dev.aah.test/androidx.test.runner.AndroidJUnitRunner (target=dev.aah)' | tee "$EVIDENCE/$pr-runner.txt"
}

run() {
  frozen
  compare_remote | tee "$EVIDENCE/remote-before-device.tsv"
  "$EMULATOR" -avd dot-aah-gate -port 5554 -no-window -no-audio -no-snapshot -no-boot-anim -camera-back none -camera-front none -gpu swiftshader -accel on > "$EVIDENCE/emulator.log" 2>&1 &
  emulator_pid=$!
  trap 'adb_run logcat -d > "$EVIDENCE/logcat.txt" 2>&1 || true; adb_run emu kill >/dev/null 2>&1 || kill "$emulator_pid" 2>/dev/null || true' EXIT
  timeout 300 "$ADB_BIN" -s "$ANDROID_SERIAL" wait-for-device
  local boot=0
  for _ in $(seq 1 150); do
    if [[ "$(adb_run shell getprop sys.boot_completed | tr -d '\r')" = 1 ]]; then boot=1; break; fi
    kill -0 "$emulator_pid"; sleep 2
  done
  test "$boot" = 1
  {
    adb_run shell getprop ro.build.fingerprint
    adb_run shell getprop ro.product.cpu.abilist
    adb_run shell getprop ro.kernel.qemu
    adb_run shell getprop ro.build.version.sdk
    adb_run shell getprop sys.boot_completed
  } | tr -d '\r' | tee "$EVIDENCE/device.txt"
  test "$(adb_run shell getprop ro.product.cpu.abi | tr -d '\r')" = "$ANDROID_ABI"
  test "$(adb_run shell getprop ro.kernel.qemu | tr -d '\r')" = 1
  test "$(adb_run shell getprop ro.build.version.sdk | tr -d '\r')" = 30
  adb_run shell input keyevent 82
  adb_run shell settings put global window_animation_scale 0
  adb_run shell settings put global transition_animation_scale 0
  adb_run shell settings put global animator_duration_scale 0
  build_install 35
  instrument launchStudio 35
  adb_run uninstall dev.aah.test | grep -Fx Success
  adb_run uninstall dev.aah | grep -Fx Success
  build_install 36
  adb_run shell mkdir -p /sdcard/Documents/AAHMergeGate
  instrument buildsOfflineProjectWithLeadingBom 36
  compare_remote | tee "$EVIDENCE/remote-after.tsv"
  {
    echo '## AAH exact-tree Android validation passed'
    printf -- '- #35 tree `%s`: cache ZIP host test and installed Android launch test passed.\n' "$TREE_35"
    printf -- '- #35→#36 tree `%s`: installed Android offline BOM project build passed.\n' "$TREE_36"
    echo "- KVM, Android API 30, $ANDROID_ABI; each instrumentation selector ran exactly one case without skip."
  } | tee "$EVIDENCE/PASSED.md" >> "$GITHUB_STEP_SUMMARY"
}

case "${1:-}" in
  freeze) freeze ;;
  sdk) sdk ;;
  run) run ;;
  *) exit 2 ;;
esac
