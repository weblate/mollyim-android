#!/usr/bin/env python3
"""Run the passphrase and key migration tests on an emulator that has a screen lock.

Two of them wait until the device is really locked, and then unlocked again. This watches the log and does that. A
skipped test counts as a failure, because without a screen lock the most important ones skip themselves.

  python3 tooling/upgrade-test/passphrase.py --app app-debug.apk --test app-debug-androidTest.apk [--serial emulator-5554]
"""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import threading
import time

PACKAGE = 'im.collie.app'
RUNNER = f'{PACKAGE}.test/org.thoughtcrime.securesms.testing.SignalTestRunner'
PIN = '4826'
# PassphraseLegacyApiCompatibilityInstrumentationTest is left out: it only applies below API 35.
CLASSES = {
    'PassphraseBasedKdfInstrumentationTest': 5,
    'PassphraseKeyMigrationInstrumentationTest': 18,
    'PassphraseMigrationLockInterruptionInstrumentationTest': 1,
    'UnlockedDeviceRequiredKeyInstrumentationTest': 1,
}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--app', type=Path, required=True)
    parser.add_argument('--test', type=Path, required=True)
    parser.add_argument('--serial')
    parser.add_argument('--output-dir', type=Path, help='keep the raw results here')
    args = parser.parse_args()
    adb = [str(Path(os.environ['ANDROID_HOME']) / 'platform-tools/adb'), *(['-s', args.serial] if args.serial else [])]

    def run(*command, check=True, timeout=300):
        result = subprocess.run([*adb, *map(str, command)], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors='replace', timeout=timeout)
        if check and result.returncode:
            sys.exit(f'FAIL: adb {" ".join(map(str, command[:3]))}:\n{result.stdout[-2000:]}')
        return result.stdout

    def lock(locked):
        if locked:
            run('shell', 'input keyevent POWER')
        else:
            run('shell', f'input keyevent WAKEUP; sleep 1; wm dismiss-keyguard; sleep 1; input text {PIN}; input keyevent ENTER')

    def follow(log):
        for line in log.stdout:
            if 'WAITING_FOR_DEVICE_UNLOCK' in line:
                lock(False)
            elif 'WAITING_FOR_DEVICE_LOCK' in line:
                lock(True)

    if run('shell', 'getprop', 'ro.kernel.qemu').strip() != '1' and 'emulator' not in run('shell', 'getprop', 'ro.build.characteristics'):
        sys.exit('FAIL: this sets a screen lock and deletes the app, so it only runs on an emulator')
    for name in (f'{PACKAGE}.test', PACKAGE):
        run('uninstall', name, check=False)
    run('install', '-g', args.app)
    run('install', args.test)
    run('shell', 'locksettings', 'set-pin', PIN)
    run('logcat', '-c')
    log = subprocess.Popen([*adb, 'logcat', '-v', 'brief'], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, errors='replace')
    threading.Thread(target=follow, args=(log,), daemon=True).start()
    problems = []
    try:
        time.sleep(2)
        lock(False)
        for name, expected in CLASSES.items():
            output = run('shell', 'am', 'instrument', '-w', '-r', '-e', 'class', f'org.thoughtcrime.securesms.crypto.{name}', RUNNER, timeout=900)
            if args.output_dir:
                args.output_dir.mkdir(parents=True, exist_ok=True)
                (args.output_dir / f'{name}.txt').write_text(output)
            codes = re.findall(r'INSTRUMENTATION_STATUS_CODE: (-?\d+)', output)
            passed, other = codes.count('0'), [code for code in codes if code not in ('0', '1')]
            print(f'{name}: {passed} of {expected} passed')
            if passed < expected or other or 'INSTRUMENTATION_CODE: -1' not in output:
                problems.append(name + ':\n' + '\n'.join(re.findall(r'stack=(.*(?:\n(?!INSTRUMENTATION).*){0,6})', output) or [output[-1500:]]))
    finally:
        log.kill()
        run('shell', 'locksettings', 'clear', '--old', PIN, check=False)
        for name in (f'{PACKAGE}.test', PACKAGE):
            run('uninstall', name, check=False)
    if problems:
        sys.exit('FAIL\n' + '\n\n'.join(problems))
    print('PASS')


if __name__ == '__main__':
    main()
