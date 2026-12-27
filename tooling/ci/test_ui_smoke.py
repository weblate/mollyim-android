"""Unit tests for the API 35 UI smoke runner and evidence validator."""
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import struct
import unittest
from unittest import mock
import zlib
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


runner = load('run_ui_smoke', HERE / 'run_ui_smoke.py')
validator = load('check_ui_smoke_results', HERE.parents[1] / '.github/scripts/check-ui-smoke-results.py')

NAVIGATION_CLASS = 'org.thoughtcrime.securesms.components.settings.app.AppSettingsNavigationDeviceTest'
PRIVACY_CLASS = 'org.thoughtcrime.securesms.main.setup.NotificationPrivacySetupDeviceTest'
PHONE_NAVIGATION_METHODS = [
    'settingsHomeOpensAppearanceAndBackMatchesLayout',
    'navigationOpensNotificationsStorageAndLinkedDevices',
    'callsOpensFromSettingsAfterBackingOutOfNotifications',
    'deletedMessageCleanupIsBetaOnlyAndPersists',
]
TABLET_NAVIGATION_METHOD = 'splitPaneHomeSelectionFollowsSectionChange'


def good_log(classname):
    return good_class_log(classname, ['case'])


def good_class_log(classname, methods):
    log = ''
    for method in methods:
        log += (f'INSTRUMENTATION_STATUS: class={classname}\nINSTRUMENTATION_STATUS: test={method}\n'
                'INSTRUMENTATION_STATUS_CODE: 1\n'
                f'INSTRUMENTATION_STATUS: class={classname}\nINSTRUMENTATION_STATUS: test={method}\n'
                'INSTRUMENTATION_STATUS_CODE: 0\n')
    return log + 'INSTRUMENTATION_CODE: -1\n'


def tiny_png():
    def chunk(kind, data):
        return (struct.pack('>I', len(data)) + kind + data
                + struct.pack('>I', zlib.crc32(kind + data) & 0xffffffff))
    header = struct.pack('>IIBBBBB', 1, 1, 8, 2, 0, 0, 0)
    pixels = zlib.compress(b'\x00\x00\x00\x00')
    return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', header) + chunk(b'IDAT', pixels) + chunk(b'IEND', b'')


class RunnerTests(unittest.TestCase):
    def test_one_pass_is_required_and_counted(self):
        name = 'sample.Test'
        self.assertEqual(runner.parse_instrumentation(good_log(name), name), ['case'])

    def test_unlisted_fully_qualified_class_still_requires_exact_reporter_pairing(self):
        name = 'org.example.FeatureInstrumentationTest'
        self.assertEqual(runner.parse_instrumentation(good_class_log(name, ['doesTheFeatureWork']), name),
                         ['doesTheFeatureWork'])
        mismatched = good_class_log(name, ['doesTheFeatureWork']).replace(
            'INSTRUMENTATION_STATUS: test=doesTheFeatureWork',
            'INSTRUMENTATION_STATUS: test=other', 1)
        with self.assertRaisesRegex(ValueError, 'terminal event'):
            runner.parse_instrumentation(mismatched, name)

    def test_selector_accepts_class_or_exact_method(self):
        self.assertEqual(runner.parse_selector('org.example.FeatureTest'), ('org.example.FeatureTest', None))
        self.assertEqual(runner.parse_selector('org.example.FeatureTest#featureWorks'),
                         ('org.example.FeatureTest', 'featureWorks'))
        for invalid in ('FeatureTest#method', 'org.example.FeatureTest#', 'org.example.FeatureTest#one#two'):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                runner.parse_selector(invalid)

    def test_zero_tests_fails(self):
        with self.assertRaises(ValueError):
            runner.parse_instrumentation('INSTRUMENTATION_CODE: -1\n', 'sample.Test')

    def test_failure_skip_crash_and_wrong_class_fail(self):
        name = 'sample.Test'
        for raw in (
            good_log(name).replace('STATUS_CODE: 0', 'STATUS_CODE: -2'),
            good_log(name).replace('STATUS_CODE: 0', 'STATUS_CODE: -3'),
            good_log(name).replace('STATUS_CODE: 0', 'STATUS_CODE: -1'),
            good_log(name).replace('STATUS_CODE: 0', 'STATUS_CODE: 8'),
            good_log(name).replace('INSTRUMENTATION_CODE: -1', 'INSTRUMENTATION_FAILED: crashed'),
            good_log(name) + 'INSTRUMENTATION_CODE: -1\n',
            good_log(name) + 'INSTRUMENTATION_STATUS: class=sample.Test\nINSTRUMENTATION_STATUS: test=extra\nINSTRUMENTATION_STATUS_CODE: 1\n',
            good_log(name) + 'INSTRUMENTATION_STATUS: class=sample.Test\nINSTRUMENTATION_STATUS: test=extra\nINSTRUMENTATION_STATUS_CODE: 0\n',
            good_log(name).replace('INSTRUMENTATION_STATUS_CODE: 0\n', ''),
            good_log(name) + 'INSTRUMENTATION_STATUS: class=sample.Test\nINSTRUMENTATION_STATUS: test=incomplete\n',
            good_log(name).replace('class=sample.Test', 'class=sample.Other'),
        ):
            with self.subTest(raw=raw), self.assertRaises(ValueError):
                runner.parse_instrumentation(raw, name)

    @mock.patch.object(runner.subprocess, 'run')
    def test_adb_command_uses_requested_serial(self, subprocess_run):
        runner.run(['adb', 'shell', 'getprop'], serial='emulator-5560')
        self.assertEqual(subprocess_run.call_args.args[0], ['adb', '-s', 'emulator-5560', 'shell', 'getprop'])

    def test_retains_only_bounded_download_screenshots(self):
        with tempfile.TemporaryDirectory() as temporary:
            output = Path(temporary)
            screenshot = '/sdcard/Download/collie-release-notes/release.png'

            def fake_run(argv, **kwargs):
                if 'find' in argv:
                    return runner.subprocess.CompletedProcess(argv, 0, screenshot + '\n')
                if argv[:2] == ['adb', 'shell'] and argv[2].startswith("stat -c '%s' -- "):
                    self.assertIn('/sdcard/Download/', argv[2])
                    return runner.subprocess.CompletedProcess(argv, 0, str(len(tiny_png())) + '\n')
                if 'pull' in argv:
                    Path(argv[-1]).write_bytes(tiny_png())
                    return runner.subprocess.CompletedProcess(argv, 0, '')
                self.fail(f'unexpected adb command: {argv}')

            with mock.patch.object(runner, 'run', side_effect=fake_run):
                runner.retain_download_screenshots(output)
            self.assertEqual((output / 'screenshots/collie-release-notes/release.png').read_bytes(), tiny_png())

    def test_bad_or_oversized_download_screenshot_is_removed(self):
        for remote_size, content in ((6 * 1024 * 1024, b''), (len(b'not png'), b'not png')):
            with self.subTest(remote_size=remote_size), tempfile.TemporaryDirectory() as temporary:
                output = Path(temporary)
                screenshot = '/sdcard/Download/bad.png'

                def fake_run(argv, **kwargs):
                    if 'find' in argv:
                        return runner.subprocess.CompletedProcess(argv, 0, screenshot + '\n')
                    if argv[:2] == ['adb', 'shell'] and argv[2].startswith("stat -c '%s' -- "):
                        return runner.subprocess.CompletedProcess(argv, 0, str(remote_size) + '\n')
                    if 'pull' in argv:
                        Path(argv[-1]).write_bytes(content)
                        return runner.subprocess.CompletedProcess(argv, 0, '')
                    self.fail(f'unexpected adb command: {argv}')

                with mock.patch.object(runner, 'run', side_effect=fake_run):
                    with self.assertRaises(ValueError):
                        runner.retain_download_screenshots(output)
                self.assertFalse((output / 'screenshots').exists())

    def test_execute_reads_both_manifests_and_records_clean_subsets(self):
        manifest = json.loads(runner.MANIFEST.read_text())
        selections = (
            ('stable', 'org.thoughtcrime.securesms.apkupdate.CollieUpdateSettingsTest',
             'methodAddedAfterProducerBuild', True),
            ('beta', 'org.thoughtcrime.securesms.components.settings.app.StoriesSettingsNavigationTest', None, False),
            ('stable', 'org.example.FeatureInstrumentationTest', 'featureWorks', True),
            ('stable', 'org.example.Outer$InnerInstrumentationTest', 'featureWorks', True),
            ('stable', 'org.thoughtcrime.securesms.apkupdate.CollieUpdateSettingsTest', None, True),
            ('stable', NAVIGATION_CLASS, None, False),
            ('beta', NAVIGATION_CLASS, None, False),
            ('stable', NAVIGATION_CLASS, None, True),
            ('stable', NAVIGATION_CLASS, TABLET_NAVIGATION_METHOD, False),
            ('stable', PRIVACY_CLASS, None, True),
            ('beta', PRIVACY_CLASS, 'pickNotificationPrivacyFromFinishSetupInlineSheet', True),
        )
        for edition, classname, method, allow_unlisted in selections:
            config = manifest['editions'][edition]
            methods = config['methods'].get(classname, ['featureWorks'])
            reported_methods = [method] if method else (['newMethodOne', 'newMethodTwo'] if allow_unlisted else methods)
            with tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                app_apk = root / 'app.apk'
                test_apk = root / 'test.apk'
                app_apk.write_bytes(b'app')
                test_apk.write_bytes(b'test')
                output = root / 'evidence'
                calls = []

                def fake_run(argv, **kwargs):
                    calls.append(argv)
                    if argv[:2] == ['git', 'rev-parse']:
                        value = 'a' * 40 if argv[-1] == 'HEAD' else 'b' * 40
                        return runner.subprocess.CompletedProcess(argv, 0, value + '\n')
                    if argv[:4] == ['adb', 'shell', 'getprop', 'ro.build.version.sdk']:
                        return runner.subprocess.CompletedProcess(argv, 0, '35\n')
                    if argv[:4] == ['adb', 'shell', 'getprop', 'ro.build.fingerprint']:
                        return runner.subprocess.CompletedProcess(argv, 0, 'google/sdk_gphone64_x86_64\n')
                    if 'am' in argv and 'instrument' in argv:
                        return runner.subprocess.CompletedProcess(argv, 0, good_class_log(classname, reported_methods))
                    return runner.subprocess.CompletedProcess(argv, 0, '')

                def fake_manifest(apk, destination):
                    destination.write_text('<manifest/>')

                selector = None
                if method:
                    selector = f'{classname}#{method}'
                elif allow_unlisted:
                    selector = classname
                args = runner.argparse.Namespace(
                    edition=edition, expected_api_level=None, classes=None if selector else [classname],
                    selector=selector, output_dir=output,
                    app_apk=app_apk, test_apk=test_apk, serial='emulator-5560', skip_install=False,
                    allow_unlisted_classes=allow_unlisted,
                    retain_screenshots=classname == PRIVACY_CLASS,
                    recover_pixel_launcher_anr=True)
                with mock.patch.object(runner, 'run', side_effect=fake_run), \
                        mock.patch.object(runner, 'retain_download_screenshots') as retain, \
                        mock.patch.object(runner, 'manifest_xml', side_effect=fake_manifest):
                    self.assertEqual(runner.execute(args), 0)
                if classname == PRIVACY_CLASS:
                    retain.assert_called_once()
                    self.assertEqual(retain.call_args.args, (output.resolve() / f'{edition}-notification-privacy', args.serial))
                    self.assertEqual(retain.call_args.kwargs.get('source'),
                                     f'/sdcard/Android/data/{config["application_id"]}/files/screenshots/setup_notification_privacy')
                    self.assertIn('02_notification_privacy_picker.png', retain.call_args.kwargs['required'])
                    self.assertEqual('03_notification_privacy_picker_message_only.png' in retain.call_args.kwargs['required'],
                                     edition == 'beta')

                instrumentation = next(call for call in calls if 'instrument' in call)
                guard = next(call for call in calls if 'tooling/ci/recover-pixel-launcher-anr.sh' in call)
                self.assertEqual(guard[-1], 'emulator-5560')
                self.assertLess(calls.index(['adb', 'logcat', '-c']), calls.index(guard))
                self.assertEqual(calls.index(guard) + 1, calls.index(instrumentation))
                expected_runner = f'{config["test_application_id"]}/{config["runner"]}'
                self.assertIn(expected_runner, instrumentation)
                expected_selector = classname
                if method:
                    expected_selector = f'{classname}#{method}'
                elif classname == NAVIGATION_CLASS and not allow_unlisted:
                    expected_selector = ','.join(f'{classname}#{name}' for name in PHONE_NAVIGATION_METHODS)
                self.assertEqual(instrumentation[instrumentation.index('class') + 1],
                                 runner.shlex.quote(expected_selector))
                if classname in config.get('instrumentation_args', {}):
                    self.assertIn('collieTestStopLauncher', instrumentation)
                elif edition == 'stable':
                    self.assertNotIn('collieTestStopLauncher', instrumentation)
                self.assertEqual(json.loads((output / 'classes.json').read_text()), [classname])
                summary = json.loads((output / 'summary.json').read_text())
                self.assertEqual(summary[0]['passed'], len(reported_methods))
                self.assertEqual((output / 'exit-code.txt').read_text(), '0\n')

    def test_execute_records_data_clear_failure_as_nonzero_evidence(self):
        manifest = json.loads(runner.MANIFEST.read_text())
        config = manifest['editions']['stable']
        classname = config['classes'][0]
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            app_apk = root / 'app.apk'
            test_apk = root / 'test.apk'
            app_apk.write_bytes(b'app')
            test_apk.write_bytes(b'test')
            output = root / 'evidence'

            def fake_run(argv, **kwargs):
                if argv[:2] == ['git', 'rev-parse']:
                    value = 'a' * 40 if argv[-1] == 'HEAD' else 'b' * 40
                    return runner.subprocess.CompletedProcess(argv, 0, value + '\n')
                if argv[:4] == ['adb', 'shell', 'getprop', 'ro.build.version.sdk']:
                    return runner.subprocess.CompletedProcess(argv, 0, '35\n')
                if argv[:4] == ['adb', 'shell', 'getprop', 'ro.build.fingerprint']:
                    return runner.subprocess.CompletedProcess(argv, 0, 'google/sdk_gphone64_x86_64\n')
                if 'pm' in argv and 'clear' in argv:
                    return runner.subprocess.CompletedProcess(argv, 1, 'device disconnected\n')
                return runner.subprocess.CompletedProcess(argv, 0, '')

            args = runner.argparse.Namespace(
                edition='stable', expected_api_level=None, classes=[classname], output_dir=output,
                app_apk=app_apk, test_apk=test_apk, serial='emulator-5560', skip_install=False)
            with mock.patch.object(runner, 'run', side_effect=fake_run), \
                    mock.patch.object(runner, 'manifest_xml', side_effect=lambda apk, dest: dest.write_text('<manifest/>')):
                with contextlib.redirect_stderr(io.StringIO()):
                    with self.assertRaises(ValueError):
                        runner.execute(args)
            self.assertEqual((output / 'exit-code.txt').read_text(), '1\n')
            self.assertIn('pm clear exited 1', json.loads((output / 'summary.json').read_text())[0]['error'])


class FocusedAnrRecoveryTests(unittest.TestCase):
    def test_clears_only_the_focused_google_app_anr(self):
        for focused, stopped in (
            ('com.google.android.apps.nexuslauncher', True),
            ('com.google.android.googlesdksetup', True),
            ('im.collie.app', False),
        ):
            with self.subTest(focused=focused), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                adb = root / 'adb'
                adb.write_text('#!/bin/sh\n'
                               'echo "$*" >> "$ADB_CALLS"\n'
                               'echo "  mCurrentFocus=Window{1 u0 Application Not Responding: $ANR_PACKAGE}"\n')
                adb.chmod(0o755)
                env = dict(os.environ, PATH=f'{root}{os.pathsep}{os.environ["PATH"]}',
                           ADB_CALLS=str(root / 'calls'), ANR_PACKAGE=focused)
                subprocess.run(['bash', str(HERE / 'recover-pixel-launcher-anr.sh'), str(root / 'focus.txt')],
                               env=env, check=True)
                force_stops = [line for line in (root / 'calls').read_text().splitlines() if 'force-stop' in line]
                self.assertEqual(force_stops, [f'shell am force-stop {focused}'] if stopped else [])


class ValidatorTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.config = json.loads(validator.MANIFEST.read_text())['editions']['stable']
        self.expected_sha = 'a' * 40
        (self.root / 'source.txt').write_text(self.expected_sha + '\n' + 'b' * 40 + '\n')
        (self.root / 'exit-code.txt').write_text('0\n')
        (self.root / 'device-api.txt').write_text('35\n')
        (self.root / 'device-fingerprint.txt').write_text('test/device\n')
        (self.root / 'animations.json').write_text(json.dumps({
            'original': {'window_animation_scale': '1', 'transition_animation_scale': '1', 'animator_duration_scale': '1'},
            'applied_during_tests': {'window_animation_scale': '0', 'transition_animation_scale': '0', 'animator_duration_scale': '0'},
        }))
        (self.root / 'app-manifest.xml').write_text(f'<manifest package="{self.config["application_id"]}"/>')
        (self.root / 'test-manifest.xml').write_text(
            f'<manifest package="{self.config["test_application_id"]}"><instrumentation '
            f'android:name="{self.config["runner"]}" android:targetPackage="{self.config["application_id"]}" '
            'xmlns:android="http://schemas.android.com/apk/res/android"/></manifest>')
        hashes = f'{'1' * 64}  {self.config["app_apk"]}\n{'2' * 64}  {self.config["test_apk"]}\n'
        (self.root / 'apk-before.txt').write_text(hashes)
        (self.root / 'apk-after.txt').write_text(hashes)
        (self.root / 'classes.json').write_text(json.dumps(self.config['classes']))
        summary = []
        for classname in self.config['classes']:
            methods = self.config['methods'][classname]
            (self.root / (classname.replace('.', '_') + '.log')).write_text(good_class_log(classname, methods))
            summary.append({'class': classname, 'passed': len(methods), 'tests': methods, 'seconds': 0.1})
        (self.root / 'summary.json').write_text(json.dumps(summary))

    def tearDown(self):
        self.temp.cleanup()

    def check(self):
        validator.check(self.root, 'stable', self.expected_sha)

    def test_happy_path_stable_and_beta(self):
        self.check()
        beta = json.loads(validator.MANIFEST.read_text())['editions']['beta']
        # A beta fixture proves the identity validator selects the other manifest entry.
        (self.root / 'app-manifest.xml').write_text(f'<manifest package="{beta["application_id"]}"/>')
        (self.root / 'test-manifest.xml').write_text(
            f'<manifest package="{beta["test_application_id"]}"><instrumentation '
            f'android:name="{beta["runner"]}" android:targetPackage="{beta["application_id"]}" '
            'xmlns:android="http://schemas.android.com/apk/res/android"/></manifest>')
        (self.root / 'apk-before.txt').write_text(f'{'1' * 64}  {beta["app_apk"]}\n{'2' * 64}  {beta["test_apk"]}\n')
        (self.root / 'apk-after.txt').write_text((self.root / 'apk-before.txt').read_text())
        (self.root / 'classes.json').write_text(json.dumps(beta['classes']))
        (self.root / 'summary.json').write_text(json.dumps([
            {'class': name, 'passed': len(beta['methods'][name]), 'tests': beta['methods'][name], 'seconds': 0.1}
            for name in beta['classes']]))
        for name in beta['classes']:
            (self.root / (name.replace('.', '_') + '.log')).write_text(good_class_log(name, beta['methods'][name]))
        validator.check(self.root, 'beta', self.expected_sha)

    def test_selected_class_is_accepted_as_exact_manifest_subset(self):
        classname = NAVIGATION_CLASS
        log = self.root / (classname.replace('.', '_') + '.log')
        for item in self.root.iterdir():
            if item.is_file() and item.name.endswith('.log') and item != log:
                item.unlink()
        (self.root / 'classes.json').write_text(json.dumps([classname]))
        methods = PHONE_NAVIGATION_METHODS
        (self.root / 'summary.json').write_text(json.dumps([
            {'class': classname, 'passed': len(methods), 'tests': methods, 'seconds': 0.1}
        ]))
        validator.check(self.root, 'stable', self.expected_sha, selected_class=classname)
        with self.assertRaisesRegex(ValueError, 'selected edition manifest classes'):
            validator.check(self.root, 'stable', self.expected_sha, selected_class='sample.Unknown')
        methods = [*methods, TABLET_NAVIGATION_METHOD]
        log.write_text(good_class_log(classname, methods))
        (self.root / 'summary.json').write_text(json.dumps([
            {'class': classname, 'passed': len(methods), 'tests': methods, 'seconds': 0.1}
        ]))
        with self.assertRaisesRegex(ValueError, 'failed, skipped'):
            validator.check(self.root, 'stable', self.expected_sha, selected_class=classname)

    def test_unlisted_fully_qualified_class_uses_exact_reporter_results(self):
        classname = 'org.example.FeatureInstrumentationTest'
        methods = ['doesTheFeatureWork']
        (self.root / 'classes.json').write_text(json.dumps([classname]))
        (self.root / 'summary.json').write_text(json.dumps([
            {'class': classname, 'passed': len(methods), 'tests': methods, 'seconds': 0.1}
        ]))
        (self.root / (classname.replace('.', '_') + '.log')).write_text(good_class_log(classname, methods))
        validator.check(self.root, 'stable', self.expected_sha, selected_class=classname,
                        selected_method=methods[0])
        with self.assertRaises(ValueError):
            validator.check(self.root, 'stable', self.expected_sha, selected_class=classname,
                            selected_method='differentMethod')

    def test_hosted_opt_in_accepts_method_drift_but_requires_exact_selected_method(self):
        classname = self.config['classes'][0]
        updated = ['methodAddedAfterProducerBuild']
        (self.root / 'classes.json').write_text(json.dumps([classname]))
        (self.root / 'summary.json').write_text(json.dumps([
            {'class': classname, 'passed': 1, 'tests': updated, 'seconds': 0.1}
        ]))
        (self.root / (classname.replace('.', '_') + '.log')).write_text(good_class_log(classname, updated))
        validator.check(self.root, 'stable', self.expected_sha, selected_class=classname,
                        selected_method=updated[0])
        extra_methods = ['methodAddedAfterProducerBuild', 'secondNewProducerMethod']
        (self.root / 'summary.json').write_text(json.dumps([
            {'class': classname, 'passed': 2, 'tests': extra_methods, 'seconds': 0.1}
        ]))
        (self.root / (classname.replace('.', '_') + '.log')).write_text(good_class_log(classname, extra_methods))
        with self.assertRaisesRegex(ValueError, 'failed, skipped'):
            validator.check(self.root, 'stable', self.expected_sha, selected_class=classname)
        validator.check(self.root, 'stable', self.expected_sha, selected_class=classname,
                        allow_unlisted_methods=True)

    def test_rejects_missing_class_skipped_failed_zero_tests_and_crash(self):
        original = json.loads((self.root / 'summary.json').read_text())
        cases = [original[:-1], [dict(original[0], passed=0)], [dict(original[0], passed=1, error='skip')],
                 [dict(original[0], tests=['wrong-method'])]]
        for summary in cases:
            (self.root / 'summary.json').write_text(json.dumps(summary))
            with self.assertRaises(ValueError): self.check()
        classname = self.config['classes'][0]
        log = self.root / (classname.replace('.', '_') + '.log')
        good = log.read_text()
        for bad in (good.replace('STATUS_CODE: 0', 'STATUS_CODE: -3'),
                    good.replace('STATUS_CODE: 0', 'STATUS_CODE: -2'),
                    good.replace('STATUS_CODE: 0', 'STATUS_CODE: -1'),
                    good + 'INSTRUMENTATION_RESULT: shortMsg=crash\n'):
            log.write_text(bad)
            (self.root / 'summary.json').write_text(json.dumps(original))
            with self.assertRaises(ValueError): self.check()
        log.write_text(good)

    def test_rejects_wrong_identity_hash_and_api(self):
        (self.root / 'device-api.txt').write_text('34\n')
        with self.assertRaises(ValueError): self.check()
        (self.root / 'device-api.txt').write_text('35\n')
        (self.root / 'test-manifest.xml').write_text('<manifest package="wrong"/>')
        with self.assertRaises(ValueError): self.check()
        (self.root / 'test-manifest.xml').write_text(
            f'<manifest package="{self.config["test_application_id"]}"><instrumentation '
            f'android:name="wrong.Runner" android:targetPackage="{self.config["application_id"]}" '
            'xmlns:android="http://schemas.android.com/apk/res/android"/></manifest>')
        with self.assertRaises(ValueError): self.check()
        (self.root / 'test-manifest.xml').write_text(
            f'<manifest package="{self.config["test_application_id"]}"><instrumentation '
            f'android:name="{self.config["runner"]}" android:targetPackage="{self.config["application_id"]}" '
            'xmlns:android="http://schemas.android.com/apk/res/android"/></manifest>')
        (self.root / 'source.txt').write_text('c' * 40 + '\n' + 'b' * 40 + '\n')
        with self.assertRaises(ValueError): self.check()
        (self.root / 'source.txt').write_text(self.expected_sha + '\n' + 'b' * 40 + '\n')
        (self.root / 'apk-after.txt').write_text((self.root / 'apk-after.txt').read_text().replace('1' * 64, '3' * 64))
        with self.assertRaises(ValueError): self.check()

    def test_rejects_animation_scales_left_enabled_during_tests(self):
        (self.root / 'animations.json').write_text(json.dumps({
            'original': {'window_animation_scale': '1'},
            'applied_during_tests': {'window_animation_scale': '1'},
        }))
        with self.assertRaises(ValueError):
            self.check()


if __name__ == '__main__':
    unittest.main()
