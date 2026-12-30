"""Run the paired Android tests in the foreground. Cloud requests require --source deepseek."""

import argparse
import asyncio
import base64
import codecs
import hashlib
import io
import json
import re
import subprocess
import threading
import time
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


class _ClientDeadline(TimeoutError):
    pass


def instrumentation_timeout():
    return RuntimeError("instrumentation client timed out; partial measurements retained. "
                        "Check the device before starting another run.")


class _ClientOutput(asyncio.SubprocessProtocol):
    def __init__(self, consume, loop, errors):
        self.consume = consume
        self.result = loop.create_future()
        self.closed = asyncio.Event()
        # Match text-mode Popen, including split UTF-8 and CRLF across reads.
        self.decoder = io.IncrementalNewlineDecoder(codecs.getincrementaldecoder("utf-8")(errors), True)
        self.fragment = []

    def _feed(self, data, final):
        if self.result.done():
            return
        try:
            parts = self.decoder.decode(data, final).split("\n")
            self.fragment.append(parts[0])
            for tail in parts[1:]:
                self.consume("".join(self.fragment) + "\n")
                self.fragment = [tail]
            if final:
                tail = "".join(self.fragment)
                if tail:
                    self.consume(tail)
                self.fragment.clear()
        except Exception as exc:
            # Callback errors belong to the command, not the event loop's exception logger.
            self.result.set_exception(exc)

    def partial_text(self):
        # Called only while shutting down: retain already-read bytes, without parsing a torn frame.
        return "".join(self.fragment) + self.decoder.decode(b"", final=True)

    def pipe_data_received(self, fd, data):
        self._feed(data, final=False)

    def pipe_connection_lost(self, fd, exc):
        if exc is not None and not self.result.done():
            self.result.set_exception(exc)
        else:
            self._feed(b"", final=True)

    def connection_lost(self, exc):
        # asyncio calls this only after both child exit and pipe closure, in either order.
        if not self.result.done():
            if exc is None:
                self.result.set_result(None)
            else:
                self.result.set_exception(exc)
        self.closed.set()


async def _capture_client(cmd, consume, timeout, errors="replace", save_partial=None):
    loop = asyncio.get_running_loop()
    deadline = loop.time() + timeout
    protocol = _ClientOutput(consume, loop, errors)
    transport, _ = await loop.subprocess_exec(lambda: protocol, *cmd, stdin=None,
                                             stdout=subprocess.PIPE, stderr=None)
    try:
        finished, _ = await asyncio.wait((protocol.result,), timeout=max(0, deadline - loop.time()))
        if finished:
            protocol.result.result()  # Preserve a parser or launcher error.
        if not finished or loop.time() >= deadline:
            if not finished and save_partial is not None:
                save_partial(protocol.partial_text())
            raise _ClientDeadline()
        return transport.get_returncode()
    finally:
        # Do not wait for a descendant to release inherited stdout. Close our read handle and
        # terminate only the direct client (if still running); never signal its process group.
        protocol.result.cancel()
        transport.close()
        await protocol.closed.wait()


def read_shell(cmd, timeout):
    lines = []
    try:
        code = asyncio.run(_capture_client(cmd, lines.append, timeout, errors="strict"))
    except _ClientDeadline as exc:
        raise subprocess.TimeoutExpired(cmd, timeout) from exc
    if code:
        raise subprocess.CalledProcessError(code, cmd)
    return "".join(lines)


def capture_instrumentation(cmd, consume, timeout, *, save_partial=None):
    try:
        return asyncio.run(_capture_client(cmd, consume, timeout, save_partial=save_partial))
    except _ClientDeadline as exc:
        raise instrumentation_timeout() from exc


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

    deadline = None  # The initial device check precedes the instrumentation run.

    def shell_timeout():
        if deadline is None:
            return 15
        left = deadline - time.monotonic()
        if left <= 0:
            raise instrumentation_timeout()
        return min(15, left)

    def shell(command):
        return read_shell(adb + [command], shell_timeout())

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
                # This callback runs in the stream event loop. The launcher output is unused;
                # don't open another pipe or let a stalled launcher override the run deadline.
                launch = adb + ["am start -W -a android.intent.action.MAIN "
                                "-c android.intent.category.LAUNCHER -n dev.aah/.MainActivity"]
                try:
                    subprocess.run(launch, check=True, stdout=subprocess.DEVNULL, timeout=shell_timeout())
                except subprocess.TimeoutExpired as exc:
                    if time.monotonic() >= deadline:
                        raise instrumentation_timeout() from exc
                    raise
            if line.strip() == "INSTRUMENTATION_STATUS: aahScreen=resumed":
                resumed = True
            if line.startswith("INSTRUMENTATION_STATUS: aahStep="):
                step = json.loads(line.split("=", 1)[1])
                print(step["ms"], step["tool"], step.get("file", ""), step["ok"], flush=True)
            if line.startswith("INSTRUMENTATION_STATUS: aahResult="):
                row = json.loads(line.split("=", 1)[1])
                print(row["pair"], row["scenario"], row["engine"], row["passed"],
                      row["wallMs"], row["tokens"], flush=True)

        deadline = time.monotonic() + args.timeout_seconds
        observer.start()
        try:
            exit_code = capture_instrumentation(cmd, consume, max(0, deadline - time.monotonic()),
                                                save_partial=log.write)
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
