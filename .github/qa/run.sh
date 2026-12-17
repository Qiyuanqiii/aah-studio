#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
profile="${1:?expected native or wide}"
case "$profile" in
  native) branch=qa/native-first-run-kvm-20261217-picker-local; witness=729adf2722e8268c0be398cf70a33b6d74371996; tree=9d976927e4279c0a4020c2d1875a02c33b69839f; diff=a750a28cb6e4b3809bc15220839f8305c25a7635a5a7be59668bc3ff04faf1e3; script=native_first_run_kvm.py; result=native-first-run.json;;
  wide) branch=qa/core-zh-en-wide-kvm-20261217-r2; witness=a4642b3038547208f98894448b74238577bd38ef; tree=33ba5a63fa071444cd5f813b19e74721494810ac; diff=fdf8048c5ba038772471858ca7fc892301c34a849f545c397abc2a07b99392d1; script=core_wide_kvm.py; result=core-wide.json;;
  *) exit 2;;
esac
readonly base=797f9c1a79ea2a19b0472d1a083514d497716134 base_tree=cd48054df14b6b3ae249733143788873354daddc
readonly here="$(cd -- "$(dirname -- "$0")" && pwd -P)"
readonly work="$(mktemp -d "${RUNNER_TEMP:?}/aah-kvm-qa.XXXXXXXX")"
readonly safe="$RUNNER_TEMP/aah-synthetic-evidence"
readonly ns="aah-qa-${GITHUB_RUN_ID:?}"
[[ "$GITHUB_RUN_ID" =~ ^[0-9]+$ ]]
mkdir -m 700 "$safe" "$work/logs" "$work/product" "$work/guest-home" "$work/private"
mkdir -m 700 "$work/guest-home/.android"
step=trigger
ns_created=false
finish() {
  status=$?
  trap - EXIT
  if [[ "$ns_created" == true ]]; then sudo ip netns delete "$ns" >/dev/null 2>&1 || true; fi
  python3 - "$safe/outcome.json" "$profile" "$step" "$status" "$work/logs" <<'PY'
import json, re, sys
from pathlib import Path
p, profile, step, status, logs = sys.argv[1:]
outcome = {"profile": profile, "status": "PASS" if status == "0" else "BLOCKED",
           "last_stage": step, "exit_status": int(status)}
# Keep only a fixed hint. Never export raw Gradle, downloader or compiler text.
if status != "0" and step in ("prepare_engine_inputs", "gradle_bootstrap", "assemble_app", "assemble_android_test"):
    log = Path(logs) / step
    tail = b""
    try:
        if not log.is_symlink() and log.is_file():
            with log.open("rb") as stream:
                stream.seek(max(0, log.stat().st_size - 65536))
                tail = stream.read(65536).lower()
    except OSError:
        pass
    if step == "prepare_engine_inputs":
        # A retired Termux package may fall back from 404/410 to the pinned archive.
        # Report the final failed request, not the first lookup that prompted fallback.
        tail = tail.rsplit(b"during handling of the above exception, another exception occurred:", 1)[-1]
    # Interpret these as HTTP statuses only in downloader/protocol messages, not
    # arbitrary source line numbers or file names.
    http_patterns = (
        rb"\bhttp(?:/[0-9](?:\.[0-9]+)?)?[ \t]+(?:(?:error|response code|status code|code):?[ \t]+)?([1-5][0-9]{2})\b",
        rb"\breceived status code:?[ \t]+([1-5][0-9]{2}) from server\b",
        rb"\bcurl: \(22\) the requested url returned error:[ \t]+([1-5][0-9]{2})\b",
    )
    http_codes = {int(code) for pattern in http_patterns for code in re.findall(pattern, tail)}
    http_hints = {
        "rate_limited": 429 in http_codes, "http_forbidden": 403 in http_codes,
        "http_not_found": 404 in http_codes, "http_gone": 410 in http_codes,
        "http_server_error": any(500 <= code <= 599 for code in http_codes),
    }
    hints = (
        ("disk_full", (b"no space left on device", b"disk quota exceeded")),
        ("out_of_memory", (b"outofmemoryerror", b"cannot allocate memory")),
        ("digest_mismatch", (b"sha-256 mismatch", b"verification of gradle distribution failed",
                             b"dependency verification failed")),
        *((category, ()) for category in http_hints),
        ("tls_failure", (b"certificate_verify_failed", b"sslhandshakeexception", b"pkix path building failed")),
        ("dns_failure", (b"unknownhostexception", b"failure in name resolution", b"name or service not known")),
        ("network_timeout", (b"read timed out", b"connection timed out", b"sockettimeoutexception",
                             b"timeouterror: timed out", b"urlopen error timed out")),
        ("dependency_resolution", (b"could not resolve all", b"could not download", b"could not get resource")),
        ("compile_error", (b"compilation error", b"compilation failed", b"unresolved reference")),
        ("daemon_stopped", (b"daemon disappeared unexpectedly",)),
    )
    outcome["build_error_hint"] = next((code for code, markers in hints if http_hints.get(code) or any(m in tail for m in markers)),
                                       "unclassified")
Path(p).write_text(json.dumps(outcome, indent=2) + "\n")
PY
  rm -rf -- "$work"
  printf 'Exact QA %s: %s (exit %s)\n' "$profile" "$step" "$status"
  exit "$status"
}
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
[[ "${GITHUB_REPOSITORY,,}" == qiyuanqiii/aah-studio && "${GITHUB_REF:?}" == "refs/heads/$branch" &&
   "${GITHUB_EVENT_NAME:?}" == push && "${GITHUB_RUN_ATTEMPT:?}" == 1 && "$(git rev-parse HEAD)" == "${GITHUB_SHA:?}" ]]
python3 - "$GITHUB_EVENT_PATH" "$GITHUB_REF" "$GITHUB_SHA" <<'PY'
import json,sys
with open(sys.argv[1]) as data: event=json.load(data)
if not (event.get("created") is True and event.get("deleted") is False and event.get("forced") is False
        and event.get("before") == "0"*40 and event.get("ref")==sys.argv[2] and event.get("after")==sys.argv[3]):
    raise SystemExit("Expected only the first non-forced creation push of this QA ref")
PY
step=source_binding
product_commit="$(git show -s --format=%P HEAD)"
[[ "$product_commit" =~ ^[0-9a-f]{40}$ ]]
[[ "$(git show -s --format=%P "$product_commit")" == "$base" ]]
[[ "$(git rev-parse "$base^{tree}")" == "$base_tree" && "$(git rev-parse "$product_commit^{tree}")" == "$tree" ]]
[[ "$(git -c core.abbrev=7 diff --no-ext-diff --no-textconv --no-color "$base" "$product_commit" | sha256sum | cut -d ' ' -f1)" == "$diff" ]]
[[ -z "$(git status --porcelain=v1 --untracked-files=no)" ]]
while IFS= read -r -d '' path; do
  case "$path" in
    .github/workflows/android.yml|.github/qa/run.sh|.github/qa/device.sh|.github/qa/prepare_toolchain.sh|.github/qa/toolchain.lock|".github/qa/$script") ;;
    .github/qa/native-insets-trace.patch) [[ "$profile" == native ]] ;;
    *) echo 'Unexpected path in QA carrier' >&2; exit 1;;
  esac
done < <(git diff --no-renames --name-only -z "$product_commit" HEAD)
test "$(git diff --no-renames --numstat "$product_commit" HEAD -- .github/workflows/android.yml | wc -l)" -eq 1
test "$(git ls-tree -r --name-only HEAD -- .github/workflows)" = ".github/workflows/android.yml"
test -f "$here/$script"
git archive "$product_commit" | tar -xf - -C "$work/product"
python3 - "$safe/source.json" "$work/source-witness.json" "$profile" "$branch" "$base" "$witness" "$tree" "$diff" "$product_commit" "$GITHUB_SHA" "$GITHUB_RUN_ID" <<'PY'
import json,sys
from pathlib import Path
p,local,profile,branch,base,witness,tree,diff,product,carrier,run=sys.argv[1:]
Path(local).write_text(json.dumps(dict(tree=tree, product_commit=product, parent=base, diff_sha256=diff))+"\n")
Path(p).write_text(json.dumps({
    "profile":profile,"branch":branch,"base":base,"original_exact_witness":witness,
    "product_source_tree":tree,"product_diff_sha256":diff,"product_archive_commit":product,
    "qa_carrier_commit":carrier,"run_id":int(run),"archived_product_excludes_qa_files":True
},indent=2)+"\n")
PY
# Pin the only allowed instrumentation overlay independently of the unchanged product.
step=instrumentation_overlay
trace="$here/native-insets-trace.patch"
test_path=app/src/androidTest/java/dev/aah/StudioFirstRunInsetsDeviceTest.kt
readonly trace_sha="444c92097d0d666b1b92f501a2cc5ab8091930576705c2add20103562878de82"
readonly test_before="5d71e07e0d3853cbb87c0545c801544ad93a8bc2bd9177bc37ad4daad5222800"
readonly test_after="8ffff4d07b99dd833b50396d3b277f68569ec660695f4e0efcb92817748679f6"
[[ -f "$trace" && ! -L "$trace" && -f "$work/product/$test_path" && ! -L "$work/product/$test_path" ]]
printf '%s  %s\n' "$trace_sha" "$trace" "$test_before" "$work/product/$test_path" | sha256sum --check --status
(
  cd -- "$work/product"
  git apply --check --whitespace=error --include="$test_path" "$trace"
  git apply --whitespace=error --include="$test_path" "$trace"
)
printf '%s  %s\n' "$test_after" "$work/product/$test_path" | sha256sum --check --status
python3 - "$safe/source.json" "$work/source-witness.json" "$trace_sha" "$test_before" "$test_after" <<'PY'
import json,sys
from pathlib import Path
for path in map(Path,sys.argv[1:3]):
    proof=json.loads(path.read_text())
    proof["instrumentation_only"]={"patch_sha256":sys.argv[3],"original_test_sha256":sys.argv[4],
                                   "traced_test_sha256":sys.argv[5]}
    path.write_text(json.dumps(proof,indent=2)+"\n")
PY
step=kvm_device
test -c /dev/kvm
if [[ ! -r /dev/kvm || ! -w /dev/kvm ]]; then sudo setfacl -m "u:$(id -un):rw" /dev/kvm; fi
test -r /dev/kvm && test -w /dev/kvm
step=locked_toolchain
bash "$here/prepare_toolchain.sh" "$work/tools" >"$work/logs/toolchain" 2>&1
export HOME="$work/host-home" JAVA_HOME="$work/tools/jdk" ANDROID_HOME="$work/tools/sdk" ANDROID_SDK_ROOT="$work/tools/sdk"
export GRADLE_USER_HOME="$work/gradle" ANDROID_USER_HOME="$work/host-home/.android" ANDROID_NDK_HOME="$work/tools/sdk/ndk/27.3.13750724"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:/usr/bin:/bin:/usr/sbin:/sbin"
export LANG=C.UTF-8 LC_ALL=C.UTF-8 PYTHONDONTWRITEBYTECODE=1
mkdir -m 700 "$HOME" "$ANDROID_USER_HOME"
# Run each phase directly under errexit; the EXIT trap must see the exact failed
# stage and exit code, even if no APK or useful log was produced.
build_stage() {
  step="$1"
  shift
  (cd -- "$work/product" && "$@") >"$work/logs/$step" 2>&1
}
build_stage prepare_engine_inputs python3 engine-lab/tools/prepare_codex.py --abi x86_64
build_stage gradle_bootstrap ./gradlew --no-daemon --version
gradle=(./gradlew --no-daemon --max-workers=3 -PlabAbi=x86_64)
build_stage assemble_app "${gradle[@]}" :app:assembleDebug
build_stage assemble_android_test "${gradle[@]}" :app:assembleDebugAndroidTest
prod="$work/product/app/build/outputs/apk/debug/app-debug.apk"
test_apk="$work/product/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
step=check_app_apk
[[ -f "$prod" && ! -L "$prod" && -s "$prod" ]]
step=check_android_test_apk
[[ -f "$test_apk" && ! -L "$test_apk" && -s "$test_apk" ]]
step=verify_signed_apks
readonly bc=12d2d3dd82a9ec15e92ec7c7943ee64f6097c6dc12c07e984f1693b77565b9aa
mapfile -d '' -t deps < <(find "$GRADLE_USER_HOME/caches/modules-2/files-2.1/org.bouncycastle/bcprov-jdk18on/1.87" -type f -name bcprov-jdk18on-1.87.jar -print0)
test "${#deps[@]}" -eq 1
printf '%s  %s\n' "$bc" "${deps[0]}" | sha256sum --check --status
aapt="$ANDROID_SDK_ROOT/build-tools/36.0.0/aapt"
apksigner="$ANDROID_SDK_ROOT/build-tools/36.0.0/apksigner"
"$aapt" dump badging "$prod" > "$work/logs/prod.badging"
"$aapt" dump badging "$test_apk" > "$work/logs/test.badging"
grep -Fxq "native-code: 'x86_64'" "$work/logs/prod.badging"
grep -Fq "package: name='dev.aah' " "$work/logs/prod.badging"
grep -Fq "package: name='dev.aah.test' " "$work/logs/test.badging"
"$apksigner" verify --verbose --print-certs "$prod" >"$work/logs/product-signer"
"$apksigner" verify --verbose --print-certs "$test_apk" >"$work/logs/test-signer"
for signer in product test; do grep -Fxq 'Verified using v2 scheme (APK Signature Scheme v2): true' "$work/logs/$signer-signer"; done
prod_cert="$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' "$work/logs/product-signer")"
test_cert="$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' "$work/logs/test-signer")"
[[ "$prod_cert" =~ ^[0-9a-f]{64}$ && "$prod_cert" == "$test_cert" ]]
prod_hash="$(sha256sum "$prod" | cut -d ' ' -f1)"
test_hash="$(sha256sum "$test_apk" | cut -d ' ' -f1)"
step=isolated_host_namespace
sudo ip netns add "$ns"
ns_created=true
sudo ip -n "$ns" link set lo up
test "$(sudo ip -n "$ns" -o link show | wc -l)" -eq 1
test -z "$(sudo ip -n "$ns" -4 route show default)"
test -z "$(sudo ip -n "$ns" -6 route show default)"
step=device_acceptance
set +e
sudo ip netns exec "$ns" runuser -u "$(id -un)" -- env -i \
  PATH="$PATH" HOME="$work/guest-home" JAVA_HOME="$JAVA_HOME" \
  ANDROID_SDK_ROOT="$ANDROID_SDK_ROOT" ANDROID_HOME="$ANDROID_HOME" \
  ANDROID_USER_HOME="$work/guest-home/.android" ANDROID_AVD_HOME="$work/guest-home/.android/avd" \
  LANG=C.UTF-8 LC_ALL=C.UTF-8 PYTHONDONTWRITEBYTECODE=1 \
  bash "$here/device.sh" "$profile" "$work" "$prod" "$test_apk" "$prod_hash" "$test_hash" "$prod_cert" "$script" "$result" "$witness" "$tree" "$product_commit" \
  >"$work/logs/device" 2>&1
device_exit=$?
set -e
step=sealed_receipts
if (( device_exit != 0 )); then
  # A private failure marker can refine a failure but can never turn it into success.
  step="$(python3 - "$work/private/preparation-stage" <<'PY'
from pathlib import Path
import sys
p=Path(sys.argv[1])
stages=("guest_wake","guest_dismiss_keyguard","guest_disable_wifi","guest_disable_data",
        "guest_enable_airplane","guest_offline_before","guest_offline_after")
try:
    data=p.read_bytes() if not p.is_symlink() and p.is_file() and p.stat().st_size<=40 else b""
except OSError:
    data=b""
print(next((value for value in stages if data==value.encode("ascii")+b"\n"),"sealed_receipts"))
PY
)"
fi
python3 - "$work/private" "$safe" "$profile" "$result" "$device_exit" <<'PY'
import json,re,sys
from pathlib import Path
private,safe=map(Path,sys.argv[1:3]); profile,result,rc=sys.argv[3:]; rc=int(rc)
sha=lambda x:isinstance(x,str) and re.fullmatch(r"[0-9a-f]{64}",x) is not None
def bounded_obj(path):
    if not path.is_file() or path.is_symlink() or path.stat().st_size > 131072: return {}
    try: value=json.loads(path.read_text(encoding="utf-8"))
    except (OSError,UnicodeError,ValueError): return {}
    return value if isinstance(value,dict) else {}
def pick(obj, field, kind, choices=None):
    value=obj.get(field)
    return value if type(value) is kind and (choices is None or value in choices) else None
def codes(obj,field):
    value=obj.get(field)
    return value if type(value) is list and len(value)<=12 and all(type(i) is int and -30<=i<=30 for i in value) else []
def sub(obj,key):
    value=obj.get(key)
    return value if type(value) is dict else {}
def save(name,obj):
    payload=json.dumps(obj,ensure_ascii=True,sort_keys=True,indent=2)+"\n"
    assert len(payload)<8192
    (safe/name).write_text(payload,encoding="utf-8")
device=bounded_obj(private/"device.json")
has_device=bool(device) and all(device.get(k) is True for k in
 ("offline_before_and_after","kvm_actual_vm_or_vcpu_fd","android_booted_and_unlocked","host_guest_namespace_has_only_loopback"))
has_device=has_device and device.get("android_api")==30 and device.get("android_abi")=="x86_64"
has_device=has_device and all(sha(device.get(k)) for k in
  ("guest_fingerprint_sha256","host_guest_product_apk_sha256","host_guest_test_apk_sha256","both_apks_v2_and_same_debug_certificate_sha256"))
width=device.get("width_dp")
has_device=has_device and type(width) is int and (0<width<600 if profile=="native" else 820<=width<=1600)
if has_device:
    expected_pixels=[480,960] if profile=="native" else [900,720]
    expected_density=200 if profile=="native" else 160
    save("device.json",{
      "android_api":30,"android_abi":"x86_64","fixed_emulator":"37.3.10/build16970787","emulator_accel_flag":"on",
      "kvm_actual_vm_or_vcpu_fd":True,"android_booted_and_unlocked":True,
      "guest_fingerprint_sha256":device["guest_fingerprint_sha256"],"width_dp":width,
      "configured_pixels":expected_pixels,"configured_density":expected_density,
      "host_guest_product_apk_sha256":device["host_guest_product_apk_sha256"],
      "host_guest_test_apk_sha256":device["host_guest_test_apk_sha256"],
      "both_apks_v2_and_same_debug_certificate_sha256":device["both_apks_v2_and_same_debug_certificate_sha256"],
      "offline_before_and_after":True,"host_guest_namespace_has_only_loopback":True})
raw=bounded_obj(private/result)
if profile=="wide":
    expect_cls="dev.aah.StudioCoreLanguageDeviceTest"
    expect_method="permanentSidebarDoesNotLetAnOpenWorksPageRecreateTheActivity"
    clean={key:codes(raw,key) for key in ("case_codes","final_codes","ok_case_counts")}
    clean.update({key:pick(raw,key,bool) for key in ("matched_expected_case","nonempty_runner",
                  "direct_works_settings_ui_and_language_block_assertions","app_locale_asserted_zh_cn")})
    clean.update({"expected_class":expect_cls,"expected_method":expect_method,
       "runner_exit":pick(raw,"runner_exit",int), "skipped":pick(raw,"skipped",int),
       "guest_width_dp":pick(raw,"guest_width_dp",int),
       "runner_stdout_sha256":raw["runner_stdout_sha256"] if sha(raw.get("runner_stdout_sha256")) else None,
       "termination":pick(raw,"termination",str,("passed","android_failure_abort_or_anr","missing_exact_terminal","did_not_pass_gate","outer_infrastructure_watchdog"))})
    verified=(clean["case_codes"]==[1,0] and clean["final_codes"]==[-1] and clean["ok_case_counts"]==[1]
       and clean["runner_exit"]==clean["skipped"]==0 and clean["guest_width_dp"]==width
       and clean["matched_expected_case"] is True and clean["nonempty_runner"] is True
       and clean["direct_works_settings_ui_and_language_block_assertions"] is True and clean["app_locale_asserted_zh_cn"] is True
       and raw.get("expected_class")==expect_cls and raw.get("expected_method")==expect_method and sha(clean["runner_stdout_sha256"]))
elif profile=="native":
    i,j,ins = [sub(raw,key) for key in ("insets","junit","actual_install")]
    identifiers=("chooser_tap_opened_picker","cancel_preserves_w_p_marker_and_task","independent_s_temporary_read_write_no_persist",
      "nine_source_hashes_match","compose_cache_not_extracted","guest_exact_pair","native_created_empty_S")
    clean={key:pick(raw,key,bool) for key in identifiers}
    src=raw.get("sample_source_hashes")
    src_hashes_valid=type(src) is dict and len(src)==9 and all(sha(digest) for digest in src.values())
    if src_hashes_valid:
        from hashlib import sha256
        clean["nine_file_manifest_sha256"]=sha256(json.dumps(src,sort_keys=True,separators=(",",":")).encode()).hexdigest()
    for key in ("sample_apk_sha","sample_certificate_sha"):
        clean[key]=raw[key] if sha(raw.get(key)) else None
    expected_platform="d9eb9da824d9e247a352f570f01e1169e725b2954bca9e283a71786c59b59f9a"
    clean["platform_jar_sha256"]=pick(raw,"platform_jar_sha256",str,(expected_platform,))
    clean["platform_jar_proof"]=pick(raw,"platform_jar_proof",str,("PINNED_BY_SIGNED_APK_DESCRIPTOR",))
    clean["insets_case_codes"]=codes(i,"case_codes");clean["insets_final_codes"]=codes(i,"final_codes")
    clean["insets_skipped"]=pick(i,"skipped",int);clean["insets_tests_run"]=pick(i,"tests_run",int)
    clean["qemu_mainkeys"]=pick(raw,"qemu_mainkeys",str,("0","1"))
    clean["insets_started"]=pick(i,"started",bool)
    clean["insets_finished"]=pick(i,"finished",bool)
    clean["insets_passed_count"]=pick(i,"passed_count",int,(0,1))
    clean["insets_adb_exit"]=pick(i,"adb_exit",int,range(-127,256))
    clean["insets_artifact"]=pick(i,"artifact",str,("not_reached","read_failed","invalid_png","verified"))
    clean["insets_terminal"]=pick(raw,"instrumentation",str,("NOT_STARTED","ADB_NOT_COMPLETED","RUNNING",
        "ADB_TIMEOUT","RUNNER_FAILED","SCREENSHOT_PENDING","PASS_1_OF_1_ZERO_SKIPS"))
    clean["insets_output_sha256"]=i.get("output_sha256") if sha(i.get("output_sha256")) else None
    insets_identity=(i.get("class")=="dev.aah.StudioFirstRunInsetsDeviceTest" and
                     i.get("method")=="titleAndChooseActionAreInsideTheVisibleSystemSafeArea")
    if (insets_identity and clean["insets_case_codes"]==[1,-2] and clean["insets_final_codes"]==[-1]
        and clean["insets_started"] is True and clean["insets_finished"] is True and i.get("status")=="FAIL"):
        failure=sub(i,"failure")
        stage=pick(failure,"stage",str,"TOUCH LAUNCH WIDTH LABELS PROJECT_CLICK ENTRY_TAP TITLE_FIND ACTION_FIND WINDOW BARS TITLE_BOUNDS ACTION_BOUNDS OVERLAP CAPTURE CLOSE".split())
        kind=pick(failure,"kind",str,"ASSERT TIMEOUT SECURITY IO STATE ARGUMENT OTHER".split())
        dims=pick(failure,"dimensions",list)
        if stage and kind and dims and len(dims)==17 and all(type(x) is int and abs(x)<=16384 for x in dims):
            # widthDp; window, insets, heading, action in L,T,R,B pixels. Unobserved = 0.
            clean["insets_failure"]={"stage":stage,"kind":kind,"dimensions":dims}
    # The original reserved-safe-area assertion, actual bar visibility and
    # the subsequent chooser tap are independent observations.
    clean["current_bars"]="not_observed"
    if insets_identity and clean["insets_started"] is True and clean["insets_finished"] is True and clean["insets_final_codes"]==[-1]:
        measure=sub(i,"measured_bars")
        focus=pick(measure,"focus",str,("HOST","OVERLAY","NONE"))
        def frame(name):
            raw_frame=sub(measure,name)
            obj={k:pick(raw_frame,k,bool) for k in ("status_visible","navigation_visible")}
            for k in ("status_top_px","navigation_bottom_px","status_reserved_top_px","navigation_reserved_bottom_px"):
                obj[k]=pick(raw_frame,k,int,range(16385))
            return obj if None not in obj.values() else None
        host,active=frame("host_metrics"),frame("focused_window")
        if host and focus and ((focus=="NONE" and measure.get("focused_window") is None) or (focus!="NONE" and active)):
            clean["measured_bars"]={"focus":focus,"host_metrics":host,"focused_window":active}
            clean["current_bars"]=("focused_window_unavailable" if not active else "both_visible_with_insets"
                if active["status_visible"] and active["navigation_visible"] and active["status_top_px"]>0
                and active["navigation_bottom_px"]>0 else "hidden_or_not_overlapping")
    clean["junit_tests_run"]=pick(j,"tests_run",int);clean["junit_failures"]=pick(j,"failures",int)
    clean["junit_skipped"]=pick(j,"skipped",int);clean["isolated_android_process"]=pick(j,"isolated_android_process",bool)
    clean["real_counts"]=codes(raw,"real_counts")
    clean["real_system_confirmation"]=pick(ins,"real_system_confirmation",bool)
    clean["installed_apk_sha"]=ins["installed_apk_sha"] if sha(ins.get("installed_apk_sha")) else None
    clean["force_stop_and_expected_grants"]=raw.get("force_stop")=="PASS_PID_GONE_PARENT_GONE_W_P_CHILD_RETAINED"
    # Allowlisted diagnostics only. No raw window text, URI, XML, screenshots or exception detail.
    picker=sub(raw,"picker_steps")
    clean["picker_steps"]={}
    for scope in ("W","P","S","CHILD"):
        row=sub(picker,scope)
        stage=pick(row,"stage",str,("await_picker","storage_root","find_child","enter_child","tree_action","tap_use",
                                   "await_consent","consent_image","tap_allow","await_return","verify_workspace","returned"))
        window=pick(row,"window",str,("not_observed","documents_ui","aah","mixed","other"))
        fault=pick(row,"fault",str,("not_observed","no_accessibility_frame","malformed_accessibility_frame","adb_timeout",
                                    "state_timeout","ambiguous_controls","other_error"))
        if not (stage and window and fault):
            continue
        selected={"stage":stage,"window":window,"fault":fault}
        for key in ("directory","drawer","folder","picker_opened","primary_root_opened","target_directory_confirmed",
                    "use_tapped","consent_bound","allow_tapped","returned_to_aah","workspace_pref_matches","persisted_read_write"):
            value=pick(row,key,bool)
            if value is not None:selected[key]=value
        action=pick(row,"use_folder",str,("absent","ambiguous","disabled","ready"))
        consent=pick(row,"consent",str,("absent","ambiguous","unrecognized_dialog","unexpected_identity","disabled","ready"))
        if action is not None:selected["use_folder"]=action
        if consent is not None:selected["consent"]=consent
        clean["picker_steps"][scope]=selected
    clean["progress"]=pick(raw,"last_phase",str,("preflight","exact-installed","real-insets-instrumentation",
      "synthetic-project-seed",
      "enter-projects","allow-original-workspace","verify-workspace-callback","open-original-project-picker","allow-original-project",
      "verify-original-project","return-to-projects","cancel-and-verify-picker",
      "verify-temporary-grant","wait-for-sample","verify-sample-archive",
      "open-counter","verify-force-stop","real-W-P-ready","native-S-selection","actual-native-create-S","native-S-allowed",
      "native-build-ready","complete","real-JUnit-and-archive-verified","normal-Android-package-confirmation",
      "real-counter-0-1-2","explicit-child-SAF-and-force-stop"))
    traces=clean["picker_steps"]
    picker_milestones=("picker_opened","primary_root_opened","target_directory_confirmed","use_tapped","consent_bound",
                       "allow_tapped","returned_to_aah")
    verified=(all(all(traces.get(s,{}).get(k) is True for k in picker_milestones)
                  and traces[s]["window"]=="aah" and traces[s]["stage"]=="returned" and traces[s]["fault"]=="not_observed"
                  for s in ("W","P","S","CHILD"))
      and traces.get("W",{}).get("persisted_read_write") is True
      and traces.get("W",{}).get("workspace_pref_matches") is True
      and all(clean[key] is True for key in identifiers) and src_hashes_valid and
      clean["platform_jar_sha256"]==expected_platform and clean["platform_jar_proof"]=="PINNED_BY_SIGNED_APK_DESCRIPTOR" and
      clean["insets_case_codes"]==[1,0] and clean["insets_final_codes"]==[-1] and
      clean["insets_skipped"]==0 and clean["insets_tests_run"]==1 and
      clean["insets_started"] is True and clean["insets_finished"] is True and
      clean["insets_passed_count"]==1 and clean["insets_adb_exit"]==0 and
      clean["insets_artifact"]=="verified" and clean["insets_terminal"]=="PASS_1_OF_1_ZERO_SKIPS" and
      insets_identity and i.get("status")=="PASS" and sha(clean["insets_output_sha256"]) and
      clean["junit_tests_run"]==2 and clean["junit_failures"]==clean["junit_skipped"]==0 and
      clean["isolated_android_process"] is True and clean["real_counts"]==[0,1,2] and clean["real_system_confirmation"] is True and
      clean["force_stop_and_expected_grants"] is True and sha(clean["sample_certificate_sha"]) and
      sha(clean["sample_apk_sha"]) and clean["sample_apk_sha"]==clean["installed_apk_sha"])
else: raise SystemExit("unknown evidence profile")
passed=bool(verified and has_device and raw.get("status")=="PASS" and rc==0)
if raw: save(result,{"status":"PASS" if passed else "BLOCKED",**clean})
if not passed: raise SystemExit(rc or 1)
PY
step=passed
