"""Regression checks for the evidence consumed by the merge gate."""
from contextlib import redirect_stdout
from io import StringIO
import json
from pathlib import Path
import tempfile
import unittest

if __package__:
    from . import verify_ci_results as ci
else:
    import verify_ci_results as ci


class CiResultsTest(unittest.TestCase):
    def setUp(self):
        self.enterContext(redirect_stdout(StringIO()))
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def test_empty_skipped_and_truncated_jvm_suites_fail(self):
        directory = self.root / "engine-lab/build/test-results/testDebugUnitTest"
        directory.mkdir(parents=True)
        with self.assertRaisesRegex(ValueError, "missing regression suites"):
            ci.check_jvm(self.root)
        xml = directory / "TEST-sample.xml"
        for tests, skipped, error in [(0, 0, "missing test"), (1, 1, "skipped"), (2, 0, "missing test")]:
            xml.write_text(f'<testsuite tests="{tests}" skipped="{skipped}" errors="0" failures="0">'
                           '<testcase name="one"/></testsuite>', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, error):
                ci.check_jvm(self.root)

    def write_device_log(self, status=0, source="fixture", omit_last=False):
        boundary = "".join("INSTRUMENTATION_STATUS_CODE: 1\nINSTRUMENTATION_STATUS_CODE: "
                           f"{status if i == 8 else 0}\n" for i in range(9))
        (self.root / "boundaries.log").write_text(
            boundary + "OK (9 tests)\nINSTRUMENTATION_CODE: -1\n", encoding="utf-8")
        rows = []
        for i, scenario in enumerate(("read", "java", "kotlin")):
            for engine in (("KOTLIN", "CODEX") if i == 1 else ("CODEX", "KOTLIN")):
                row = dict(engine=engine, source=source, model="replay", pair=1, scenario=scenario,
                           inputSha256="a" * 64, passed=True, status="completed", engineConfirmed=True,
                           verified=True, requests=2, tokenReports=0, tokens=None)
                rows.append("INSTRUMENTATION_STATUS: aahResult=" + json.dumps(row))
        if omit_last:
            rows.pop()
        (self.root / "workloads.log").write_text(
            "\n".join(rows) + "\nOK (1 test)\nINSTRUMENTATION_CODE: -1\n", encoding="utf-8")

    def test_both_engines_must_finish_all_fixtures(self):
        self.write_device_log()
        ci.check_device(self.root)
        for options in (dict(status=-3), dict(status=-4), dict(source="configured"), dict(omit_last=True)):
            with self.subTest(options=options), self.assertRaises(ValueError):
                self.write_device_log(**options)
                ci.check_device(self.root)

    def test_ui_success_requires_each_named_case_without_skips(self):
        cases = ["Navigation#phone", "Theme#compact"]
        log = "".join(f"INSTRUMENTATION_STATUS: test={name}\r\nINSTRUMENTATION_STATUS_CODE: {code}\r\n"
                      for name in ("compact", "phone") for code in (1, 0))
        log += "OK (2 tests)\r\nINSTRUMENTATION_CODE: -1\r\n"
        self.assertEqual(2, ci.check_instrumentation(log, 2, cases))
        for invalid in (log.replace("CODE: 0", "CODE: -4", 1), log.replace("phone", "compact"),
                        log.replace("compact", "other", 1), log.split("OK (")[0]):
            with self.subTest(log=invalid), self.assertRaises(ValueError):
                ci.check_instrumentation(invalid, 2, cases)
