#!/usr/bin/env python3
"""Run the curated per-class API 35 UI instrumentation smoke suite."""
import argparse
import hashlib
import json
import os
from pathlib import Path
from pathlib import PurePosixPath
import re
import shlex
import shutil
import struct
import subprocess
import sys
import time
import zlib

ROOT = Path(__file__).resolve().parents[2]
MANIFEST = ROOT / 'tooling/ci/ui_smoke_manifest.json'
ANIMATION_SETTINGS = ('window_animation_scale', 'transition_animation_scale', 'animator_duration_scale')
CLASS_NAME = re.compile(r'[A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)+')
METHOD_NAME = re.compile(r'[A-Za-z_$][\w$]*')


def parse_selector(value):
    parts = value.split('#')
    if len(parts) not in (1, 2) or not CLASS_NAME.fullmatch(parts[0]):
        raise ValueError('--selector must be a fully qualified class or class#method')
    if len(parts) == 2 and not METHOD_NAME.fullmatch(parts[1]):
        raise ValueError('--selector method must be a simple method name')
    return parts[0], parts[1] if len(parts) == 2 else None


def digest(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(block)
    return h.hexdigest()


def run(argv, *, serial=None, timeout=120, check=True, capture=True):
    command = list(argv)
    if serial and command[0] == 'adb':
        command[1:1] = ['-s', serial]
    return subprocess.run(command, cwd=ROOT, text=True, stdout=subprocess.PIPE if capture else None,
                          stderr=subprocess.STDOUT if capture else None, timeout=timeout, check=check)


class InstrumentationNotClean(ValueError):
    def __init__(self, message, *, starts, passed, failures, skips, run_codes):
        super().__init__(message)
        self.result = {
            'started': [event['test'] for event in starts],
            'passed': [event['test'] for event in passed],
            'failed': [event['test'] for event in failures],
            'skipped': [event['test'] for event in skips],
            'run_codes': run_codes,
        }


def parse_instrumentation(raw, classname):
    status = {}
    events = []
    run_codes = []
    terminal_seen = False
    for line in raw.splitlines():
        if terminal_seen and (line.startswith('INSTRUMENTATION_STATUS:')
                              or line.startswith('INSTRUMENTATION_STATUS_CODE:')
                              or line.startswith('INSTRUMENTATION_CODE:')
                              or line.startswith('INSTRUMENTATION_RESULT:')
                              or line.startswith('INSTRUMENTATION_FAILED:')):
            raise ValueError('instrumentation emitted events after its terminal result')
        kind, sep, value = line.partition(': ')
        if not sep:
            continue
        if kind == 'INSTRUMENTATION_STATUS':
            key, _, item = value.partition('=')
            status[key] = item
        elif kind == 'INSTRUMENTATION_STATUS_CODE':
            if value not in ('1', '0', '-2', '-3', '-4'):
                raise ValueError(f'unexpected instrumentation status code: {value}')
            events.append({'code': value, 'class': status.get('class'), 'test': status.get('test')})
            status.clear()
        elif kind == 'INSTRUMENTATION_CODE':
            run_codes.append(value)
            terminal_seen = True
        elif kind == 'INSTRUMENTATION_FAILED' or line.startswith('INSTRUMENTATION_RESULT: shortMsg='):
            raise ValueError(line)
    if status:
        raise ValueError('instrumentation ended with an incomplete status event')
    starts = [e for e in events if e['code'] == '1']
    ended = [e for e in events if e['code'] != '1']
    failures = [e for e in ended if e['code'] == '-2']
    skips = [e for e in ended if e['code'] in ('-3', '-4')]
    passed = [e for e in ended if e['code'] == '0']
    active = None
    for event in events:
        if event['class'] != classname or not event['test']:
            raise ValueError('instrumentation reported an unexpected class or missing test name')
        if event['code'] == '1':
            if active is not None:
                raise ValueError('instrumentation started another test before ending the current test')
            active = event['test']
        else:
            if active is None or event['test'] != active:
                raise ValueError('instrumentation terminal event did not match its active test')
            active = None
    if active is not None:
        raise ValueError('instrumentation ended without a terminal result for the active test')
    if (not starts or len(starts) != len(ended) or failures or skips or len(passed) != len(starts)
            or len({event['test'] for event in passed}) != len(passed) or run_codes != ['-1']):
        raise InstrumentationNotClean(
            f'instrumentation not clean: started={len(starts)} passed={len(passed)} failures={len(failures)} skips={len(skips)} run_codes={run_codes}',
            starts=starts, passed=passed, failures=failures, skips=skips, run_codes=run_codes,
        )
    return [event['test'] for event in passed]


def manifest_xml(apk, output):
    analyzer = os.environ.get('APKANALYZER')
    if not analyzer:
        sdk = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
        if sdk:
            analyzer = str(Path(sdk) / 'cmdline-tools/latest/bin/apkanalyzer')
    if not analyzer or not Path(analyzer).is_file():
        raise ValueError('apkanalyzer is required to record APK manifest metadata')
    result = subprocess.run([analyzer, 'manifest', 'print', str(apk)], cwd=ROOT, text=True,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=True)
    output.write_text(result.stdout)


def retain_download_screenshots(output, serial=None, *, source='/sdcard/Download', required=()):
    listing = run(['adb', 'shell', 'find', source, '-type', 'f', '-name', '*.png'],
                  serial=serial, timeout=60, check=False)
    if listing.returncode != 0:
        raise ValueError(f'could not list device screenshots: {listing.stdout}')
    paths = sorted(set(line.strip() for line in (listing.stdout or '').splitlines() if line.strip()))
    if len(paths) > 20:
        raise ValueError('device has more than 20 downloadable screenshots')
    prefix = source + '/'
    missing = {prefix + name for name in required}.difference(paths)
    if missing:
        raise ValueError(f'missing device screenshots: {sorted(missing)}')
    destination = output / 'screenshots'
    sizes = {}
    total = 0
    try:
        for path in paths:
            relative = PurePosixPath(path.removeprefix(prefix))
            if not path.startswith(prefix) or '..' in relative.parts or relative.is_absolute():
                raise ValueError('device returned an unsafe screenshot path')
            remote_stat = "stat -c '%s' -- " + shlex.quote(path)
            size = run(['adb', 'shell', remote_stat], serial=serial, timeout=30).stdout.strip()
            if not size.isdigit() or int(size) <= 0 or int(size) > 5 * 1024 * 1024:
                raise ValueError(f'screenshot is empty or larger than 5 MiB: {relative.name}')
            sizes[path] = int(size)
            total += int(size)
            if total > 20 * 1024 * 1024:
                raise ValueError('device screenshots exceed the 20 MiB evidence limit')
        for path, remote_size in sizes.items():
            relative = PurePosixPath(path.removeprefix(prefix))
            target = destination.joinpath(*relative.parts)
            target.parent.mkdir(parents=True, exist_ok=True)
            part = target.with_name(target.name + '.part')
            run(['adb', 'pull', path, str(part)], serial=serial, timeout=60)
            actual_size = part.stat().st_size
            if actual_size != remote_size or actual_size > 5 * 1024 * 1024:
                raise ValueError(f'pulled screenshot size changed or exceeded its limit: {relative.name}')
            validate_png(part)
            part.replace(target)
        print(f'Retained {len(paths)} device screenshots ({total} bytes)')
    except (OSError, ValueError, subprocess.SubprocessError):
        if destination.exists():
            shutil.rmtree(destination)
        raise


def validate_png(path):
    data = path.read_bytes()
    signature = b'\x89PNG\r\n\x1a\n'
    if len(data) < len(signature) or not data.startswith(signature):
        raise ValueError(f'pulled screenshot is not a PNG: {path.name}')
    offset = len(signature)
    saw_header = saw_data = saw_end = False
    while offset + 12 <= len(data):
        length = struct.unpack('>I', data[offset:offset + 4])[0]
        kind = data[offset + 4:offset + 8]
        end = offset + 12 + length
        if end > len(data):
            raise ValueError(f'pulled screenshot has a truncated PNG chunk: {path.name}')
        chunk_data = data[offset + 8:offset + 8 + length]
        expected_crc = struct.unpack('>I', data[offset + 8 + length:end])[0]
        if zlib.crc32(kind + chunk_data) & 0xffffffff != expected_crc:
            raise ValueError(f'pulled screenshot has an invalid PNG checksum: {path.name}')
        if not saw_header:
            if kind != b'IHDR' or length != 13:
                raise ValueError(f'pulled screenshot has no valid PNG header: {path.name}')
            width, height = struct.unpack('>II', chunk_data[:8])
            if width <= 0 or height <= 0:
                raise ValueError(f'pulled screenshot has invalid dimensions: {path.name}')
            saw_header = True
        elif kind == b'IHDR':
            raise ValueError(f'pulled screenshot has a duplicate PNG header: {path.name}')
        if kind == b'IDAT':
            saw_data = True
        if kind == b'IEND':
            if length != 0 or end != len(data):
                raise ValueError(f'pulled screenshot has trailing bytes or invalid PNG end: {path.name}')
            saw_end = True
            break
        offset = end
    if not (saw_header and saw_data and saw_end):
        raise ValueError(f'pulled screenshot is incomplete PNG data: {path.name}')


def emulator_log_offset(path):
    """Snapshot the end of the append-only host log, not guest logcat."""
    if path is not None:
        try:
            return path.stat().st_size
        except OSError:
            pass
    return None


def retain_emulator_log_window(path, start, end, target):
    """Keep only host output emitted during one call to am instrument.

    A missing, empty, truncated or excessively large window cannot authorize a retry.
    The complete host log remains in the evidence directory.
    """
    if start is None or end is None or not 0 < end - start <= 1024 * 1024:
        return
    try:
        with path.open('rb') as stream:
            stream.seek(start)
            data = stream.read(end - start)
        if len(data) == end - start:
            target.write_bytes(data)
    except OSError:
        pass


def execute(args):
    manifest = json.loads(MANIFEST.read_text())
    edition = manifest['editions'][args.edition]
    expected_api = args.expected_api_level or manifest['api_level']
    selector = getattr(args, 'selector', None)
    selected_method = getattr(args, 'method', None)
    if selector:
        if args.classes or selected_method:
            raise ValueError('--selector cannot be combined with --classes or --method')
        selected_class, selected_method = parse_selector(selector)
        classes = [selected_class]
    else:
        classes = args.classes or edition['classes']
    allow_unlisted = getattr(args, 'allow_unlisted_classes', False)
    if len(classes) != len(set(classes)) or any(
            (not re.fullmatch(r'[A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)+', classname)
             if allow_unlisted else classname not in edition['classes']) for classname in classes):
        raise ValueError('--classes must be unique fully qualified classes in the edition manifest')
    if selected_method is not None and (len(classes) != 1 or not METHOD_NAME.fullmatch(selected_method)):
        raise ValueError('--method requires exactly one class and a simple method name')
    output = Path(args.output_dir).resolve()
    output.mkdir(parents=True, exist_ok=True)
    app_apk = Path(args.app_apk or ROOT / edition['app_apk']).resolve()
    test_apk = Path(args.test_apk or ROOT / edition['test_apk']).resolve()
    for apk in (app_apk, test_apk):
        if not apk.is_file():
            raise ValueError(f'missing APK: {apk}')
    apk_names = (edition['app_apk'], edition['test_apk'])
    hashes = {apk_names[0]: digest(app_apk), apk_names[1]: digest(test_apk)}
    (output / 'apk-before.txt').write_text(''.join(f'{sha}  {path}\n' for path, sha in hashes.items()))
    manifest_xml(app_apk, output / 'app-manifest.xml')
    manifest_xml(test_apk, output / 'test-manifest.xml')
    identity_file = getattr(args, 'source_identity_file', None)
    if identity_file:
        identity = Path(identity_file).read_text().splitlines()
        if len(identity) != 2:
            raise ValueError('--source-identity-file must contain a source SHA and Git tree')
        source_sha, source_tree = identity
    else:
        source_sha = getattr(args, 'source_sha', None)
        source_tree = getattr(args, 'source_tree', None)
        if bool(source_sha) != bool(source_tree):
            raise ValueError('--source-sha and --source-tree must be supplied together')
    source = source_sha or run(['git', 'rev-parse', 'HEAD']).stdout.strip()
    tree = source_tree or run(['git', 'rev-parse', 'HEAD^{tree}']).stdout.strip()
    if not re.fullmatch(r'[0-9a-f]{40}', source) or not re.fullmatch(r'[0-9a-f]{40}', tree):
        raise ValueError('source SHA and tree must be full Git object IDs')
    (output / 'source.txt').write_text(f'{source}\n{tree}\n')
    api = run(['adb', 'shell', 'getprop', 'ro.build.version.sdk'], serial=args.serial).stdout.strip()
    fingerprint = run(['adb', 'shell', 'getprop', 'ro.build.fingerprint'], serial=args.serial).stdout.strip()
    (output / 'device-api.txt').write_text(api + '\n')
    (output / 'device-fingerprint.txt').write_text(fingerprint + '\n')
    if api != str(expected_api) or not fingerprint:
        raise ValueError(f'expected API {expected_api}; device reported API {api}')
    animation_scales = {
        setting: run(['adb', 'shell', 'settings', 'get', 'global', setting], serial=args.serial).stdout.strip()
        for setting in ANIMATION_SETTINGS
    }
    (output / 'animations.json').write_text(json.dumps({
        'original': animation_scales,
        'applied_during_tests': {setting: '0' for setting in ANIMATION_SETTINGS},
    }, indent=2) + '\n')
    if not args.skip_install:
        run(['adb', 'install', '-r', '-t', str(app_apk)], serial=args.serial, timeout=180)
        run(['adb', 'install', '-r', '-t', str(test_apk)], serial=args.serial, timeout=180)
    run(['adb', 'shell', 'svc', 'power', 'stayon', 'true'], serial=args.serial)
    run(['adb', 'shell', 'input', 'keyevent', 'KEYCODE_WAKEUP'], serial=args.serial)
    run(['adb', 'shell', 'wm', 'dismiss-keyguard'], serial=args.serial)
    summary = []
    run_failures = []
    animation_restore_failures = []
    host_log = getattr(args, 'emulator_host_log', None)
    failed_host_windows = []
    (output / 'classes.json').write_text(json.dumps(classes, indent=2) + '\n')
    for classname in classes:
        started = time.monotonic()
        log = output / (classname.replace('.', '_') + '.log')
        host_window = log.with_suffix('.host-emulator.log')
        host_window.unlink(missing_ok=True)
        raw = ''
        host_started = host_ended = None
        try:
            for setting in ANIMATION_SETTINGS:
                run(['adb', 'shell', 'settings', 'put', 'global', setting, '0'], serial=args.serial)
            # Every test class, including the first, starts with a fresh application sandbox.
            clear = run(['adb', 'shell', 'pm', 'clear', edition['application_id']],
                        serial=args.serial, timeout=60, check=False)
            if clear.returncode != 0:
                raw = clear.stdout or ''
                raise ValueError(f'pm clear exited {clear.returncode}: {clear.stdout}')
            run(['adb', 'logcat', '-c'], serial=args.serial)
            if getattr(args, 'recover_pixel_launcher_anr', False):
                focus_log = log.with_name(log.stem + '-window-focus.txt')
                run(['bash', 'tooling/ci/recover-pixel-launcher-anr.sh', str(focus_log), args.serial or ''],
                    timeout=20)
            instrumentation_args = edition.get('instrumentation_args', {}).get(classname, {})
            expected_tests = None if allow_unlisted else edition['methods'].get(classname)
            if selected_method:
                expected_tests = [selected_method]
            runner_class = classname
            if selected_method or (not allow_unlisted and classname in edition.get('method_filtered_classes', ())):
                if not expected_tests:
                    raise ValueError(f'no test methods configured for {classname}')
                runner_class = ','.join(f'{classname}#{method}' for method in expected_tests)
            command = ['adb', 'shell', 'am', 'instrument', '-w', '-r', '-e', 'class', shlex.quote(runner_class)]
            for key, value in sorted(instrumentation_args.items()):
                command.extend(['-e', key, value])
            command.append(f'{edition["test_application_id"]}/{edition["runner"]}')
            host_started = emulator_log_offset(host_log)
            result = run(command, serial=args.serial, timeout=600, check=False)
            if result.returncode == 0:
                host_ended = emulator_log_offset(host_log)
            raw = result.stdout or ''
            log.write_text(raw)
            passing_tests = parse_instrumentation(result.stdout or '', classname)
            if expected_tests is not None and sorted(passing_tests) != sorted(expected_tests):
                raise ValueError(f'expected test methods {expected_tests}; observed {passing_tests}')
            if result.returncode != 0:
                raise ValueError(f'adb exited {result.returncode}')
            if instrumentation_args.get('remoteRecoveryProof') == 'true':
                proof_dir = f'/sdcard/Android/data/{edition["application_id"]}/files/remote-recovery-proof'
                required = {
                    'damagedSettingsOfferConfirmedRemovalWithoutEnablingPairing': 'repair.png',
                    'newPairingShowsOutstandingEarlierPairing': 'earlier-pairing.png',
                    'unavailableEvidenceDoesNotOfferRemovalOrPairing': 'unavailable.png',
                    'pendingEraseRequiresConfirmationToCancel': 'pending.png',
                }
                images = [required[method] for method in passing_tests if method in required]
                if images:
                    retain_download_screenshots(
                        output / 'remote-recovery-proof', args.serial, source=proof_dir, required=images,
                    )
            if instrumentation_args.get('voiceNotePauseProof') == 'true':
                # The next class clears the app sandbox, including external app files.
                proof_dir = f'/sdcard/Android/data/{edition["application_id"]}/files/voice-note-pause-proof'
                retain_download_screenshots(
                    output / 'voice-note-pause-proof', args.serial, source=proof_dir,
                    required=('01-recording-active-locked.png', '02-recording-paused-badge.png'),
                )
            elapsed = round(time.monotonic() - started, 3)
            summary.append({'class': classname, 'passed': len(passing_tests), 'tests': passing_tests, 'seconds': elapsed})
            print(f'PASS {classname}: {len(passing_tests)} tests in {elapsed:.3f}s')
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            error_output = getattr(error, 'stdout', None)
            if error_output is not None:
                raw = error_output.decode(errors='replace') if isinstance(error_output, bytes) else error_output
            log.write_text(raw)
            elapsed = round(time.monotonic() - started, 3)
            run_failures.append(f'{classname}: {error}')
            if host_started is not None and host_ended is not None:
                failed_host_windows.append((host_window, host_started, host_ended))
            entry = {'class': classname, 'passed': 0, 'seconds': elapsed, 'error': str(error)}
            if isinstance(error, InstrumentationNotClean):
                entry['instrumentation'] = error.result
            summary.append(entry)
            try:
                diagnostics = run(['adb', 'logcat', '-b', 'all', '-d', '-t', '8000', '-v', 'threadtime'],
                                  serial=args.serial, check=False, timeout=60)
                (output / (classname.replace('.', '_') + '.logcat.txt')).write_text(diagnostics.stdout or '')
            except (OSError, subprocess.SubprocessError):
                pass
            print(f'FAIL {classname}: {error}', file=sys.stderr)
        finally:
            for setting, value in animation_scales.items():
                command = (['adb', 'shell', 'settings', 'delete', 'global', setting]
                           if value in ('', 'null')
                           else ['adb', 'shell', 'settings', 'put', 'global', setting, value])
                try:
                    restored = run(command, serial=args.serial, check=False)
                    if restored.returncode != 0:
                        animation_restore_failures.append(f'{setting}: adb exited {restored.returncode}')
                except (OSError, subprocess.SubprocessError) as error:
                    animation_restore_failures.append(f'{setting}: {error}')
    if getattr(args, 'retain_screenshots', False) or os.environ.get('RETAIN_SCREENSHOTS') == 'true':
        try:
            if selector and selected_class == 'org.thoughtcrime.securesms.main.setup.NotificationPrivacySetupDeviceTest':
                # This selector runs alone. Its fresh app sandbox still holds only this edition's captures.
                source = f'/sdcard/Android/data/{edition["application_id"]}/files/screenshots/setup_notification_privacy'
                required = ['01_finish_setup_todo.png', '02_notification_privacy_picker.png', '04_finish_setup_done.png']
                if args.edition == 'beta':
                    required.append('03_notification_privacy_picker_message_only.png')
                retain_download_screenshots(output / f'{args.edition}-notification-privacy', args.serial,
                                            source=source, required=required)
            else:
                retain_download_screenshots(output, args.serial)
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            run_failures.append(f'screenshot retention failed: {error}')
    if animation_restore_failures:
        run_failures.append('could not restore device animation settings: ' + '; '.join(animation_restore_failures))
    # Do not create class-scoped retry evidence if there were any additional failures,
    # including screenshot retention and animation-setting restore failures.
    if len(run_failures) == 1 and len(failed_host_windows) == 1:
        target, start, end = failed_host_windows[0]
        retain_emulator_log_window(host_log, start, end, target)
    (output / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
    after = {apk_names[0]: digest(app_apk), apk_names[1]: digest(test_apk)}
    (output / 'apk-after.txt').write_text(''.join(f'{sha}  {path}\n' for path, sha in after.items()))
    (output / 'exit-code.txt').write_text(('1' if run_failures else '0') + '\n')
    if run_failures:
        raise ValueError('; '.join(run_failures))
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--edition', required=True, choices=('stable', 'beta'))
    parser.add_argument('--app-apk')
    parser.add_argument('--test-apk')
    parser.add_argument('--serial')
    parser.add_argument('--recover-pixel-launcher-anr', action='store_true',
                        help='Clear a focused Pixel Launcher ANR before each hosted emulator test class')
    parser.add_argument('--output-dir', default='build/ui-smoke')
    parser.add_argument('--emulator-host-log', type=Path,
                        help='append-only host emulator stdout/stderr for scoped failure evidence')
    parser.add_argument('--classes', nargs='+')
    parser.add_argument('--selector', help='one fully qualified class or class#method')
    parser.add_argument('--allow-unlisted-classes', action='store_true',
                        help='allow any fully qualified class and bypass the manifest method list')
    parser.add_argument('--expected-api-level', type=int)
    parser.add_argument('--source-sha', help='record the Git SHA proven for the supplied APKs')
    parser.add_argument('--source-tree', help='record the Git tree proven for the supplied APKs')
    parser.add_argument('--source-identity-file', help='read the source SHA and tree from a two-line file')
    parser.add_argument('--skip-install', action='store_true')
    parser.add_argument('--retain-screenshots', action='store_true',
                        help='copy at most 20 MiB of PNGs from the selected test or the emulator Download directory')
    args = parser.parse_args(argv)
    try:
        return execute(args)
    except (OSError, ValueError, KeyError, subprocess.SubprocessError, json.JSONDecodeError) as error:
        print(f'UI smoke failed: {error}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
