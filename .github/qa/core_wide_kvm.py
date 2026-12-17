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

def classify(stdout, process_code, stderr=""):
    """Require the exact class/method in both raw status bundles and a final success stream."""
    codes, final, oks, cases = [], [], [], []
    fields = {"class": [], "test": []}
    phase = "status"
    status_pending = False
    terminal_stream = False
    stream_count = 0
    final_ok = []
    malformed = False
    for line in stdout.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS:"):
            malformed |= phase != "status"
            status_pending = True
            field = re.fullmatch(r"INSTRUMENTATION_STATUS: *(class|test)=(\S+) *", line)
            if field:
                fields[field[1]].append(field[2])
            elif re.match(r"INSTRUMENTATION_STATUS: *(class|test)=", line):
                malformed = True
        elif line.startswith("INSTRUMENTATION_STATUS_CODE:"):
            code = re.fullmatch(r"INSTRUMENTATION_STATUS_CODE: *(0|-?[1-9][0-9]{0,2}) *", line)
            malformed |= phase != "status" or code is None
            if code:
                codes.append(int(code[1]))
                cases.append(fields["class"] == [CLASS] and fields["test"] == [METHOD])
            fields = {"class": [], "test": []}
            status_pending = False
        elif line.startswith("INSTRUMENTATION_RESULT:"):
            malformed |= phase == "finished" or status_pending
            phase = "result"
            terminal_stream = bool(re.match(r"INSTRUMENTATION_RESULT: *stream=", line))
            if terminal_stream:
                stream_count += 1
        elif line.startswith("INSTRUMENTATION_CODE:"):
            code = re.fullmatch(r"INSTRUMENTATION_CODE: *(0|-?[1-9][0-9]{0,2}) *", line)
            malformed |= phase != "result" or code is None
            phase = "finished"
            if code:
                final.append(int(code[1]))
        else:
            ok = re.fullmatch(r"\s*OK \(([0-9]{1,3}) tests?\)\s*", line, re.I)
            if ok:
                oks.append(int(ok[1]))
                if phase == "result" and terminal_stream and line.strip() == "OK (1 test)":
                    final_ok.append(int(ok[1]))
    skipped = sum(code in (-3, -4) for code in codes)
    # stderr can veto a run, but cannot supply its positive proof.
    transcript = stdout + "\n" + stderr
    bad = bool(re.search(r"INSTRUMENTATION_(?:FAILED|ABORTED)|FAILURES!!!|onError: commandError=|"
                         r"INSTRUMENTATION_(?:RESULT|STATUS): *(?:stack|Error|shortMsg|longMsg)=|"
                         r"(?m:^\s*FAILED(?:\s*$|[:!]))|AssumptionViolatedException|"
                         r"keyDispatchingTimedOut|Input dispatching timed out", transcript, re.I))
    named = cases == [True, True]
    terminal = not malformed and phase == "finished" and final == [-1] and stream_count == 1 and final_ok == [1]
    passed = process_code == 0 and codes == [1, 0] and oks == [1] and named and terminal and not skipped and not bad
    return {
        "status": "PASS" if passed else "BLOCKED",
        "runner_exit": process_code, "case_codes": codes[:12], "final_codes": final[:8],
        "matched_expected_case": named, "ok_case_counts": oks[:8], "skipped": skipped,
        "nonempty_runner": bool(stdout.strip()),
        "termination": ("passed" if passed else "android_failure_abort_or_anr"
                        if bad or final == [0] or any(code in (-1, -2) for code in codes)
                        else "missing_exact_terminal" if not terminal or not named else "did_not_pass_gate"),
        "runner_stdout_sha256": hashlib.sha256(transcript.encode("utf-8")).hexdigest(),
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
        receipt=classify(instr.stdout,instr.returncode,instr.stderr)
    except subprocess.TimeoutExpired as exc:
        stdout=(exc.stdout or b"").decode("utf-8","replace") if isinstance(exc.stdout,bytes) else (exc.stdout or "")
        stderr=(exc.stderr or b"").decode("utf-8","replace") if isinstance(exc.stderr,bytes) else (exc.stderr or "")
        receipt=classify(stdout,124,stderr)
        stdout+="\n"+stderr
        receipt["termination"]="outer_infrastructure_watchdog"
    (out/"core-wide-private.instrumentation").write_text(stdout,encoding="utf-8")
    receipt.update({"expected_class":CLASS,"expected_method":METHOD,"guest_width_dp":int(width[1]),
                    "direct_works_settings_ui_and_language_block_assertions":receipt["status"]=="PASS",
                    "app_locale_asserted_zh_cn":receipt["status"]=="PASS"})
    (out/"core-wide.json").write_text(json.dumps(receipt,indent=2)+"\n",encoding="utf-8")
    return 0 if receipt["status"]=="PASS" else 1

if __name__ == "__main__":
    raise SystemExit(main())
