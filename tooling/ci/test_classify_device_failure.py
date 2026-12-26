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
SMOKE_SPEC = importlib.util.spec_from_file_location('run_ui_smoke', SCRIPT.with_name('run_ui_smoke.py'))
smoke = importlib.util.module_from_spec(SMOKE_SPEC)
SMOKE_SPEC.loader.exec_module(smoke)

# The paired host signature from #557 (job 155792026720); keep the line form,
# not the surrounding job transcript. Isolated occurrences are not sufficient.
COLOR_PAIR = ('ERROR        | Failed to find ColorBuffer: 0\n'
              'ERROR        | Failed to bind to texture: invalid color buffer.\n')

BLACK_FRAME = ("java.lang.IllegalStateException: The video fixture's RGB bands were not visible: " +
               ", ".join(f"PatternPoint(x={x}, y={y}, dominantChannel={i})=ff000000"
                         for y in (1388, 1793) for i, x in enumerate((240, 720, 1200))))
SURFACE_TRACE = ("INSTRUMENTATION_RESULT: mediaSurfaceTrace=\n"
                 "100 first-frame output=33 valid=true rendererElapsedMs=99\n"
                 "200 direct-copy media-compose-video-2-dynamic-false-before-chrome result=0 "
                 "source={activity=1 player=2 surface=33 valid=true} current={surface=33 valid=true} "
                 "pixels=[0, 0, 0, 0, 0, 0]")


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

    def write_media_failure(self, *, failure_class=classifier.MEDIA_CLASS, failed_method=classifier.VIDEO_METHOD,
                            passed_method=classifier.IMAGE_METHOD, run_codes=('-1',), additional_failure=False,
                            stack=BLACK_FRAME, trace=SURFACE_TRACE):
        self.marker.touch()
        lines = []
        for method, result in ((passed_method, '0'), (failed_method, '-2')):
            for code in ('1', result):
                if code == '-2':
                    lines.append('INSTRUMENTATION_STATUS: stack=' + stack)
                lines.extend([f'INSTRUMENTATION_STATUS: class={failure_class}',
                              f'INSTRUMENTATION_STATUS: test={method}',
                              f'INSTRUMENTATION_STATUS_CODE: {code}'])
        lines.append(trace)
        lines.extend(f'INSTRUMENTATION_CODE: {code}' for code in run_codes)
        (self.summary.parent / (failure_class.replace('.', '_') + '.log')).write_text('\n'.join(lines))
        with self.assertRaises(smoke.InstrumentationNotClean) as caught:
            smoke.parse_instrumentation('\n'.join(lines), failure_class)
        entries = [{'class': f'P{i}', 'passed': 1, 'tests': ['t']} for i in range(13)]
        entries.append({'class': failure_class, 'passed': 0, 'error': str(caught.exception),
                        'instrumentation': caught.exception.result})
        if additional_failure:
            entries[0] = {'class': 'F0', 'passed': 0, 'error': 'assertion failure'}
        self.summary.write_text(json.dumps(entries))
        return self.summary.parent / (failure_class.replace('.', '_') + '.host-emulator.log')

    def test_known_media_graphics_failure_retries_and_retains_evidence(self):
        host_window = self.write_media_failure()
        host_window.write_text(COLOR_PAIR * 30)
        output = self.root / 'github-output'
        with patch.dict(os.environ, {'GITHUB_OUTPUT': str(output)}):
            classifier.main(['--started-marker', str(self.marker), '--summary', str(self.summary),
                             '--evidence', str(self.summary.parent)])
        self.assertEqual(output.read_text(), 'retry=true\n')
        self.assertFalse(self.summary.exists())
        self.assertTrue((self.root / 'ui-smoke-attempt-1' / host_window.name).exists())
        self.assertFalse(self.marker.exists())

    def test_host_signature_outside_failed_class_or_single_pair_is_not_enough(self):
        host_window = self.write_media_failure()
        (self.summary.parent / 'emulator-host.log').write_text(COLOR_PAIR * 30)
        self.assertFalse(classifier.classify(self.marker, self.summary, evidence=self.summary.parent)[0])
        (self.summary.parent / 'Another_class.host-emulator.log').write_text(COLOR_PAIR * 30)
        for content in (COLOR_PAIR, COLOR_PAIR.replace('ColorBuffer: 0', 'ColorBuffer: 506') * 30,
                        'invalid color buffer\n' * 30):
            with self.subTest(content=content[:60]):
                host_window.write_text(content)
                self.assertFalse(classifier.classify(self.marker, self.summary, evidence=self.summary.parent)[0])

    def test_unrelated_failure_even_with_host_signature_is_not_retried(self):
        for kwargs in (
                {'failure_class': 'org.example.OtherTest'},
                {'failed_method': classifier.IMAGE_METHOD, 'passed_method': classifier.VIDEO_METHOD},
                {'run_codes': ('0',)},
                {'additional_failure': True}):
            with self.subTest(kwargs=kwargs):
                host_window = self.write_media_failure(**kwargs)
                host_window.write_text(COLOR_PAIR * 30)
                self.assertFalse(classifier.classify(self.marker, self.summary, evidence=self.summary.parent)[0])

    def test_host_errors_cannot_excuse_other_video_failures(self):
        for stack in ('java.lang.AssertionError: wrong palette',
                      'java.lang.IllegalStateException: Media did not decode and display the requested palette '
                      '(dynamic=true): dynamic=true, ready=false, MediaViewerState(loadState=MEDIA_READY, chromeVisible=false)',
                      BLACK_FRAME.replace('ff000000', 'ffff0000', 1)):
            with self.subTest(stack=stack):
                self.write_media_failure(stack=stack).write_text(COLOR_PAIR * 3)
                self.assertFalse(classifier.classify(self.marker, self.summary, evidence=self.summary.parent)[0])

    def test_blank_frame_requires_empty_copy_of_the_same_rendered_surface(self):
        for trace in ('', SURFACE_TRACE.replace('output=33', 'output=34'),
                      SURFACE_TRACE.replace('current={surface=33', 'current={surface=34'),
                      SURFACE_TRACE.replace('result=0', 'result=3'),
                      SURFACE_TRACE.replace('valid=true', 'valid=false'),
                      SURFACE_TRACE.replace('[0,', '[ffec0009,')):
            with self.subTest(trace=trace):
                self.write_media_failure(trace=trace).write_text(COLOR_PAIR * 3)
                self.assertFalse(classifier.classify(self.marker, self.summary, evidence=self.summary.parent)[0])

    def test_missing_structured_result_is_not_retried(self):
        host_window = self.write_media_failure()
        host_window.write_text(COLOR_PAIR * 30)
        entries = json.loads(self.summary.read_text())
        entries[-1].pop('instrumentation')
        self.summary.write_text(json.dumps(entries))
        self.assertFalse(classifier.classify(self.marker, self.summary, evidence=self.summary.parent)[0])

    def test_only_the_media_class_running_is_not_evidence_of_full_suite_failure(self):
        host_window = self.write_media_failure()
        host_window.write_text(COLOR_PAIR * 30)
        entries = json.loads(self.summary.read_text())
        self.summary.write_text(json.dumps(entries[-1:]))
        self.assertFalse(classifier.classify(self.marker, self.summary, evidence=self.summary.parent)[0])

    def test_host_log_window_excludes_earlier_and_later_output(self):
        source = self.root / 'host.log'
        target = self.root / 'window.log'
        source.write_text(COLOR_PAIR * 30)
        start = smoke.emulator_log_offset(source)
        with source.open('a') as stream:
            stream.write('current class only\n')
        end = smoke.emulator_log_offset(source)
        with source.open('a') as stream:
            stream.write(COLOR_PAIR * 30)
        smoke.retain_emulator_log_window(source, start, end, target)
        self.assertEqual(target.read_text(), 'current class only\n')

    def test_missing_or_truncated_host_log_does_not_create_retry_evidence(self):
        source = self.root / 'missing-host.log'
        target = self.root / 'window.log'
        self.assertIsNone(smoke.emulator_log_offset(source))
        smoke.retain_emulator_log_window(source, 0, 100, target)
        self.assertFalse(target.exists())
        source.write_text('shorter')
        smoke.retain_emulator_log_window(source, 0, 100, target)
        self.assertFalse(target.exists())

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
