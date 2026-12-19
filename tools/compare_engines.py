"""Validate and summarize interleaved DualEngineDeviceTest instrumentation logs."""
import argparse
import csv
import json
import re
import sys
from pathlib import Path
from statistics import median

ENGINES = ("CODEX", "KOTLIN")
CASES = ("read", "java", "kotlin", "apk", "rebuild")
METRICS = ("wallMs", "firstRequestMs", "requests", "requestBytes", "upstreamMs", "toolMs", "tokens")


def read_log(path):
    data = path.read_bytes()
    log = data.decode("utf-16" if data.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8-sig")
    rows = [json.loads(line.split("aahResult=", 1)[1]) for line in log.splitlines()
            if line.startswith("INSTRUMENTATION_STATUS: aahResult=")]
    if not rows or log.count("INSTRUMENTATION_CODE: -1") != 1:
        raise ValueError(f"{path} has no measurements or an incomplete instrumentation run")
    clean = bool(re.search(r"^OK \(1 test\)\s*$", log, flags=re.MULTILINE))
    return rows, clean


def validate(rows, cases, pairs, warmup):
    if not cases or len(set(cases)) != len(cases) or set(cases) - set(CASES):
        raise ValueError(f"expected distinct cases from {CASES}")
    if len({(r["source"], r["model"]) for r in rows}) != 1:
        raise ValueError("multiple models or inference sources in one log")
    expected = []
    for pair in range(0 if warmup else 1, pairs + 1):
        for i, case in enumerate(cases):
            order = ENGINES if (pair + i) % 2 == 1 else ENGINES[::-1]
            expected.extend((pair, case, engine) for engine in order)
    if [(r["pair"], r["scenario"], r["engine"]) for r in rows] != expected:
        raise ValueError("wrong sample count, case order, warm-up or engine interleaving")
    for a, b in zip(rows[::2], rows[1::2]):
        if a["inputSha256"] != b["inputSha256"] or not re.fullmatch("[0-9a-f]{64}", a["inputSha256"]):
            raise ValueError(f"unmatched inputs in pair {a['pair']} {a['scenario']}")
        for r in (a, b):
            if r["passed"] != (r["status"] == "completed" and r["engineConfirmed"] and r["verified"]):
                raise ValueError("success label disagrees with engine or verification evidence")
            if r["requests"] < r["tokenReports"] or (r["passed"] and not r["requests"]):
                raise ValueError("invalid request count")
            if r["source"] == "fixture" and r["tokens"] is not None:
                raise ValueError("fixture should not report live usage")


def median_if_complete(values):
    return median(values) if values and None not in values else None


def summarize(rows, cases):
    for case in cases:
        for engine in ENGINES:
            group = [r for r in rows if r["pair"] > 0 and r["engine"] == engine and r["scenario"] == case]
            passed = [r for r in group if r["passed"]]
            record = dict(source=group[0]["source"], model=group[0]["model"], scenario=case,
                          engine=engine, runs=len(group), passed=len(passed),
                          allWallMedianMs=median([r["wallMs"] for r in group]))
            for key in METRICS:
                values = [None if key == "tokens" and r["tokenReports"] != r["requests"] else r[key]
                          for r in passed]
                record[f"success_{key}_median"] = median_if_complete(values)
            yield record


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("log", type=Path)
    cli.add_argument("--pairs", required=True, type=int, choices=range(1, 11))
    cli.add_argument("--cases", default="read,java,kotlin", help="Same ordered list as aahCases")
    cli.add_argument("--warmup", action="store_true", help="Expect pair 0 and omit it from medians")
    cli.add_argument("--csv", type=Path, help="Output file, default is stdout")
    args = cli.parse_args()
    if args.csv and args.csv.resolve() == args.log.resolve():
        cli.error("use a separate path for the summary")
    cases = args.cases.split(",")
    try:
        rows, clean = read_log(args.log)
        validate(rows, cases, args.pairs, args.warmup)
        records = list(summarize(rows, cases))
    except (ValueError, TypeError, KeyError, OSError) as exc:
        cli.error(str(exc))
    stream = args.csv.open("w", encoding="utf-8", newline="") if args.csv else sys.stdout
    try:
        writer = csv.DictWriter(stream, fieldnames=list(records[0]), lineterminator="\n")
        writer.writeheader()
        writer.writerows(records)
    finally:
        if args.csv:
            stream.close()
    failed = [f"{r['scenario']}/{r['pair']}/{r['engine']}" for r in rows if not r["passed"]]
    if failed or not clean:
        print("Instrumentation or task failures", *failed, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
