"""Exercise the decision to retry a failed emulator step once."""

import importlib.util
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).with_name("classify_device_failure.py")
SPEC = importlib.util.spec_from_file_location("classify_device_failure", SCRIPT)
classifier = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(classifier)


class ClassifyDeviceFailureTests(unittest.TestCase):
    def setUp(self):
        self.tmp = TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.marker = self.root / "device-script-started"
        self.summary = self.root / "ui-smoke" / "summary.json"
        self.summary.parent.mkdir()

    def tearDown(self):
        self.tmp.cleanup()

    def write_summary(self, failed, passed):
        entries = [{"class": f"F{i}", "passed": 0, "error": "instrumentation not clean"} for i in range(failed)]
        entries += [{"class": f"P{i}", "passed": 1, "tests": ["t"]} for i in range(passed)]
        self.summary.write_text(json.dumps(entries))

    def test_emulator_that_never_started_the_script_is_retried(self):
        retry, reason = classifier.classify(self.marker, self.summary)
        self.assertTrue(retry)
        self.assertIn("never booted", reason)

    def test_most_classes_failing_at_once_is_retried(self):
        self.marker.touch()
        self.write_summary(failed=8, passed=4)
        self.assertTrue(classifier.classify(self.marker, self.summary)[0])

    def test_a_few_failing_classes_are_test_failures(self):
        self.marker.touch()
        self.write_summary(failed=1, passed=11)
        self.assertFalse(classifier.classify(self.marker, self.summary)[0])
        self.write_summary(failed=3, passed=9)
        self.assertFalse(classifier.classify(self.marker, self.summary)[0])

    def test_script_that_ran_without_a_summary_is_a_test_failure(self):
        self.marker.touch()
        self.assertFalse(classifier.classify(self.marker, None)[0])
        self.assertFalse(classifier.classify(self.marker, self.root / "missing.json")[0])

    def test_retry_moves_evidence_clears_marker_and_writes_output(self):
        self.marker.touch()
        self.write_summary(failed=5, passed=1)
        output = self.root / "github-output"
        with patch.dict(os.environ, {"GITHUB_OUTPUT": str(output)}):
            classifier.main(["--started-marker", str(self.marker), "--summary", str(self.summary),
                             "--evidence", str(self.summary.parent)])
        self.assertEqual(output.read_text(), "retry=true\n")
        self.assertFalse(self.summary.parent.exists())
        self.assertTrue((self.root / "ui-smoke-attempt-1" / "summary.json").exists())
        self.assertFalse(self.marker.exists())

    def test_no_retry_leaves_evidence_in_place(self):
        self.marker.touch()
        self.write_summary(failed=1, passed=5)
        output = self.root / "github-output"
        with patch.dict(os.environ, {"GITHUB_OUTPUT": str(output)}):
            classifier.main(["--started-marker", str(self.marker), "--summary", str(self.summary),
                             "--evidence", str(self.summary.parent)])
        self.assertEqual(output.read_text(), "retry=false\n")
        self.assertTrue(self.summary.exists())


if __name__ == "__main__":
    unittest.main()
