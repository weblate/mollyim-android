#!/usr/bin/env python3
"""Let Android's monkey explore a registered Collie for a fixed time, and check that nothing broke.

MonkeyExplorationTest registers a test account against a fake server, fills chats, then runs monkey in rounds of
400 events. It fails on a crash, a frozen screen, a screen with the wrong palette, or a damaged database. The device
network is turned off first so that nothing monkey types or opens reaches a real server.

  python3 tooling/explore/monkey.py --app app-debug.apk --test app-debug-androidTest.apk --minutes 20 --seed 7 \\
      [--serial emulator-5554] [--output-dir DIR]

The same seed gives monkey the same events, so a failure is worth rerunning with its seed first. Screens load at
different speeds, so it may not repeat exactly. Use a disposable emulator: this removes Collie and its data.
"""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys

PACKAGE = 'im.collie.app'
RUNNER = f'{PACKAGE}.test/org.thoughtcrime.securesms.testing.SignalTestRunner'
TEST = 'org.thoughtcrime.securesms.explore.MonkeyExplorationTest'


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--app', type=Path, required=True)
    parser.add_argument('--test', type=Path, required=True)
    parser.add_argument('--minutes', type=int, default=20)
    parser.add_argument('--seed', type=int, required=True)
    parser.add_argument('--serial')
    parser.add_argument('--output-dir', type=Path, help='keep the device log and the report here')
    args = parser.parse_args()
    adb = [str(Path(os.environ['ANDROID_HOME']) / 'platform-tools/adb'), *(['-s', args.serial] if args.serial else [])]

    def run(*command, check=True, timeout=300):
        result = subprocess.run([*adb, *map(str, command)], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors='replace', timeout=timeout)
        if check and result.returncode:
            sys.exit(f'FAIL: adb {command[0]} failed:\n{result.stdout[-3000:]}')
        return result.stdout

    if run('shell', 'getprop', 'ro.kernel.qemu').strip() != '1' and 'emulator' not in run('shell', 'getprop', 'ro.build.characteristics'):
        sys.exit('FAIL: this deletes Collie and its data, so it only runs on an emulator')
    for name in (f'{PACKAGE}.test', PACKAGE):
        run('uninstall', name, check=False)
    run('shell', 'svc', 'wifi', 'disable')
    run('shell', 'svc', 'data', 'disable')
    run('install', '-g', args.app)
    run('install', '-g', args.test)
    run('logcat', '-c')

    print(f'Exploring for {args.minutes} minutes with seed {args.seed}')
    output = run('shell', 'am', 'instrument', '-w', '-r', '-e', 'class', TEST, '-e', 'monkeyMinutes', args.minutes,
                 '-e', 'monkeySeed', args.seed, RUNNER, check=False, timeout=args.minutes * 60 + 900)
    log = run('logcat', '-d', check=False)
    report = [line for line in log.splitlines() if 'MonkeyExplorationTest' in line]
    print('\n'.join(report[-3:]))
    if args.output_dir:
        args.output_dir.mkdir(parents=True, exist_ok=True)
        (args.output_dir / 'instrument.txt').write_text(output)
        (args.output_dir / 'logcat.txt').write_text(log)

    # A run that skipped itself or collected no test is not a pass.
    if not re.search(r'^OK \(1 test\)', output, re.MULTILINE):
        failure = re.findall(r'INSTRUMENTATION_STATUS: stack=(.*)', output) or [output[-3000:]]
        sys.exit(f'FAIL (seed {args.seed}):\n{failure[0][:3000]}\n' + run('logcat', '-b', 'crash', '-d', check=False)[-3000:])
    if 'AssumptionViolatedException' in output or 'Screens and parts of screens reached' not in '\n'.join(report):
        sys.exit('FAIL: the exploration did not run')
    print('PASS: no crash, no frozen screen, the chosen palette everywhere, and an intact database')


if __name__ == '__main__':
    main()
