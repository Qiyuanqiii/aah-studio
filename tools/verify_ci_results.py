"""Fail closed when Gradle or Android instrumentation reports incomplete coverage."""
import argparse
from pathlib import Path
import re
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


def check_device(directory):
    # adb shell can exit with 0 even when the runner failed or an assumption skipped a test.
    log = (directory / "boundaries.log").read_text(encoding="utf-8")
    codes = re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)\s*$", log, re.M)
    final = re.findall(r"^INSTRUMENTATION_CODE: (-?\d+)\s*$", log, re.M)
    count = codes.count("0")
    if (count < 9 or codes.count("1") != count or set(codes) != {"0", "1"}
            or final != ["-1"] or not re.search(rf"^OK \({count} tests\)\s*$", log, re.M)):
        raise ValueError("Incomplete, skipped or failed engine boundary tests")
    print(f"- {count} engine boundary tests passed")
    rows, clean = compare_engines.read_log(directory / "workloads.log")
    compare_engines.validate(rows, ["read", "java", "kotlin"], pairs=1, warmup=False)
    if not clean or not all(r["source"] == "fixture" and r["passed"] for r in rows):
        raise ValueError("Expected successful offline workloads on both engines")
    print("- 6 paired offline checks passed · AAH and Codex × read, Java, Kotlin")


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
    args = cli.parse_args()
    if args.python:
        check_python()
    elif args.device:
        check_device(args.device)
    else:
        check_jvm(Path.cwd())
