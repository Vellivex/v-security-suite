#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Check the XCTest gate on synthetic, per-case xcresulttool trees."""
from contextlib import redirect_stdout
import io
import json
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch

gate = runpy.run_path(str(Path(__file__).with_name("verify_vguard.py")))


def fixture():
    tests = [{"nodeType": "Test Case", "nodeIdentifier": f"{suite}/{name}()", "result": "Passed"}
             for suite, methods in gate["EXPECTED"].items() for name in sorted(methods)]
    bundle = {"name": "VellivexTests", "nodeType": "Unit test bundle", "children": tests}
    return {"testNodes": [{"nodeType": "Test Plan", "children": [bundle]}]}, tests


class ResultTests(unittest.TestCase):
    def check(self, report, phase="isolated", extra=()):
        with redirect_stdout(io.StringIO()):
            gate["verify"](report, phase, extra)

    def test_mandatory_cases_cannot_be_substituted_by_totals_or_retries(self):
        tree, tests = fixture()
        self.check(tree)
        self.check(tree, "full")
        for test in list(tests):
            tests.remove(test)
            with self.assertRaises(ValueError):
                self.check(tree)
            tests.append(test)
            for result in ("Failed", "Skipped", "Expected Failure", None):
                tests.append(dict(test, result=result))
                with self.assertRaises(ValueError):
                    self.check(tree)
                tests.pop()

    def test_bound_to_target_identifier_and_recorded_outcome(self):
        for fake in ("Other.Suite/testName", "Foo/test()", "not a case", ""):
            tree, tests = fixture()
            tests[0]["nodeIdentifier"] = fake
            with self.assertRaises(ValueError):
                self.check(tree)
        tree, tests = fixture()
        tests[0].pop("result")
        with self.assertRaises(ValueError):
            self.check(tree)
        for bad in ({}, {"passedTests": len(tests)}, {"testNodes": {}}, {"testNodes": []}):
            with self.assertRaises(ValueError):
                self.check(bad)

    def test_full_run_needs_app_and_ui_results(self):
        tree, tests = fixture()
        tests.append({"nodeType": "Test Case", "nodeIdentifier": "VellivexTests.Suite/testExample", "result": "Passed"})
        extra = ["testExample", "testEmptySignupAndLocalVault"]
        with self.assertRaises(ValueError):
            self.check(tree, "full", extra)
        tree["testNodes"].append({"nodeType": "UI test bundle", "name": "VellivexUITests.xctest",
                                  "children": [{"nodeType": "Test Case", "result": "Passed",
                                                "nodeIdentifier": "FirstRunTests/testEmptySignupAndLocalVault()"}]})
        self.check(tree, "full", extra)
        with self.assertRaises(ValueError):
            self.check(tree)
        tree["testNodes"][1]["children"][0]["result"] = "Skipped"
        with self.assertRaises(ValueError):
            self.check(tree, "full", extra)

    def test_reads_only_current_result_bundle(self):
        tree, _ = fixture()
        read = gate["read_bundle"]
        with tempfile.TemporaryDirectory() as location:
            path = Path(location) / "vguard.xcresult"
            with self.assertRaises(ValueError):
                read(path)
            path.mkdir()
            with patch("subprocess.check_output", return_value=json.dumps(tree).encode()) as runner:
                self.check(read(path))
                self.assertEqual(runner.call_args[0][0],
                                 ["xcrun", "xcresulttool", "get", "test-results", "tests",
                                  "--path", str(path)])


if __name__ == "__main__":
    unittest.main()
