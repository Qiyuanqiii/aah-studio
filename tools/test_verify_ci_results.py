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
        cases = ["dev.aah.Navigation#phone", "dev.aah.Theme#compact"]
        log = self.ui_log([cases[1], cases[0]])
        self.assertEqual(2, ci.check_instrumentation(log, 2, cases))
        for invalid in (log.replace("CODE: 0", "CODE: -4", 1), log.replace("phone", "compact"),
                        log.replace("compact", "other", 1), log.split("OK (")[0]):
            with self.subTest(log=invalid), self.assertRaises(ValueError):
                ci.check_instrumentation(invalid, 2, cases)

    @staticmethod
    def ui_log(cases):
        def frame(case, code):
            cls, method = case.split("#")
            return (f"INSTRUMENTATION_STATUS: class={cls}\r\nINSTRUMENTATION_STATUS: current=1\r\n"
                    f"INSTRUMENTATION_STATUS: test={method}\r\nINSTRUMENTATION_STATUS_CODE: {code}\r\n")
        n = len(cases)
        return ("".join(frame(case, code) for case in cases for code in (1, 0))
                + f"OK ({n} {'test' if n == 1 else 'tests'})\r\nINSTRUMENTATION_CODE: -1\r\n")

    def test_different_class_with_identical_method_cannot_replace_requested_case(self):
        cases = ["dev.aah.Navigation#keepsDraft", "dev.aah.Theme#keepsDraft"]
        log = self.ui_log(cases)
        self.assertEqual(2, ci.check_instrumentation(log, 2, cases))
        for replacement in ("dev.aah.Navigation", "other.package.Theme", "WrongClass"):
            with self.subTest(replacement=replacement), self.assertRaises(ValueError):
                ci.check_instrumentation(log.replace("dev.aah.Theme", replacement), 2, cases)
        # A start from one class and finish from another are not one passing test.
        with self.assertRaises(ValueError):
            ci.check_instrumentation(log.replace("dev.aah.Theme", "dev.aah.Navigation", 1), 2, cases)

    def test_missing_duplicate_or_cross_bundle_identity_is_not_reconstructed(self):
        cases = ["dev.aah.Navigation#phone", "dev.aah.Theme#compact"]
        log = self.ui_log(cases)
        key = "INSTRUMENTATION_STATUS: class=dev.aah.Navigation\r\n"
        for invalid in (log.replace(key, "", 1), log.replace(key, key * 2, 1),
                        log + "INSTRUMENTATION_STATUS: test=phone\r\n"):
            with self.subTest(log=invalid), self.assertRaises(ValueError):
                ci.check_instrumentation(invalid, 2, cases)

    def test_empty_class_or_method_is_a_malformed_identity_not_an_absent_line(self):
        cases = ["dev.aah.Navigation#phone"]
        valid = self.ui_log(cases)
        # Empty unrelated runner metadata is allowed; only class/test identify a case.
        self.assertEqual(1, ci.check_instrumentation(
            valid.replace("current=1", "stream="), 1, cases))
        for key, value in (("class", "dev.aah.Navigation"), ("test", "phone")):
            field = f"INSTRUMENTATION_STATUS: {key}="
            line = field + value + "\r\n"
            for blank in ("", " \t"):
                empty = field + blank + "\r\n"
                for invalid in (valid.replace(line, line + empty, 1),  # blank duplicate
                                valid.replace(line, empty, 1),         # blank required value
                                valid + empty):                        # dangling after success
                    with self.subTest(key=key, blank=blank, log=invalid), self.assertRaisesRegex(
                            ValueError, f"Empty {key} in UI test status"):
                        ci.check_instrumentation(invalid, 1, cases)

    def test_single_case_uses_junit_singular_and_rejects_duplicate_summaries(self):
        cases = ["dev.aah.Navigation#phone"]
        log = self.ui_log(cases)
        self.assertEqual(1, ci.check_instrumentation(log, 1, cases))
        for invalid in (log.replace("1 test", "1 tests"),
                        log.replace("OK (1 test)", "OK (1 test)\r\nOK (1 test)")):
            with self.subTest(log=invalid), self.assertRaises(ValueError):
                ci.check_instrumentation(invalid, 1, cases)
