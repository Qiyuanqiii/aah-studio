"""Check complete, interleaved TabletProjectDeviceTest archives offline and print JSON.

Exit 0 for all passes, 1 for verified task failures, 2 for invalid or missing evidence.
The device checks signing certificates. Here we bind the APK bytes to its receipt.
"""

import argparse
import hashlib
import json
import re
import textwrap
import zipfile
from pathlib import Path

if __package__:
    from .collect_tablet_project import source_hash
else:
    from collect_tablet_project import source_hash


SCENARIOS = Path(__file__).resolve().parents[1] / "app/src/androidTest/java/dev/aah/TabletScenarios.kt"
ENGINES = ("KOTLIN", "CODEX")
# Original lab14-{case}-{engine} inputs, expected tests and editable Kotlin files.
CASES = {
    "receipt": ("a597893b4be9610feac11a225b82af9cbc4afcbbbd7c723a446073714e1a2780",
                4, {"MainActivity.kt", "Receipt.kt", "Pricing.kt"}),
    "ledger": ("8cf53a9104675d57578c7ebdc578f6d117179bcb4dfcfd1f16a8e2a6fc8c0c32",
               5, {"MainActivity.kt", "Ledger.kt", "Storage.kt"}),
    "history": ("8cdeb1d85ad057769b01b94dff01983a280e4b892602114f2243ea11685381f4",
                4, {"MainActivity.kt", "Counter.kt", "History.kt"}),
}
EDITS = {"write_file", "replace_in_file"}
READS = {"read_file", "read_project_lines"}


def check(condition, message):
    if not condition:
        raise ValueError(message)


def prompts(path):
    # The three original prompts are literal Kotlin raw strings with trimIndent().
    pattern = r'TabletScenario\(\s*"(\w+)",\s*"[^"]*",\s*"""(.*?)"""\.trimIndent\(\)'
    matches = re.findall(pattern, path.read_text(encoding="utf-8-sig"), re.S)
    check(sorted(case for case, _ in matches) == sorted(CASES), "expected three original scenario prompts")
    return {case: textwrap.dedent(raw).removeprefix("\n").removesuffix("\n") for case, raw in matches}


def input_hash(prompt, files):
    # TabletScenarios.initialHash uses an Android JSONArray with the prompt in slot 0.
    items = [prompt, *(v for k in sorted(files) for v in (k, files[k]))]
    raw = json.dumps(items, ensure_ascii=False, separators=(",", ":")).replace("/", r"\/")
    return hashlib.sha256(raw.encode()).hexdigest()


def sources(folder):
    check(folder.is_dir(), f"missing {folder.name}/")
    return {p.relative_to(folder).as_posix(): p.read_bytes().decode("utf-8")
            for p in folder.rglob("*") if p.is_file()}


def instrumentation(path, row):
    lines = path.read_text(encoding="utf-8-sig").splitlines()

    def records(key):
        prefix = "INSTRUMENTATION_STATUS: " + key + "="
        return [json.loads(line[len(prefix):]) for line in lines if line.startswith(prefix)]

    check(records("aahProjectResult") == [row], "run.txt result differs from receipt")
    check(records("aahStep") == row["events"], "run.txt steps differ from receipt")
    passed = row["passed"]
    check(lines.count("INSTRUMENTATION_CODE: -1") == 1 and
          lines.count("INSTRUMENTATION_STATUS_CODE: 0") == int(passed) and
          lines.count("INSTRUMENTATION_STATUS_CODE: -2") == int(not passed) and
          lines.count("OK (1 test)") == int(passed) and
          lines.count("FAILURES!!!") == int(not passed), "incomplete or inconsistent JUnit outcome")


def check_events(row, case, before, changed):
    editable = CASES[case][2]
    readable = {p.split("/")[-1] for p in before} | editable
    writes = set()
    last_build = False
    builds = elapsed = 0
    events = row["events"]
    for event in events:
        name, ok, ms = event["tool"], event["ok"], event["ms"]
        check(type(ms) is int and elapsed <= ms <= row["wallMs"] and type(ok) is bool, "invalid tool event")
        elapsed = ms
        if name in EDITS:
            check(event["file"] in editable, "edit outside scenario")
            writes.add(event["file"])
            last_build = False  # Even a failed edit invalidates the preceding build.
        elif name == "build_apk":
            builds += 1
            last_build = ok
        elif name in READS:
            check(event["file"] in readable, "read outside scenario")
        else:
            check(name == "list_files", "unexpected tool")
    check(all(p.split("/")[-1] in writes for p in changed), "change without an edit event")
    check(row["builds"] == builds <= 5 and row["lastBuildPassed"] is last_build, "build evidence mismatch")
    first = events[0]["tool"] if events else None
    check(row.get("firstAction") == first, "firstAction differs from events")
    observed = case != "receipt" or first == "build_apk" and not events[0]["ok"]
    check(row["observedInitialFailure"] is observed, "initial failure evidence mismatch")


def check_artifacts(folder, row, case, prompt):
    baseline, tests, editable = CASES[case]
    before, after = sources(folder / "initial"), sources(folder / "source")
    check(input_hash(prompt, before) == row["inputSha256"] == baseline, "input differs from baseline")
    check(source_hash(after) == row["finalSha256"], "final source hash mismatch")
    main = f"app/src/main/kotlin/dev/aah/trial/{case}/"
    changed = {p for p in before.keys() | after.keys() if before.get(p) != after.get(p)}
    check(isinstance(row["changed"], list) and sorted(changed) == sorted(row["changed"]) and
          changed <= {main + f for f in editable},
          "unexpected source changes")
    valid = bool(changed) and before.keys() <= after.keys() and bool(after.get(main + "MainActivity.kt", "").strip())
    check(row["onlyAllowedChanges"] is valid, "onlyAllowedChanges mismatch")
    check(row["expectedTests"] == tests, "wrong test count")
    check_events(row, case, before, changed)
    apk = folder / "app.apk"
    check(row["signed"] is apk.is_file() and row["signed"] is ("apkSha256" in row), "APK evidence missing or stale")
    if row["signed"]:
        check(hashlib.sha256(apk.read_bytes()).hexdigest() == row["apkSha256"], "APK hash mismatch")
        with zipfile.ZipFile(apk) as archive:
            names = archive.namelist()
            check(len(names) == len(set(names)) and "classes.dex" in names and archive.testzip() is None,
                  "invalid APK archive")
            dex = archive.read("classes.dex")
            check(dex.startswith(b"dex\n") and f"Ldev/aah/trial/{case}/MainActivity;".encode() in dex,
                  "wrong APK entry point")


def check_run(folder, case, engine, prompt):
    row = json.loads((folder / "receipt.json").read_text(encoding="utf-8-sig"))
    check(row["label"] == folder.name and row["scenario"] == case and row["engine"] == engine and
          row["package"] == "dev.aah.trial." + case and "parent" not in row and "parentSha256" not in row,
          "wrong slot or a continuation")
    check(row["source"] == "configured" and row["model"] == "deepseek-flash", "wrong model or source")
    check(all(type(row[key]) is bool for key in ("engineConfirmed", "testsPassed", "passed")), "invalid flags")
    check(row["status"] in ("completed", "failed", "interrupted") and
          ("exception" not in row or row["status"] == "failed"), "inconsistent status")
    denied = row.get("exception") == "ToolApprovalDenied"
    check(denied == ("deniedTool" in row) == ("deniedFile" in row), "inconsistent denial evidence")
    resources = row["resources"]
    start, end = resources["startElapsedMs"], resources["endElapsedMs"]
    check(all(type(row[k]) is int and row[k] >= 0 for k in
              ("wallMs", "toolMs", "requests", "builds", "repairPrompts", "requestLimit", "tokenReports", "tokens")),
          "invalid counts")
    check(type(start) is int and type(end) is int and 0 <= start < end and row["toolMs"] <= row["wallMs"] and
          end - start in (row["wallMs"], row["wallMs"] + 1), "inconsistent device timing")
    check(row["requests"] <= row["requestLimit"] == 12 and row["repairPrompts"] <= 3, "wrong budget")
    reports, http = row["tokenReports"], row["http"]
    # A transport error can consume a reserved request without any response or usage.
    active = row["status"] == "completed" or row["events"] or row["repairPrompts"] or denied
    check(isinstance(http, list) and all(type(code) is int and 100 <= code <= 599 for code in http) and
          reports <= http.count(200) <= len(http) <= row["requests"] and
          (row["tokens"] >= reports > 0 or row["tokens"] == reports == 0) and
          (not active or 200 in http), "inconsistent HTTP or token counts")
    instrumentation(folder / "run.txt", row)
    check_artifacts(folder, row, case, prompt)
    passed = row["status"] == "completed" and all(row[k] for k in (
        "engineConfirmed", "lastBuildPassed", "observedInitialFailure", "onlyAllowedChanges", "testsPassed", "signed"))
    check(row["passed"] is passed, "pass flag contradicts the strict verdict")
    return row


def totals(runs):
    result = {}
    for engine in ENGINES:
        rows = [row for row in runs if row["engine"] == engine]
        counts = {key: sum(row[key] for row in rows) for key in
                  ("passed", "wallMs", "toolMs", "requests", "tokenReports", "tokens", "builds", "repairPrompts")}
        counts["attempts"] = len(rows)
        counts["missingTokenReports"] = counts["requests"] - counts["tokenReports"]
        counts["denied"] = sum("deniedTool" in row for row in rows)
        counts["passedByScenario"] = {case: sum(r["passed"] for r in rows if r["scenario"] == case)
                                      for case in CASES}
        result[engine] = counts
    return result


def compare(projects, prefix, rounds=3, scenarios=SCENARIOS):
    check(rounds > 0 and re.fullmatch(r"[a-z0-9-]+", prefix) and
          len(f"{prefix}-r{rounds}-receipt-kotlin") <= 48, "invalid prefix or round count")
    tasks = prompts(scenarios)
    runs, groups = [], []
    outcomes = {"both": 0, "KOTLIN": 0, "CODEX": 0, "neither": 0}
    previous_end = -1
    for number in range(1, rounds + 1):
        group, pairs = [], []
        for i, case in enumerate(CASES):
            order = ENGINES if (number + i) % 2 else ENGINES[::-1]
            pair = {"scenario": case, "first": order[0], "inputSha256": CASES[case][0]}
            for engine in order:
                tag = f"lab14-{prefix}-r{number}-{case}-{engine.lower()}"
                check((projects / tag).is_dir(), f"missing slot {tag}")
                try:
                    row = check_run(projects / tag, case, engine, tasks[case])
                except (ValueError, KeyError, TypeError, OSError, RuntimeError, zipfile.BadZipFile) as exc:
                    raise ValueError(f"{tag}: {exc}") from exc
                clock = row["resources"]
                check(clock["startElapsedMs"] >= previous_end, f"{tag}: wrong order or overlapping runs")
                previous_end = clock["endElapsedMs"]
                group.append(row)
                pair[engine] = {k: v for k, v in row.items() if k not in (
                    "events", "scenario", "engine", "source", "model", "package", "inputSha256", "resources")}
                pair[engine]["startElapsedMs"] = clock["startElapsedMs"]
            successes = [e for e in order if pair[e]["passed"]]
            if len(successes) == 1:
                outcomes[successes[0]] += 1
            else:
                outcomes["both" if successes else "neither"] += 1
            pairs.append(pair)
        groups.append(dict(round=number, engines=totals(group), pairs=pairs))
        runs.extend(group)
    extra = {p.name for p in projects.glob(f"lab14-{prefix}-r[0-9]*") if p.is_dir()} - {r["label"] for r in runs}
    check(not extra, f"unexpected slots: {sorted(extra)}")
    return dict(prefix=prefix, source="configured", model="deepseek-flash", engines=totals(runs),
                pairOutcomes=outcomes, rounds=groups)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--projects", type=Path, required=True)
    cli.add_argument("--prefix", required=True, help="Prefix in lab14-PREFIX-r1-receipt-kotlin")
    cli.add_argument("--rounds", type=int, default=3)
    cli.add_argument("--scenarios", type=Path, default=SCENARIOS, help="Path to TabletScenarios.kt")
    args = cli.parse_args()
    try:
        summary = compare(args.projects, args.prefix, args.rounds, args.scenarios)
    except (ValueError, OSError) as exc:
        cli.error(str(exc))
    print(json.dumps(summary, indent=2))
    return int(any(e["passed"] != e["attempts"] for e in summary["engines"].values()))


if __name__ == "__main__":
    raise SystemExit(main())
