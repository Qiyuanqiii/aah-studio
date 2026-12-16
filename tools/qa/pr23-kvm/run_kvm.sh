#!/usr/bin/env bash
set -euo pipefail
umask 077
readonly LOCAL_WITNESS=6e89f6110c8c28b8cf90c2f573b76eca602bc4c2
readonly OLD_PR_HEAD=316394ea994b344f42c7209a9b24b2eb9cf588e8
readonly ACTUAL_BASE=d38ff4763c4cd37ed1202e848bab714d46cbf861
readonly TREE=cd48054df14b6b3ae249733143788873354daddc
readonly BC=12d2d3dd82a9ec15e92ec7c7943ee64f6097c6dc12c07e984f1693b77565b9aa
readonly SERIAL=emulator-5564
readonly BRANCH=refs/heads/qa/pr23-kvm-20261216
[[ "${GITHUB_REPOSITORY,,}" == qiyuanqiii/aah-studio && "${GITHUB_REF:?}" == "$BRANCH" && "${GITHUB_EVENT_NAME:?}" == push ]]
test "$(git rev-parse HEAD)" = "${GITHUB_SHA:?}"
SRC="$(git show -s --format=%P HEAD)"
[[ "$SRC" =~ ^[0-9a-f]{40}$ ]]
readonly SRC
test "$(git show -s --format=%P "$SRC")" = "$OLD_PR_HEAD $ACTUAL_BASE"
while IFS= read -r -d '' path; do
  case "$path" in .github/workflows/android.yml|tools/qa/pr23-kvm/*) ;;
    *) echo 'Unexpected path in disposable QA commit.' >&2; exit 1;;
  esac
done < <(git diff --name-only -z "$SRC" HEAD)
test "$(git rev-parse "$SRC^{tree}")" = "$TREE"
test -z "$(git status --porcelain --untracked-files=no)"
here="$(cd -- "$(dirname -- "$0")" && pwd)"
out="${RUNNER_TEMP:?}/aah-pr23-kvm-public"
mkdir -m 700 "$out"
t="$(mktemp -d "$RUNNER_TEMP/aah-pr23-kvm.XXXXXXXX")"
src="$t/product"
emulator_pid=
adb=
cleanup() {
  if [[ -n "$emulator_pid" ]]; then
    "$adb" -s "$SERIAL" emu kill >/dev/null 2>&1 || true
    kill "$emulator_pid" 2>/dev/null || true
    wait "$emulator_pid" 2>/dev/null || true
  fi
  rm -rf -- "$t"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir "$src"
git archive "$SRC" | tar -xf - -C "$src"
echo "Verified immutable production tree $TREE from $SRC"
test -c /dev/kvm || { echo 'KVM device absent; no software emulation fallback.' >&2; exit 1; }
if [[ ! -r /dev/kvm || ! -w /dev/kvm ]]; then
  command -v setfacl >/dev/null
  sudo setfacl -m "u:$(id -un):rw" /dev/kvm
fi
test -r /dev/kvm && test -w /dev/kvm
bash "$here/prepare_toolchain.sh" "$t/tools"
export JAVA_HOME="$t/tools/jdk" ANDROID_HOME="$t/tools/sdk" ANDROID_SDK_ROOT="$t/tools/sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.3.13750724" GRADLE_USER_HOME="$t/gradle"
export ANDROID_USER_HOME="$t/android" ANDROID_AVD_HOME="$t/android/avd"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH" PYTHONDONTWRITEBYTECODE=1
export LANG=C.UTF-8 LC_ALL=C.UTF-8
mkdir -p "$ANDROID_AVD_HOME/AAH23Kvm.avd" "$t/raw-evidence" "$t/keys"
build_tools="$ANDROID_HOME/build-tools/36.0.0"
adb="$ANDROID_HOME/platform-tools/adb"
emu="$ANDROID_HOME/emulator/emulator"
probe="$("$emu" -accel-check)"
grep -Eq 'KVM .* is installed and usable' <<< "$probe"
printf '%s\n' "$probe" > "$out/kvm.txt"
cat > "$ANDROID_AVD_HOME/AAH23Kvm.ini" <<INI
avd.ini.encoding=UTF-8
path=$ANDROID_AVD_HOME/AAH23Kvm.avd
path.rel=avd/AAH23Kvm.avd
target=android-30
INI
cat > "$ANDROID_AVD_HOME/AAH23Kvm.avd/config.ini" <<'INI'
AvdId=AAH23Kvm
avd.ini.displayname=AAH23Kvm
abi.type=x86_64
hw.cpu.arch=x86_64
hw.cpu.ncore=4
hw.gpu.enabled=yes
hw.gpu.mode=swiftshader
hw.lcd.density=200
hw.lcd.height=960
hw.lcd.width=480
hw.keyboard=no
hw.camera.back=none
hw.camera.front=none
hw.audioInput=no
hw.audioOutput=no
skin.name=480x960
skin.path=_no_skin
showDeviceFrame=no
vm.heapSize=256
PlayStore.enabled=false
hw.ramSize=3072
hw.sdCard=no
image.sysdir.1=system-images/android-30/default/x86_64/
tag.display=Default Android System Image
tag.id=default
disk.dataPartition.size=4G
fastboot.forceColdBoot=yes
INI
# Build only the immutable product checkout. No workflow or fixture files enter the APK.
(
  cd "$src"
  python3 engine-lab/tools/prepare_codex.py --abi x86_64
  ./gradlew --no-daemon --max-workers=3 --stacktrace -PlabAbi=x86_64 :app:assembleDebug
)
mapfile -d '' -t bcs < <(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/org.bouncycastle/bcprov-jdk18on/1.87" \
  -type f -name bcprov-jdk18on-1.87.jar -print0)
test "${#bcs[@]}" -eq 1
printf '%s  %s\n' "$BC" "${bcs[0]}" | sha256sum --check --status
prod="$src/app/build/outputs/apk/debug/app-debug.apk"
"$build_tools/aapt" dump badging "$prod" > "$t/product-badging.txt"
grep -Fx "native-code: 'x86_64'" "$t/product-badging.txt"
"$build_tools/apksigner" verify --verbose --print-certs "$prod" > "$t/product-signer.txt"
grep -F 'Verified using v2 scheme (APK Signature Scheme v2): true' "$t/product-signer.txt"
prod_cert="$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' "$t/product-signer.txt")"
prod_hash="$(sha256sum "$prod" | cut -d ' ' -f1)"
[[ "$prod_cert" =~ ^[0-9a-f]{64}$ ]]
"$emu" @AAH23Kvm -port 5564 -accel on -no-window -no-audio -no-boot-anim \
  -gpu swiftshader -no-snapshot -camera-back none -camera-front none >"$t/emulator-private.log" 2>&1 &
emulator_pid=$!
timeout 150 "$adb" -s "$SERIAL" wait-for-device
guest() { "$adb" -s "$SERIAL" shell "$@"; }
prop() { guest getprop "$1" | tr -d '\r'; }
for _ in {1..120}; do
  kill -0 "$emulator_pid"
  [[ "$(prop sys.boot_completed)" == 1 ]] && break
  sleep 2
done
test "$(prop sys.boot_completed)" = 1
test "$(prop ro.build.version.sdk)" = 30
test "$(prop ro.product.cpu.abi)" = x86_64
# Keep probe + forced accel + Android boot mandatory; report optional direct fd evidence honestly.
kvm_fd=false
for fd in /proc/"$emulator_pid"/fd/*; do
  [[ "$(readlink "$fd" 2>/dev/null || true)" != /dev/kvm ]] || kvm_fd=true
done
guest input keyevent KEYCODE_WAKEUP
guest wm size 480x960
guest wm density 200
guest svc wifi disable
guest svc data disable
guest cmd connectivity airplane-mode enable >/dev/null 2>&1 || {
  guest settings put global airplane_mode_on 1
  guest am broadcast -a android.intent.action.AIRPLANE_MODE --ez state true >/dev/null
}
for _ in {1..15}; do
  guest dumpsys connectivity > "$t/connectivity-private.txt"
  grep -Fq 'Active default network: none' "$t/connectivity-private.txt" && break
  sleep 2
done
test "$(guest settings get global airplane_mode_on | tr -d '\r')" = 1
grep -Fq 'Active default network: none' "$t/connectivity-private.txt"
timeout 120 "$adb" -s "$SERIAL" install -t "$prod" | grep -Fx Success
installed="$(guest pm path dev.aah | tr -d '\r' | sed -n 's/^package://p')"
[[ "$installed" == /data/app/*/base.apk ]]
test "$(guest sha256sum "$installed" | cut -d ' ' -f1)" = "$prod_hash"
guest dumpsys package dev.aah > "$t/package-private.txt"
grep -Fq 'primaryCpuAbi=x86_64' "$t/package-private.txt"
python3 - "$out/runner.json" "$prod_hash" "$prod_cert" "$kvm_fd" "$BC" "$SRC" "$TREE" "$LOCAL_WITNESS" "$OLD_PR_HEAD" "$ACTUAL_BASE" <<'PY'
import json, os, sys
from pathlib import Path
output, apk, signer, fd, bc, src, tree, local, old, base = sys.argv[1:]
Path(output).write_text(json.dumps({
    "test": "AAH #23 synthetic Android build and signing", "source_commit": src, "source_tree": tree, "local_same_tree_witness": local, "source_parents": [old,base],
    "harness_commit": os.environ["GITHUB_SHA"], "branch": os.environ["GITHUB_REF"], "github_run_id": os.environ["GITHUB_RUN_ID"],
    "github_run_attempt": os.environ["GITHUB_RUN_ATTEMPT"], "runner_image": os.environ.get("ImageVersion","recorded-in-GitHub-run"),
    "emulator": "37.3.10 / build 16970787", "android_api": 30, "android_abi": "x86_64",
    "emulator_hardware_acceleration": "KVM; emulator -accel on; no TCG fallback", "kvm_fd_observed": fd == "true",
    "guest_default_network": "none", "guest_airplane_mode": True, "jdk": "17.0.21.1+2", "gradle": "9.3.1",
    "bcprov_sha256": bc, "installed_product_apk_sha256": apk, "installed_product_signer_sha256": signer,
}, indent=2)+"\n")
PY
# Fixture keystores are generated locally. Do not print their passwords or publish their files.
fixture_password="$(openssl rand -hex 12)"
for mode in PKCS12 JKS; do
  case "$mode" in PKCS12) key=one.p12;; JKS) key=deny.jks;; esac
  keytool -genkeypair -noprompt -alias aah-release-fixture -keyalg RSA -keysize 2048 \
    -sigalg SHA256withRSA -dname 'CN=AAH synthetic test' -validity 30 -storetype "$mode" \
    -keystore "$t/keys/$key" -storepass "$fixture_password" -keypass "$fixture_password" \
    > "$t/keytool-private.txt" 2>&1
done
expected_cert="$(keytool -exportcert -alias aah-release-fixture -storetype PKCS12 \
  -keystore "$t/keys/one.p12" -storepass "$fixture_password" | sha256sum | cut -d ' ' -f1)"
[[ "$expected_cert" =~ ^[0-9a-f]{64}$ ]]
test "$prod_cert" != "$expected_cert"
guest mkdir -p /sdcard/Download
"$adb" -s "$SERIAL" push "$t/keys/one.p12" /sdcard/Download/aah-java17-one.p12 > "$t/push-private.txt"
"$adb" -s "$SERIAL" push "$t/keys/deny.jks" /sdcard/Download/aah-deny-fixture.jks >> "$t/push-private.txt"
(cd "$here/project"; sha256sum --check ../project.sha256)
set +e
timeout 840 python3 "$here/device_gate.py" --serial "$SERIAL" --apksigner "$build_tools/apksigner" \
  --expected-cert "$expected_cert" --fixture-password "$fixture_password" --evidence "$t/raw-evidence"
ui_exit=$?
set -e
python3 "$here/verify_receipt.py" "$t/raw-evidence" "$out" "$expected_cert" "$ui_exit"
