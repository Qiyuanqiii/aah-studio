"""Fail closed when Gradle or Android instrumentation reports incomplete coverage."""
import argparse
from collections import Counter
from pathlib import Path
import re
import sys
import unittest
import xml.etree.ElementTree as ET

if __package__:
    from . import compare_engines
else:
    import compare_engines


REQUIRED_SUITES = {
    "engine-lab": {"StudioConversationHistoryTest", "StudioCrossProjectRecoveryTest",
                   "StudioTaskStoreTest", "ToolApprovalPolicyTest", "AahEngineTest"},
    "lab-compiler": {"ProjectCompilationCacheTest", "ProjectJUnitTest"},
    "apk-pack": {"ReleaseSigningTest", "DependencyResourceCacheTest"},
    "gradle-worker": {"JUnitSummaryTest", "GradleJobLogTest"},
}


def check_jvm(root):
    for module, required in REQUIRED_SUITES.items():
        reports = root / module / "build/test-results/testDebugUnitTest"
        suites = set()
        count = 0
        for path in sorted(reports.glob("TEST-*.xml")):
            suite = ET.parse(path).getroot()
            cases = suite.findall("testcase")
            if not cases or len(cases) != int(suite.attrib["tests"]):
                raise ValueError(f"{path}: missing test cases")
            for result in ("errors", "failures", "skipped"):
                if int(suite.attrib[result]):
                    raise ValueError(f"{path}: {result}={suite.attrib[result]}")
            suites.add(suite.attrib["name"].rsplit(".", 1)[-1])
            count += len(cases)
        if missing := required - suites:
            raise ValueError(f"{module}: missing regression suites: {sorted(missing)}")
        print(f"- {module} · {count} JVM tests passed")


def case_statuses(log):
    # Each AndroidJUnitRunner status code closes one bundle. Never borrow a class/method
    # from a different bundle or assume that a method name uniquely identifies a test.
    cases = []
    fields = {}
    for line in log.splitlines():
        if match := re.fullmatch(r"INSTRUMENTATION_STATUS: (class|test)=(.*)", line):
            key, value = match.groups()
            value = value.strip()
            if not value:
                raise ValueError(f"Empty {key} in UI test status")
            if key in fields:
                raise ValueError(f"Duplicate {key} in UI test status")
            fields[key] = value
        elif re.fullmatch(r"INSTRUMENTATION_STATUS_CODE: -?\d+\s*", line):
            if set(fields) != {"class", "test"}:
                raise ValueError("Missing class or method in UI test status")
            cases.append(f"{fields['class']}#{fields['test']}")
            fields.clear()
    if fields:
        raise ValueError("Unfinished UI test status")
    return cases


def check_instrumentation(log, minimum, expected=()):
    # adb shell can exit with 0 even when the runner failed or an assumption skipped a test.
    codes = re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)\s*$", log, re.M)
    final = re.findall(r"^INSTRUMENTATION_CODE: (-?\d+)\s*$", log, re.M)
    count = codes.count("0")
    unit = "test" if count == 1 else "tests"
    summaries = re.findall(r"^OK \((\d+) (tests?)\)\s*$", log, re.M)
    if (count < minimum or codes != ["1", "0"] * count
            or final != ["-1"] or summaries != [(str(count), unit)]):
        raise ValueError("Incomplete, skipped or failed Android tests")
    if expected:
        names = case_statuses(log)
        if (count != len(expected) or Counter(names[::2]) != Counter(expected)
                or names[::2] != names[1::2]):
            raise ValueError(f"Unexpected UI test selection: {names}")
    return count


def check_device(directory):
    count = check_instrumentation((directory / "boundaries.log").read_text(encoding="utf-8"), 9)
    print(f"- {count} engine boundary tests passed")
    rows, clean = compare_engines.read_log(directory / "workloads.log")
    compare_engines.validate(rows, ["read", "java", "kotlin"], pairs=1, warmup=False)
    if not clean or not all(r["source"] == "fixture" and r["passed"] for r in rows):
        raise ValueError("Expected successful offline workloads on both engines")
    print("- 6 paired offline checks passed · AAH and Codex × read, Java, Kotlin")


def check_apks(app, tests):
    # Reuse the worker verifier's payload and single-signer checks without requiring a worker APK.
    sys.path.insert(0, str(Path(__file__).resolve().parent / "gradle-worker"))
    import verify_pair

    signer = verify_pair.certificate(app)
    if verify_pair.certificate(tests) != signer:
        raise ValueError("The application and instrumentation APKs use different certificates")
    entries, _ = verify_pair.payload(app, verify_pair.APP, "arm64-v8a")
    print(f"Matching signer SHA-256: {signer}")
    print(f"Verified ARM64 payload and {len(entries)} bundled runtime files")


def check_python():
    suite = unittest.defaultTestLoader.discover("tools", pattern="test_*.py")
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    if not result.wasSuccessful() or not result.testsRun or result.skipped:
        raise SystemExit("Python regression tests missing, skipped or failed")
    print(f"- {result.testsRun} Python tests passed")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    mode = cli.add_mutually_exclusive_group()
    mode.add_argument("--device", type=Path, help="Check instrumentation logs instead of JVM reports")
    mode.add_argument("--python", action="store_true", help="Run Python regression tests with the Android SDK")
    mode.add_argument("--apks", nargs=2, type=Path, metavar=("APP", "TESTS"), help="Verify ARM64 APKs")
    args = cli.parse_args()
    if args.apks:
        check_apks(*args.apks)
    elif args.python:
        check_python()
    elif args.device:
        check_device(args.device)
    else:
        check_jvm(Path.cwd())
