#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
profile="$1"; work="$2"; prod="$3"; test_apk="$4"; prod_hash="$5"; test_hash="$6"; cert="$7"; script="$8"; result="$9"
witness="${10}"; tree="${11}"; derivative="${12}"
mkdir -m 700 -p "$ANDROID_AVD_HOME/AAH-QA-30.avd"
readonly serial=emulator-5554 avd=AAH-QA-30
readonly adb="$ANDROID_SDK_ROOT/platform-tools/adb" emu="$ANDROID_SDK_ROOT/emulator/emulator"
test -c /dev/kvm && test -r /dev/kvm && test -w /dev/kvm
test "$(ip -o link show | wc -l)" -eq 1
test -z "$(ip -4 route show default)"
test -z "$(ip -6 route show default)"
probe="$("$emu" -accel-check 2>&1)"
grep -Eq 'KVM .* is installed and usable' <<< "$probe"
case "$profile" in
  native) w=480; h=960; density=200;;
  wide) w=900; h=720; density=160;;
  *) exit 2;;
esac
cat > "$ANDROID_AVD_HOME/$avd.ini" <<INI
avd.ini.encoding=UTF-8
path=$ANDROID_AVD_HOME/$avd.avd
path.rel=avd/$avd.avd
target=android-30
INI
cat > "$ANDROID_AVD_HOME/$avd.avd/config.ini" <<INI
AvdId=$avd
avd.ini.displayname=$avd
abi.type=x86_64
hw.cpu.arch=x86_64
hw.cpu.ncore=4
hw.gpu.enabled=yes
hw.gpu.mode=swiftshader
hw.lcd.density=$density
hw.lcd.height=$h
hw.lcd.width=$w
hw.keyboard=no
hw.mainKeys=no
hw.camera.back=none
hw.camera.front=none
hw.audioInput=no
hw.audioOutput=no
skin.name=${w}x${h}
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
# Both processes originate in a fresh namespace with only loopback.
"$adb" start-server
"$emu" @"$avd" -port 5554 -accel on -no-window -no-audio -no-boot-anim -gpu swiftshader \
  -no-snapshot -camera-back none -camera-front none >"$work/logs/emulator" 2>&1 &
pid=$!
cleanup() {
  "$adb" -s "$serial" emu kill >/dev/null 2>&1 || true
  kill "$pid" 2>/dev/null || true
  wait "$pid" 2>/dev/null || true
  "$adb" kill-server >/dev/null 2>&1 || true
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
timeout 150 "$adb" -s "$serial" wait-for-device
g() { "$adb" -s "$serial" shell "$@" | tr -d '\r'; }
unlocked() { g dumpsys activity users | grep -E 'User #0: state=RUNNING_UNLOCKED|UserState.*RUNNING_UNLOCKED' >/dev/null; }
for _ in {1..120}; do
  kill -0 "$pid"
  if [[ "$(g getprop sys.boot_completed)" == 1 ]] && unlocked; then break; fi
  sleep 2
done
test "$(g getprop sys.boot_completed)" = 1
unlocked
test "$(g getprop ro.build.version.sdk)" = 30
test "$(g getprop ro.product.cpu.abi)" = x86_64
test "$(g getprop ro.build.fingerprint | wc -c)" -gt 8
fingerprint_sha="$(g getprop ro.build.fingerprint | sha256sum | cut -d ' ' -f1)"
# Observe a real VM/vCPU descriptor for this Android emulator or a descendant.
qemu_pid="$(python3 - "$pid" <<'PY'
import os,sys
from pathlib import Path
pending=[int(sys.argv[1])]; seen=set()
while pending:
    pid=pending.pop()
    if pid in seen: continue
    seen.add(pid)
    tasks=Path(f"/proc/{pid}/task")
    if not tasks.exists(): continue
    for fd in Path(f"/proc/{pid}/fd").glob("*"):
        try: target=os.readlink(fd)
        except OSError: continue
        if target.startswith("anon_inode:") and ("kvm-vm" in target or "kvm-vcpu" in target):
            print(pid); sys.exit(0)
    for entry in tasks.glob("*/children"):
        try: pending.extend(map(int,entry.read_text().split()))
        except OSError: pass
raise SystemExit("No observed KVM VM/vCPU descriptor for the actual emulator")
PY
)"
[[ "$qemu_pid" =~ ^[0-9]+$ ]]
# Boot completion does not imply that the shell services have registered.
mark_preparation_failure() {
  case "$1" in
    guest_wake|guest_dismiss_keyguard|guest_disable_wifi|guest_disable_data|guest_enable_airplane|guest_offline_before|guest_offline_after)
      printf '%s\n' "$1" >"$work/private/preparation-stage";;
    *) return 2;;
  esac
}
prepare_shell() {
  local limit=15
  [[ "$1" != input ]] || limit=45
  timeout --kill-after=2s "${limit}s" "$adb" -s "$serial" shell "$@"
}
guest_prepare() {
  local marker="$1" service="$2" output rc attempt
  local missing_input='android.os.ServiceManager$ServiceNotFoundException: No service published for: input'
  shift 2
  local started=$SECONDS
  for attempt in {1..16}; do
    if output="$(prepare_shell "$@" 2>&1)"; then
      # Do not trust a contradictory success status from a wrapper.
      if [[ "$output" == "cmd: Can't find service:"* || "$output" == *"No service published for:"* ||
            "$output" == *"SecurityException:"* ]]; then
        mark_preparation_failure "$marker"
        return 1
      fi
      return 0
    else
      rc=$?
    fi
    output="${output//$'\r'/}"
    # Android 11 cmd returns 20 for a missing binder service. The API 30 input
    # launcher instead uses app_process, which reports the precise cause below.
    if [[ "$rc" == 20 && "$output" == "cmd: Can't find service: $service" ]] ||
       [[ "$service" == input && "$rc" == 1 &&
          "$output" == "java.lang.IllegalStateException: $missing_input"$'\n'* &&
          $'\n'"$output"$'\n' == *$'\n'"Caused by: $missing_input"$'\n'* ]]; then
      if (( attempt < 16 && SECONDS - started < 70 )); then sleep 2; continue; fi
    fi
    mark_preparation_failure "$marker"
    return "$rc"
  done
}
guest_prepare guest_wake input input keyevent KEYCODE_WAKEUP
guest_prepare guest_dismiss_keyguard window wm dismiss-keyguard
guest_prepare guest_disable_wifi wifi svc wifi disable
guest_prepare guest_disable_data phone svc data disable
guest_prepare guest_enable_airplane connectivity cmd connectivity airplane-mode enable
offline() {
  local mode networks defaults
  mode="$(prepare_shell settings get global airplane_mode_on 2>/dev/null)" || return 1
  [[ "${mode//$'\r'/}" == 1 ]] || return 1
  networks="$(prepare_shell dumpsys connectivity 2>/dev/null)" || return 1
  defaults="$(sed -n 's/^[[:blank:]]*Active default network:[[:blank:]]*/network=/p' <<< "${networks//$'\r'/}")"
  # Exactly one reported default network, and it must be none.
  [[ "$defaults" == network=none ]]
}
for _ in {1..15}; do offline && break; sleep 2; done
offline || { mark_preparation_failure guest_offline_before; exit 1; }
# The hardware geometry was set before AAH started; do not resize during the test.
g am get-config >"$work/logs/android-config"
w_dp="$(python3 - "$work/logs/android-config" "$profile" <<'PY'
import re,sys
s=open(sys.argv[1],encoding="utf-8").read()
m=re.search(r"^config: .*?-w(\d+)dp(?:-|$)",s,re.M)
if not m or not (int(m[1])<600 if sys.argv[2]=="native" else int(m[1])>=820):
    raise SystemExit("Actual Android configuration is not the required layout class")
print(int(m[1]))
PY
)"
expected_runner='instrumentation:dev.aah.test/androidx.test.runner.AndroidJUnitRunner (target=dev.aah)'
timeout 120 "$adb" -s "$serial" install -t "$prod" | tr -d '\r' | grep -Fx Success >/dev/null
timeout 120 "$adb" -s "$serial" install -t "$test_apk" | tr -d '\r' | grep -Fx Success >/dev/null
backing_sha() {
  local installed
  installed="$(g pm path "$1" | sed -n 's/^package://p')"
  [[ "$installed" == /data/app/*/base.apk && "$installed" != *$'\n'* ]]
  g sha256sum "$installed" | cut -d ' ' -f1
}
test "$(backing_sha dev.aah)" = "$prod_hash"
test "$(backing_sha dev.aah.test)" = "$test_hash"
g dumpsys package dev.aah >"$work/logs/product-package"
grep -Fq 'primaryCpuAbi=x86_64' "$work/logs/product-package"
g pm list instrumentation >"$work/logs/instrumentation-list"
grep -Fxq "$expected_runner" "$work/logs/instrumentation-list"
here="$(cd -- "$(dirname -- "$0")" && pwd -P)"
args=(--serial "$serial" --avd-name "$avd" --product "$prod" --android-test "$test_apk" --sdk "$ANDROID_SDK_ROOT" --out "$work/private")
if [[ "$profile" == native ]]; then
  args+=(--checkout "$work/product" --source-tree "$tree" --product-commit "$derivative" --source-witness "$work/source-witness.json" \
    --expected-product-sha "$prod_hash" --expected-test-sha "$test_hash" --expected-cert "$cert" --emulator-pid "$qemu_pid")
fi
set +e
python3 "$here/$script" "${args[@]}"
rc=$?
set -e
offline || { mark_preparation_failure guest_offline_after; exit 1; }
test "$(backing_sha dev.aah)" = "$prod_hash"
test "$(backing_sha dev.aah.test)" = "$test_hash"
python3 - "$work/private/device.json" "$prod_hash" "$test_hash" "$cert" "$fingerprint_sha" "$w_dp" "$w" "$h" "$density" <<'PY'
import json,sys
from pathlib import Path
p,prod,test,cert,fp,dp,w,h,density=sys.argv[1:]
Path(p).write_text(json.dumps({
    "android_api":30,"android_abi":"x86_64","fixed_emulator":"37.3.10/build16970787",
    "kvm_actual_vm_or_vcpu_fd":True,"emulator_accel_flag":"on","android_booted_and_unlocked":True,
    "guest_fingerprint_sha256":fp,"width_dp":int(dp),"configured_pixels":[int(w),int(h)],"configured_density":int(density),
    "host_guest_product_apk_sha256":prod,"host_guest_test_apk_sha256":test,
    "both_apks_v2_and_same_debug_certificate_sha256":cert,"offline_before_and_after":True,"host_guest_namespace_has_only_loopback":True
},indent=2)+"\n")
PY
exit "$rc"
