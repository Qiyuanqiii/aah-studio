#!/usr/bin/env python3
"""Drive only the unchanged wide-layout case and emit a bounded synthetic receipt."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import time

CLASS = "dev.aah.StudioCoreLanguageDeviceTest"
METHOD = "permanentSidebarDoesNotLetAnOpenWorksPageRecreateTheActivity"
COMPONENT = "dev.aah.test/androidx.test.runner.AndroidJUnitRunner"
RUNNER = f"instrumentation:{COMPONENT} (target=dev.aah)"

def classify(stdout, process_code):
    codes = [int(i) for i in re.findall(r"^INSTRUMENTATION_STATUS_CODE: *(-?\d+)\s*$", stdout, re.M)]
    final = [int(i) for i in re.findall(r"^INSTRUMENTATION_CODE: *(-?\d+)\s*$", stdout, re.M)]
    tests = re.findall(r"^INSTRUMENTATION_STATUS: test=(\S+)\s*$", stdout, re.M)
    classes = re.findall(r"^INSTRUMENTATION_STATUS: class=(\S+)\s*$", stdout, re.M)
    oks = [int(i) for i in re.findall(r"^\s*OK \((\d+) tests?\)\s*$", stdout, re.M)]
    skipped = sum(code in (-3, -4) for code in codes)
    bad = bool(re.search(r"INSTRUMENTATION_FAILED|FAILURES!!!|AssumptionViolatedException|keyDispatchingTimedOut|Input dispatching timed out", stdout, re.I))
    named = bool(tests) and set(tests) == {METHOD} and bool(classes) and set(classes) == {CLASS}
    passed = bool(stdout.strip()) and process_code == 0 and codes == [1, 0] and final == [-1] and oks == [1] and named and not skipped and not bad
    return {
        "status": "PASS" if passed else "BLOCKED",
        "runner_exit": process_code, "case_codes": codes[:12], "final_codes": final[:8],
        "matched_expected_case": named, "ok_case_counts": oks[:8], "skipped": skipped,
        "nonempty_runner": bool(stdout.strip()),
        "termination": ("passed" if passed else "android_failure_abort_or_anr" if bad or final == [0]
                        else "missing_exact_terminal" if not final or not named else "did_not_pass_gate"),
        "runner_stdout_sha256": hashlib.sha256(stdout.encode("utf-8")).hexdigest(),
    }

def main():
    parser=argparse.ArgumentParser()
    for arg in ("serial","avd-name","sdk","out","product","android-test"):
        parser.add_argument("--"+arg,required=True)
    args=parser.parse_args()
    out=Path(args.out)
    adb=Path(args.sdk)/"platform-tools"/"adb"
    if args.serial!="emulator-5554" or args.avd_name!="AAH-QA-30":
        raise SystemExit("Unexpected QA AVD identity")
    if not Path(args.product).is_file() or not Path(args.android_test).is_file():
        raise SystemExit("Missing verified exact-product/test APK inputs")
    def call(*command,timeout=20):
        return subprocess.run([str(adb),"-s",args.serial,*command],capture_output=True,text=True,encoding="utf-8",errors="replace",timeout=timeout)
    initial=call("shell","am","get-config")
    width = re.search(r"^config: .*?-w(\d+)dp(?:-|$)",initial.stdout,re.M)
    registered=call("shell","pm","list","instrumentation")
    if initial.returncode or not width or int(width[1])<820 or registered.returncode or RUNNER not in registered.stdout.splitlines():
        raise SystemExit("Not the real wide Android configuration/runner; not running instrumentation")
    # Allow the clean, already-wide Android display/task organizer to settle before starting the app.
    time.sleep(8)
    try:
        instr=call("shell","am","instrument","-w","-r","-e","studioCoreLocale","true",
                   "-e","class",CLASS+"#"+METHOD,COMPONENT,timeout=360)
        stdout=instr.stdout+"\n"+instr.stderr
        receipt=classify(stdout,instr.returncode)
    except subprocess.TimeoutExpired as exc:
        stdout=(exc.stdout or b"").decode("utf-8","replace") if isinstance(exc.stdout,bytes) else (exc.stdout or "")
        receipt=classify(stdout,124)
        receipt["termination"]="outer_infrastructure_watchdog"
    (out/"core-wide-private.instrumentation").write_text(stdout,encoding="utf-8")
    receipt.update({"expected_class":CLASS,"expected_method":METHOD,"guest_width_dp":int(width[1]),
                    "direct_works_settings_ui_and_language_block_assertions":receipt["status"]=="PASS",
                    "app_locale_asserted_zh_cn":receipt["status"]=="PASS"})
    (out/"core-wide.json").write_text(json.dumps(receipt,indent=2)+"\n",encoding="utf-8")
    return 0 if receipt["status"]=="PASS" else 1

if __name__ == "__main__":
    raise SystemExit(main())
