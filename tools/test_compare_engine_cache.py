"""Synthetic pairing and missing-data cases for compare_engine_cache."""
import copy
import unittest

if __package__:
    from .compare_engine_cache import compare
else:
    from compare_engine_cache import compare


def sample(prompt, hit, first):
    return dict(inputTokens=prompt, cachedTokens=hit, firstOutputMs=first, completed=True)


class CacheComparisonTest(unittest.TestCase):
    def setUp(self):
        self.old = []
        for pair in range(3):
            order = ("CODEX", "KOTLIN") if pair == 1 else ("KOTLIN", "CODEX")
            for engine in order:
                self.old.append(dict(version=21, scenario="read", engine=engine, pair=pair,
                                     source="local", model="fixed", reasoning="DEFAULT", outputLimit=1024,
                                     inputSha256="a" * 64, passed=True, verified=True, status="completed",
                                     engineConfirmed=True, requests=2, tokenReports=2, tokens=1200, toolMs=1,
                                     wallMs=[900, 80, 100][pair],
                                     requestSamples=[sample(100, 100, 50), sample(900, 0, 10)]))
        self.new = copy.deepcopy(self.old)
        for row in self.new:
            row["version"] = 22

    def report(self):
        return compare(self.old, self.new, ["read"], 2, True)["results"][0]

    def test_input_weighting_not_mean_of_percentages_or_including_warmup(self):
        record = self.report()["after"]
        self.assertEqual((2, 90), (record["runs"], record["wallMs"]))
        self.assertEqual((10, 1800), (record["all"]["hitPercent"], record["all"]["missed"]))
        self.assertEqual(100, record["first"]["hitPercent"])
        self.assertEqual(0, record["subsequent"]["hitPercent"])
        self.assertEqual(10, record["subsequent"]["firstOutputMs"])

    def test_missing_coverage_and_failures_are_not_removed(self):
        failed = self.new[2]
        failed.update(verified=False, passed=False, status="failed", requestSamples=[], tokenReports=0, tokens=None)
        self.new[-1]["requestSamples"] = [sample(10, None, None), sample(200, 40, 25)]
        record = self.report()
        self.assertEqual(100, record["before"]["wallMs"])
        self.assertEqual(90, record["before"]["attemptedWallMs"])
        self.assertEqual(1, record["after"]["pairedPasses"])
        self.assertEqual(1, record["after"]["passed"])
        self.assertEqual(4, record["after"]["all"]["requests"])
        self.assertEqual(1, record["after"]["all"]["covered"])
        self.assertEqual(20, record["after"]["all"]["hitPercent"])
        self.assertIsNone(record["after"]["first"]["hitPercent"])
        self.assertIsNone(record["after"]["first"]["missed"])

    def test_mismatch_rejected_even_with_matching_within_version_pair(self):
        original = copy.deepcopy(self.new)
        for key, value in (("reasoning", "OTHER"), ("outputLimit", 512), ("model", "other"), ("version", 21),
                           ("inputSha256", "b" * 64), ("source", "configured")):
            with self.subTest(key=key):
                self.new = copy.deepcopy(original)
                for row in self.new:
                    row[key] = value
                with self.assertRaises(ValueError):
                    self.report()

    def test_invalid_usage_and_replay_cache_rejected(self):
        for entry in (sample(10, 11, 5), sample(0, 0, 0), sample(None, 3, 5), sample(40, -1, 5),
                      sample(30, 10, -1), sample(10, True, 10)):
            self.new[2]["requestSamples"][0] = entry
            with self.assertRaises(ValueError):
                self.report()
        self.new[2]["requestSamples"][0] = sample(10, 3, 5)
        for row in self.old + self.new:
            row.update(source="fixture", tokens=None, tokenReports=0)
        with self.assertRaises(ValueError):
            self.report()

    def test_order_and_missing_successful_requests_rejected(self):
        self.new[2], self.new[3] = self.new[3], self.new[2]
        with self.assertRaises(ValueError):
            self.report()
        self.new[2], self.new[3] = self.new[3], self.new[2]
        self.new[2]["requestSamples"].pop()
        with self.assertRaises(ValueError):
            self.report()

    def test_invalid_elapsed_times_rejected(self):
        self.new[2]["toolMs"] = 101
        with self.assertRaises(ValueError):
            self.report()
        self.new[2]["toolMs"] = 1
        self.new[2]["wallMs"] = -1
        with self.assertRaises(ValueError):
            self.report()
