"""Synthetic offline archives only. No device, real run directory or model required."""

import hashlib
import io
import json
import sys
import tempfile
import unittest
import zipfile
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

if __package__:
    from . import compare_project_turns as turns
else:
    import compare_project_turns as turns


def save(folder, row):
    data = json.dumps(row)
    (folder / "receipt.json").write_text(data, encoding="utf-8")
    lines = ["INSTRUMENTATION_STATUS: aahStep=" + json.dumps(e) for e in row["events"]]
    lines.append("INSTRUMENTATION_STATUS: aahProjectResult=" + data)
    lines += (["INSTRUMENTATION_STATUS_CODE: 0", "OK (1 test)"] if row["passed"] else
              ["INSTRUMENTATION_STATUS_CODE: -2", "FAILURES!!!"])
    lines.append("INSTRUMENTATION_CODE: -1")
    (folder / "run.txt").write_text("\n".join(lines), encoding="utf-8")


def fixture(root, tag, case, engine, start):
    folder = root / tag
    path = f"app/src/main/kotlin/dev/aah/trial/{case}/MainActivity.kt"
    for name, content in (("initial", "初始\r\n"), ("source", "编辑\n")):
        target = folder / name / path
        target.parent.mkdir(parents=True)
        target.write_bytes(content.encode())
    apk = folder / "app.apk"
    with zipfile.ZipFile(apk, "w") as archive:
        archive.writestr("classes.dex", f"dex\nLdev/aah/trial/{case}/MainActivity;")
    events = [dict(tool="build_apk", ok=False, ms=10),
              dict(tool="write_file", file="MainActivity.kt", ok=True, ms=20),
              dict(tool="build_apk", ok=True, ms=30)]
    row = dict(label=tag, scenario=case, package="dev.aah.trial." + case, engine=engine,
               model="deepseek-flash", source="configured", engineConfirmed=True, status="completed",
               requests=3, tokenReports=3, http=[200] * 3, tokens=50, requestLimit=12, repairPrompts=0,
               resources=dict(startElapsedMs=start, endElapsedMs=start + 51), wallMs=50, toolMs=25,
               changed=[path], onlyAllowedChanges=True, firstAction="build_apk", observedInitialFailure=True,
               events=events, builds=2, lastBuildPassed=True, expectedTests=turns.CASES[case][1], testsPassed=True,
               signed=True, apkSha256=hashlib.sha256(apk.read_bytes()).hexdigest(), passed=True,
               inputSha256=turns.CASES[case][0], finalSha256=turns.source_hash({path: "编辑\n"}))
    save(folder, row)


class ProjectTurnsTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.scenarios = self.root / "TabletScenarios.kt"
        cases, strings = {}, []
        for case, (_, tests, allowed) in turns.CASES.items():
            strings.append(f'TabletScenario("{case}", "标题", """\n    核验/{case}\n    """.trimIndent())')
            path = f"app/src/main/kotlin/dev/aah/trial/{case}/MainActivity.kt"
            raw = f'["核验/{case}","{path}","初始\\r\\n"]'.replace("/", r"\/")
            cases[case] = (hashlib.sha256(raw.encode()).hexdigest(), tests, allowed)
        self.scenarios.write_text("\n".join(strings), encoding="utf-8")
        mocked = patch.dict(turns.CASES, cases)
        mocked.start()
        self.addCleanup(mocked.stop)
        self.first = self.root / "lab14-demo-r1-receipt-kotlin"
        self.add_round(1)
        self.row = json.loads((self.first / "receipt.json").read_text(encoding="utf-8"))

    def add_round(self, number):
        start = number * 1000
        for case, first in (("receipt", "KOTLIN"), ("ledger", "CODEX"), ("history", "KOTLIN")):
            order = [first, "CODEX" if first == "KOTLIN" else "KOTLIN"]
            for engine in order if number % 2 else order[::-1]:
                tag = f"lab14-demo-r{number}-{case}-{engine.lower()}"
                fixture(self.root, tag, case, engine, start)
                start += 100

    def summary(self):
        return turns.compare(self.root, "demo", 1, self.scenarios)

    def run_cli(self, expected, *options):
        cli = ["compare", "--prefix", "demo", "--projects", str(self.root), "--scenarios", str(self.scenarios),
               *options]
        with patch.object(sys, "argv", cli), redirect_stdout(io.StringIO()) as output:
            self.assertEqual(turns.main(), expected)
        return json.loads(output.getvalue())

    def test_three_complete_rounds(self):
        self.add_round(2)
        self.add_round(3)
        report = self.run_cli(0)
        self.assertEqual(report["pairOutcomes"]["both"], 9)
        self.assertEqual(report["engines"]["KOTLIN"]["passed"], 9)
        self.assertEqual(report["engines"]["CODEX"]["wallMs"], 450)
        self.assertEqual([p["first"] for p in report["rounds"][1]["pairs"]], ["CODEX", "KOTLIN", "CODEX"])

    def test_signed_wrong_first_step_is_counted_as_failure_with_usage(self):
        self.row["events"].insert(0, dict(tool="list_files", ok=True, ms=5))
        self.row.update(firstAction="list_files", observedInitialFailure=False, passed=False,
                        requests=4, http=[502, 200, 200, 200])
        save(self.first, self.row)
        report = self.run_cli(1, "--rounds", "1")
        self.assertEqual(report["pairOutcomes"]["CODEX"], 1)
        result = report["engines"]["KOTLIN"]
        self.assertEqual((result["attempts"], result["passed"], result["tokens"]), (3, 2, 150))
        self.assertEqual((result["requests"], result["missingTokenReports"]), (10, 1))

    def test_failed_status_at_request_limit_even_with_signed_apk(self):
        self.row.update(status="failed", requests=12, http=[200] * 12, tokenReports=12, passed=False)
        save(self.first, self.row)
        counts = self.summary()["engines"]["KOTLIN"]
        self.assertEqual((counts["passed"], counts["requests"]), (2, 18))

    def test_denied_before_any_tool(self):
        path = self.row["changed"][0]
        (self.first / "source" / path).write_bytes((self.first / "initial" / path).read_bytes())
        (self.first / "app.apk").unlink()
        del self.row["firstAction"], self.row["apkSha256"]
        self.row.update(status="failed", exception="ToolApprovalDenied", deniedTool="read_file",
                        deniedFile="outside the fixture", events=[], changed=[], builds=0, lastBuildPassed=False,
                        signed=False, testsPassed=False, observedInitialFailure=False, passed=False,
                        onlyAllowedChanges=False, finalSha256=turns.source_hash({path: "初始\r\n"}))
        save(self.first, self.row)
        self.assertEqual(self.summary()["engines"]["KOTLIN"]["denied"], 1)

    def test_matching_log_and_receipt_cannot_override_frozen_rules(self):
        for field, value in (
            ("parent", "old"), ("parentSha256", "old"), ("engine", "CODEX"), ("engineConfirmed", False),
            ("source", "fixture"), ("model", "other"), ("requestLimit", 24), ("requests", 13),
            ("repairPrompts", 4), ("tokenReports", 4), ("tokens", 0), ("http", [200, 502, 200]),
            ("builds", 1), ("firstAction", "list_files"), ("observedInitialFailure", False),
            ("changed", []), ("onlyAllowedChanges", False), ("inputSha256", "other"),
            ("expectedTests", 3), ("testsPassed", False), ("status", "failed"), ("passed", False),
        ):
            with self.subTest(field=field), self.assertRaises(ValueError):
                save(self.first, {**self.row, field: value})
                self.summary()

    def test_stale_build_after_edit(self):
        self.row["events"].append(dict(tool="replace_in_file", file="MainActivity.kt", ok=False, ms=40))
        save(self.first, self.row)
        with self.assertRaisesRegex(ValueError, "build evidence"):
            self.summary()

    def test_unauthorized_file_even_with_matching_final_hash(self):
        extra = "app/src/main/kotlin/dev/aah/trial/receipt/Other.kt"
        (self.first / "source" / extra).write_bytes(b"new")
        self.row["changed"].append(extra)
        self.row["finalSha256"] = turns.source_hash(turns.sources(self.first / "source"))
        save(self.first, self.row)
        with self.assertRaisesRegex(ValueError, "unexpected source changes"):
            self.summary()

    def test_swapped_apk_even_with_matching_digest(self):
        apk = self.first / "app.apk"
        apk.write_bytes((self.root / "lab14-demo-r1-ledger-kotlin" / "app.apk").read_bytes())
        self.row["apkSha256"] = hashlib.sha256(apk.read_bytes()).hexdigest()
        save(self.first, self.row)
        with self.assertRaisesRegex(ValueError, "wrong APK entry point"):
            self.summary()

    def test_tampered_artifacts(self):
        path = self.row["changed"][0]
        for artifact, message in ((self.scenarios, "baseline"), (self.first / "initial" / path, "baseline"),
                                  (self.first / "source" / path, "final source"), (self.first / "app.apk", "APK hash")):
            original = artifact.read_bytes()
            with self.subTest(path=artifact), self.assertRaisesRegex(ValueError, message):
                artifact.write_bytes(original.replace("核验".encode(), b"X") if artifact == self.scenarios
                                     else original + b"X")
                self.summary()
            artifact.write_bytes(original)

    def test_instrumentation_is_required_independently(self):
        log = self.first / "run.txt"
        original = log.read_text(encoding="utf-8")
        for key in ("aahStep", "aahProjectResult", "INSTRUMENTATION_CODE: -1", "OK (1 test)"):
            with self.subTest(key=key), self.assertRaises(ValueError):
                log.write_text(original.replace(key, "missing", 1), encoding="utf-8")
                self.summary()

    def test_invalid_order_or_selection(self):
        self.row["resources"] = dict(startElapsedMs=1200, endElapsedMs=1250)
        save(self.first, self.row)
        with self.assertRaisesRegex(ValueError, "wrong order"):
            self.summary()
        self.row["resources"] = dict(startElapsedMs=1000, endElapsedMs=1050)
        save(self.first, self.row)
        (self.root / "lab14-demo-r1-receipt-kotlin-retry").mkdir()
        with self.assertRaisesRegex(ValueError, "unexpected slots"):
            self.summary()
        self.first.rename(self.root / "missing")
        with self.assertRaisesRegex(ValueError, "missing slot"):
            self.summary()


if __name__ == "__main__":
    unittest.main()
