"""Exercise the one-time rerun of failed unit test classes."""

import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).with_name("retry_failed_unit_tests.py")
SPEC = importlib.util.spec_from_file_location("retry_failed_unit_tests", SCRIPT)
retry = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(retry)


def suite_xml(name, tests=2, failures=0, errors=0):
    return (f'<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="{name}" tests="{tests}" '
            f'skipped="0" failures="{failures}" errors="{errors}"></testsuite>\n')


class RetryFailedUnitTestsTests(unittest.TestCase):
    def setUp(self):
        self.tmp = TemporaryDirectory()
        self.cwd = os.getcwd()
        os.chdir(self.tmp.name)
        self.results = Path("results")
        self.results.mkdir()

    def tearDown(self):
        os.chdir(self.cwd)
        self.tmp.cleanup()

    def write(self, name, **counts):
        (self.results / f"TEST-{name}.xml").write_text(suite_xml(name, **counts))

    def gradle(self, outcomes, returncode=0):
        """Fake Gradle: clears the result directory like the Test task, then writes the rerun classes."""
        calls = []

        def run(args, check=False):
            calls.append(args)
            shutil.rmtree(self.results)
            self.results.mkdir()
            for name, failures in outcomes.items():
                self.write(name, failures=failures)
            return subprocess.CompletedProcess(args, returncode)

        return run, calls

    def invoke(self, run, max_classes=3):
        out = io.StringIO()
        with patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": str(Path("summary.md").resolve())}):
            code = retry.retry(self.results, max_classes, ["./gradlew", "test"], run=run, out=out)
        return code, out.getvalue()

    def test_class_that_passes_on_rerun_is_reported_and_other_results_are_kept(self):
        self.write("a.Stable")
        self.write("b.Flaky", failures=1)
        run, calls = self.gradle({"b.Flaky": 0})
        code, output = self.invoke(run)
        self.assertEqual(code, 0, output)
        self.assertEqual(calls, [["./gradlew", "test", "--tests", "b.Flaky"]])
        self.assertTrue((self.results / "TEST-a.Stable.xml").exists())
        self.assertIn('failures="0"', (self.results / "TEST-b.Flaky.xml").read_text())
        report = json.loads(Path("build/ci/flaky-tests.json").read_text())
        self.assertEqual(report["passed_on_retry"], ["b.Flaky"])
        self.assertIn("::warning title=Flaky test::b.Flaky failed, then passed", output)
        self.assertIn("b.Flaky", Path("summary.md").read_text())

    def test_class_that_fails_again_fails_the_shard(self):
        self.write("b.Broken", failures=1)
        run, _calls = self.gradle({"b.Broken": 1}, returncode=1)
        code, output = self.invoke(run)
        self.assertEqual(code, 1)
        self.assertIn("Still failing after one rerun: b.Broken", output)

    def test_failure_without_failed_classes_is_not_retried(self):
        self.write("a.Stable")
        run, calls = self.gradle({})
        code, output = self.invoke(run)
        self.assertEqual(code, 1)
        self.assertEqual(calls, [])
        self.assertIn("not a test failure", output)

    def test_many_failed_classes_are_not_retried(self):
        for name in ("a.One", "b.Two", "c.Three", "d.Four"):
            self.write(name, errors=1)
        run, calls = self.gradle({})
        code, output = self.invoke(run)
        self.assertEqual(code, 1)
        self.assertEqual(calls, [])
        self.assertIn("4 test classes failed", output)

    def test_rerun_that_produces_no_result_counts_as_still_failing(self):
        self.write("b.Flaky", failures=1)
        run, _calls = self.gradle({})
        code, output = self.invoke(run)
        self.assertEqual(code, 1, output)

    def test_annotation_escapes_workflow_command_characters(self):
        self.assertEqual(retry.annotation("a\n::error::b\r%"), "a%0A::error::b%0D%25")


if __name__ == "__main__":
    unittest.main()
