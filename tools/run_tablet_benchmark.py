"""Run the paired Android tests in the foreground. Cloud requests require --source deepseek."""

import argparse
import base64
import hashlib
import json
import re
import subprocess
import threading
from pathlib import Path

from compare_engines import CASES, read_log, validate


def battery(shell):
    status = shell("dumpsys battery")
    fields = {}
    for label in ("USB powered", "status", "temperature", "level", "Charge counter"):
        match = re.search(r"^\s*" + label + r":\s*([\w-]+)", status, re.MULTILINE)
        if match:
            fields[label] = match[1]
    return fields


def sample(shell, uid, output, done, failures):
    # Limit measurements to the target app's UID. RSS includes shared pages in every process.
    command = f"cat /proc/uptime; ps -A -o UID,RSS | grep '^ *{uid} '; cat /proc/uptime"
    try:
        with output.open("x", encoding="utf-8") as stream:
            number = 0
            while not done.is_set():
                lines = shell(command).splitlines()
                begin, end = (int(float(lines[i].split()[0]) * 1000) for i in (0, -1))
                sizes = [int(line.split()[1]) for line in lines[1:-1] if line.split()[0] == uid]
                record = dict(beginMs=begin, endMs=end, processes=len(sizes), summedRssKiB=sum(sizes))
                if number % 12 == 0:
                    record["battery"] = battery(shell)
                print(json.dumps(record), file=stream, flush=True)
                number += 1
                done.wait(0.65)
    except Exception as exc:
        failures.append(exc)


def counter_source():
    root = Path(__file__).resolve().parents[1] / "samples/compose-counter/app/src"
    names = ["main/kotlin/dev/aah/sample/counter/MainActivity.kt",
             "main/kotlin/dev/aah/sample/counter/Counter.kt",
             "test/kotlin/dev/aah/sample/counter/CounterTest.kt", "main/res/values/strings.xml"]
    parts = [(root / name).read_text(encoding="utf-8") for name in names]
    if hashlib.sha256("\0".join(parts).encode()).hexdigest() != (
            "ba8e044f5306704891ef877f1303909d9cd33fed8dbb53e1a04f770bb8c4d5e4"):
        raise ValueError("Unexpected local sample contents. Use the pinned compose-counter revision.")
    return base64.b64encode(json.dumps(parts).encode()).decode("ascii")


def capture_instrumentation(cmd, consume, timeout):
    """Own the local adb client until both its stream and the process have finished."""
    with subprocess.Popen(cmd, stdout=subprocess.PIPE, encoding="utf-8", errors="replace") as process:
        expired = threading.Event()

        def deadline():
            if process.poll() is None:
                expired.set()
                process.kill()

        timer = threading.Timer(timeout, deadline)
        timer.start()
        try:
            for line in process.stdout:
                consume(line)
            # EOF does not mean the process is dead. Keep the deadline armed here too.
            code = process.wait()
        except BaseException:
            # Popen.__exit__ waits for the child; kill before unwinding a failed parser/launcher.
            if process.poll() is None:
                process.kill()
            raise
        finally:
            timer.cancel()
            timer.join()
        if expired.is_set():
            raise RuntimeError("instrumentation client timed out; partial measurements retained. "
                               "Check the device before starting another run.")
        return code


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--source", required=True, choices=("preflight", "fixture", "deepseek", "seed"))
    parser.add_argument("--project", choices=("history", "receipt", "ledger", "budget", "recovery"))
    parser.add_argument("--engine", choices=("CODEX", "KOTLIN"))
    parser.add_argument("--parent", help="Same engine snapshot to recheck, repair or upgrade to the budget version")
    parser.add_argument("--standard-project-budget", action="store_true",
                        help="Use the app's project request limit instead of the 12-request test cap")
    parser.add_argument("--cases", default="read,java,kotlin")
    parser.add_argument("--pairs", type=int, default=4, choices=range(1, 11))
    parser.add_argument("--allow-project-fixture", action="store_true")
    parser.add_argument("--timeout-seconds", type=int, default=4 * 60 * 60,
                        help="host instrumentation deadline, in seconds (default: 4 h)")
    args = parser.parse_args()
    if args.timeout_seconds <= 0:
        parser.error("--timeout-seconds must be positive")
    label = r"lab14-[a-z0-9-]{1,48}"
    if args.standard_project_budget and (args.source != "deepseek" or args.project in (None, "recovery")):
        parser.error("--standard-project-budget requires a live project scenario")
    if args.project:
        if not args.engine or not args.allow_project_fixture or args.source not in ("seed", "deepseek"):
            parser.error("use --engine, --allow-project-fixture and --source seed or deepseek")
        if not re.fullmatch(label, args.output.stem):
            parser.error("project log name must match " + label + ".txt")
        if args.parent and (args.project not in ("budget", "ledger", "history") or not re.fullmatch(label, args.parent)):
            parser.error("a parent must refer to a saved ledger, budget or history run")
        if args.project == "budget" and not re.fullmatch(label, args.parent or ""):
            parser.error("provide the original ledger's --parent label")
        if args.project == "recovery" and args.source != "deepseek":
            parser.error("recovery uses real requests with injected gateway failures")
    elif args.source == "seed" or args.engine or args.parent:
        parser.error("these options require --project")
    cases = args.cases.split(",")
    if len(set(cases)) != len(cases) or set(cases) - set(CASES):
        parser.error("provide distinct scenarios from " + ",".join(CASES))
    project_cases = {"apk", "rebuild"}.intersection(cases)
    if args.source != "preflight" and not args.project and project_cases and not args.allow_project_fixture:
        parser.error("an authorized test directory and --allow-project-fixture are required for " +
                     ", ".join(sorted(project_cases)))

    adb = ["adb", "-s", args.serial, "shell"]

    def shell(command):
        return subprocess.check_output(adb + [command], text=True, encoding="utf-8", timeout=15)

    uid = re.search(r"^package:dev\.aah uid:(\d+)$", shell("pm list packages -U dev.aah"), re.MULTILINE)
    if uid is None:
        parser.error("AAH not installed on the selected device")
    output = args.output
    samples = output.with_suffix(".resources.jsonl")
    if output.exists() or samples.exists():
        parser.error("choose a new output name to preserve earlier measurements")
    output.parent.mkdir(parents=True, exist_ok=True)
    preflight = args.source == "preflight"
    options = ["-e", "aahForeground", "true", "-e", "class"]
    if preflight:
        options += ["dev.aah.TabletPreflightTest", "-e", "aahPreflight", "true"]
    elif args.project:
        if args.project == "recovery":
            options += ["dev.aah.LiveProjectRecoveryTest", "-e", "aahLiveProjectRecovery", "true"]
        else:
            options += ["dev.aah.TabletProjectDeviceTest", "-e", "aahProject", args.project,
                        "-e", "aahTag", output.stem]
            if args.project == "history":
                options += ["-e", "aahCounterSource", counter_source()]
            if args.standard_project_budget:
                options += ["-e", "aahProjectBudget", "standard"]
            if args.parent:
                options += ["-e", "aahParent", args.parent]
            options += ["-e", "aahDryRun" if args.source == "seed" else "aahLiveProject", "true"]
        options += ["-e", "aahEngine", args.engine, "-e", "aahRequireFlash", "true"]
    else:
        source = "configured" if args.source == "deepseek" else "fixture"
        options += ["dev.aah.DualEngineDeviceTest", "-e", "aahBench", source,
                    "-e", "aahPairs", str(args.pairs), "-e", "aahCases", args.cases,
                    "-e", "aahWarmup", "true"]
        if source == "configured":
            options += ["-e", "aahRequireFlash", "true"]
        if project_cases:
            options += ["-e", "projectRecovery", "true"]
    cmd = adb + ["am", "instrument", "-w", "-r", *options,
                 "dev.aah.test/androidx.test.runner.AndroidJUnitRunner"]
    done = threading.Event()
    failures = []
    observer = threading.Thread(target=sample, args=(shell, uid[1], samples, done, failures))
    resumed = False
    with output.open("x", encoding="utf-8", newline="\n") as log:
        def consume(line):
            nonlocal resumed
            print(line.rstrip("\r\n"), file=log, flush=True)
            if line.strip() == "INSTRUMENTATION_STATUS: aahScreen=opening":
                shell("am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER "
                      "-n dev.aah/.MainActivity")
            if line.strip() == "INSTRUMENTATION_STATUS: aahScreen=resumed":
                resumed = True
            if line.startswith("INSTRUMENTATION_STATUS: aahStep="):
                step = json.loads(line.split("=", 1)[1])
                print(step["ms"], step["tool"], step.get("file", ""), step["ok"], flush=True)
            if line.startswith("INSTRUMENTATION_STATUS: aahResult="):
                row = json.loads(line.split("=", 1)[1])
                print(row["pair"], row["scenario"], row["engine"], row["passed"],
                      row["wallMs"], row["tokens"], flush=True)

        observer.start()
        try:
            exit_code = capture_instrumentation(cmd, consume, args.timeout_seconds)
        finally:
            done.set()
            observer.join()
    if failures:
        raise RuntimeError("resource sampling incomplete") from failures[0]
    if not resumed or exit_code:
        raise RuntimeError("incomplete foreground test, see the instrumentation log")
    if preflight:
        text = output.read_text(encoding="utf-8")
        config = re.search(r"^INSTRUMENTATION_STATUS: aahPreflight=(.+)$", text, re.MULTILINE)
        if config is None or "OK (1 test)" not in text or "INSTRUMENTATION_CODE: -1" not in text:
            raise RuntimeError("incomplete configuration check")
        print(config[1])
        return
    if args.project:
        text = output.read_text(encoding="utf-8")
        key = "aahRecovery" if args.project == "recovery" else (
            "aahSeed" if args.source == "seed" and "INSTRUMENTATION_STATUS: aahProjectResult=" not in text else "aahProjectResult")
        found = re.findall(r"^INSTRUMENTATION_STATUS: " + key + r"=(.+)$", text, re.MULTILINE)
        if len(found) != 1 or "INSTRUMENTATION_CODE: -1" not in text:
            raise RuntimeError("incomplete project acceptance, preserve the test log")
        record = json.loads(found[0])
        print({k: v for k, v in record.items() if k not in ("events", "http", "resources", "diagnostic")})
        if record["engine"] != args.engine or record.get("passed") is False or "OK (1 test)" not in text:
            raise RuntimeError("project acceptance failed, see the retained measurements")
        return
    rows, clean = read_log(output)
    validate(rows, cases, args.pairs, True)
    if not clean or any(not row["passed"] or row["source"] != source for row in rows):
        raise RuntimeError("failed or mismatched measurements, see the instrumentation log")


if __name__ == "__main__":
    main()
