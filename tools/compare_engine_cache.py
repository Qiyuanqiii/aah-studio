"""Compare two paired DualEngineDeviceTest logs without estimating missing usage."""
import argparse
import json
import sys
from pathlib import Path
from statistics import median

if __package__:
    from .compare_engines import ENGINES, read_log, validate
else:
    from compare_engines import ENGINES, read_log, validate


def count(value):
    return type(value) is int and value >= 0


def check_samples(row):
    calls = row["requestSamples"]
    if not count(row["wallMs"]) or not count(row["toolMs"]) or row["toolMs"] > row["wallMs"]:
        raise ValueError("invalid elapsed times")
    if not isinstance(calls, list) or not count(row["requests"]) or len(calls) > row["requests"]:
        raise ValueError("invalid request sample count")
    if row["passed"] and len(calls) != row["requests"]:
        raise ValueError("missing requests in successful turn")
    for call in calls:
        prompt, cached, ms = (call[k] for k in ("inputTokens", "cachedTokens", "firstOutputMs"))
        if prompt is not None and not count(prompt):
            raise ValueError("invalid input token count")
        if cached is not None and (not count(cached) or not prompt or cached > prompt or row["source"] == "fixture"):
            raise ValueError("invalid cached token count or replay usage")
        if type(call["completed"]) is not bool or (ms is not None and (not count(ms) or not call["completed"])):
            raise ValueError("invalid first output sample")


def totals(calls, requests):
    covered = [c for c in calls if c["cachedTokens"] is not None]
    inputs = sum(c["inputTokens"] for c in covered)
    hits = sum(c["cachedTokens"] for c in covered)
    times = [c["firstOutputMs"] for c in calls if c["firstOutputMs"] is not None]
    return dict(requests=requests, covered=len(covered), input=inputs if covered else None,
                cached=hits if covered else None, missed=inputs - hits if covered else None,
                hitPercent=round(100 * hits / inputs, 3) if inputs else None,
                timed=len(times), firstOutputMs=median(times) if times else None)


def summary(rows, matched):
    calls = [c for row in rows for c in row["requestSamples"]]
    requests = sum(row["requests"] for row in rows)
    first = [row["requestSamples"][0] for row in rows if row["requestSamples"]]
    subsequent = [c for row in rows for c in row["requestSamples"][1:]]
    started = sum(row["requests"] > 0 for row in rows)
    return dict(version=rows[0]["version"], runs=len(rows), passed=sum(r["passed"] for r in rows),
                attemptedWallMs=median(r["wallMs"] for r in rows),
                pairedPasses=len(matched), wallMs=median(r["wallMs"] for r in matched) if matched else None,
                toolMs=median(r["toolMs"] for r in matched) if matched else None,
                all=totals(calls, requests), first=totals(first, started),
                subsequent=totals(subsequent, requests - started))


def compare(before, after, cases, pairs, warmup):
    for rows in (before, after):
        validate(rows, cases, pairs, warmup)
        if len({r["version"] for r in rows}) != 1 or not count(rows[0]["version"]):
            raise ValueError("mixed or invalid versions")
        for row in rows:
            check_samples(row)
    if before[0]["version"] >= after[0]["version"]:
        raise ValueError("expected old then new APK version")
    settings = {(r["source"], r["model"], r["reasoning"], r["outputLimit"]) for r in before + after}
    if len(settings) != 1 or before[0]["source"] not in ("local", "configured", "fixture"):
        raise ValueError("model, source or settings differ")
    if any(a["inputSha256"] != b["inputSha256"] for a, b in zip(before, after)):
        raise ValueError("task or starting project differs across APKs")
    source, model, reasoning, limit = settings.pop()
    results = []
    for engine in ENGINES:
        for case in [*cases, "all"]:
            group = [(a, b) for a, b in zip(before, after) if a["pair"] > 0 and a["engine"] == engine
                     and case in ("all", a["scenario"])]
            passed = [(a, b) for a, b in group if a["passed"] and b["passed"]]
            results.append(dict(engine=engine, scenario=case, **{
                label: summary([row[i] for row in group], [row[i] for row in passed])
                for i, label in enumerate(("before", "after"))}))
    return dict(source=source, model=model, reasoning=reasoning, outputLimit=limit,
                pairs=pairs, warmup=warmup, results=results)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("before", type=Path)
    parser.add_argument("after", type=Path)
    parser.add_argument("--pairs", required=True, type=int, choices=range(1, 11))
    parser.add_argument("--cases", default="read,java,kotlin,apk")
    parser.add_argument("--warmup", action="store_true")
    args = parser.parse_args()
    try:
        before, old_ok = read_log(args.before)
        after, new_ok = read_log(args.after)
        report = compare(before, after, args.cases.split(","), args.pairs, args.warmup)
    except (ValueError, TypeError, KeyError, OSError) as error:
        parser.error(str(error))
    print(json.dumps(report, ensure_ascii=False, indent=2))
    if not old_ok or not new_ok or any(not row["passed"] for row in before + after):
        print("Instrumentation or task failures. See original logs for failed runs and warmups.", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
