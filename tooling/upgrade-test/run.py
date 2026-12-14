#!/usr/bin/env python3
"""Update a published Collie APK to a new one on an emulator, and check that nothing was lost.

It installs the old APK, sets a passphrase, stores messages, installs the new APK over it, unlocks it and reads
everything back. Both are the real release builds. They are re-signed with a throwaway key, because Android only
accepts an update and the test code when the signatures match, and the release key stays off this machine.

  python3 tooling/upgrade-test/run.py --old old.apk --new new.apk [--serial emulator-5554]

Use a disposable emulator: this removes Collie and its data from it.
"""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import zipfile

HERE = Path(__file__).resolve().parent
PROBE = 'im.collie.upgradeprobe'


class Failure(Exception):
    pass


def run(*command, timeout=300, check=True):
    result = subprocess.run([str(part) for part in command], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors='replace', timeout=timeout)
    if check and result.returncode:
        raise Failure(f'{Path(str(command[0])).name} {command[1]} failed:\n{result.stdout[-3000:]}')
    return result.stdout


def version_key(path):
    return [int(part) for part in re.findall(r'\d+', path.name)]


class Sdk:
    def __init__(self):
        root = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
        if not root:
            raise Failure('Set ANDROID_HOME')
        self.tools = max((Path(root) / 'build-tools').iterdir(), key=version_key)
        self.platform = max((Path(root) / 'platforms').glob('android-*/android.jar'), key=lambda p: version_key(p.parent))
        self.adb = Path(root) / 'platform-tools/adb'

    def tool(self, name):
        return self.tools / name


def sign(sdk, source, target, keystore):
    aligned = target.with_suffix('.aligned')
    run(sdk.tool('zipalign'), '-f', '-P', '16', '4', source, aligned)
    run(sdk.tool('apksigner'), 'sign', '--ks', keystore, '--ks-pass', 'pass:upgrade-test', '--out', target, aligned)
    aligned.unlink()


def build_probe(sdk, work, package, keystore):
    classes = work / 'classes'
    classes.mkdir()
    run('javac', '--release', '17', '-nowarn', '-cp', sdk.platform, '-d', classes, HERE / 'Probe.java')
    run(sdk.tool('d8'), '--min-api', '29', '--lib', sdk.platform, '--output', work, *classes.rglob('*.class'))
    manifest = work / 'AndroidManifest.xml'
    manifest.write_text(
        f'<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{PROBE}">'
        f'<instrumentation android:name=".Probe" android:targetPackage="{package}"/>'
        '<application android:hasCode="true"/></manifest>')
    unsigned = work / 'probe-unsigned.apk'
    run(sdk.tool('aapt2'), 'link', '-o', unsigned, '-I', sdk.platform, '--manifest', manifest, '--min-sdk-version', '29', '--target-sdk-version', '35')
    with zipfile.ZipFile(unsigned, 'a') as apk:
        apk.write(work / 'classes.dex', 'classes.dex')
    sign(sdk, unsigned, work / 'probe.apk', keystore)
    return work / 'probe.apk'


def identity(sdk, apk):
    badging = run(sdk.tool('aapt2'), 'dump', 'badging', apk)
    match = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging)
    if not match:
        raise Failure(f'Cannot read {apk}')
    return match[1], int(match[2]), match[3]


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--old', type=Path, required=True)
    parser.add_argument('--new', type=Path, required=True)
    parser.add_argument('--serial')
    parser.add_argument('--output-dir', type=Path, help='keep the device log here when a step fails')
    args = parser.parse_args()
    sdk = Sdk()

    def adb(*command, **kwargs):
        return run(sdk.adb, *(['-s', args.serial] if args.serial else []), *command, **kwargs)

    old, new = identity(sdk, args.old), identity(sdk, args.new)
    if old[0] != new[0]:
        raise Failure(f'Different apps: {old[0]} and {new[0]}')
    if new[1] < old[1]:
        raise Failure(f'{new[2]} ({new[1]}) is older than {old[2]} ({old[1]})')
    if 'emulator' not in adb('shell', 'getprop', 'ro.build.characteristics') and adb('shell', 'getprop', 'ro.kernel.qemu').strip() != '1':
        raise Failure('This deletes the app and its data, so it only runs on an emulator')
    package = old[0]
    print(f'{package}: {old[2]} -> {new[2]}')

    def probe(mode):
        adb('logcat', '-c')
        output = adb('shell', 'am', 'instrument', '-w', '-e', 'mode', mode, f'{PROBE}/.Probe', timeout=600)
        values = dict(re.findall(r'INSTRUMENTATION_RESULT: (\w+)=(.*)', output))
        if values.get('result') != 'PASS':
            if args.output_dir:
                args.output_dir.mkdir(parents=True, exist_ok=True)
                (args.output_dir / f'{mode}-logcat.txt').write_text(adb('logcat', '-d'))
            detail = values.get('result', output).replace('|', '\n')
            raise Failure(f'{mode} failed:\n{detail}\n' + adb('logcat', '-b', 'crash', '-d')[-3000:])
        print(f'  {mode}: Signal database {values["signal_version"]}, Collie schema {values["collie_schema"]}, {values["messages"]} messages')

    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory)
        keystore = work / 'throwaway.jks'
        run('keytool', '-genkeypair', '-keystore', keystore, '-storepass', 'upgrade-test', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '2', '-dname', 'CN=throwaway')
        sign(sdk, args.old, work / 'old.apk', keystore)
        sign(sdk, args.new, work / 'new.apk', keystore)
        probe_apk = build_probe(sdk, work, package, keystore)
        for name in (PROBE, package):
            adb('uninstall', name, check=False)
        try:
            # A freshly started emulator still has to announce its boot, and 8.33.2 crashes on that while it is locked.
            while float(adb('shell', 'cat', '/proc/uptime').split()[0]) < 300 and not re.search(r'COMPLETION_LATENCY.*action:android\.intent\.action\.BOOT_COMPLETED', adb('logcat', '-d')):
                time.sleep(5)
            # The log line above appears when the first app gets the broadcast, and an app installed while the
            # rest are still being reached can get it too. Wait until every queue has finished.
            adb('shell', 'am', 'wait-for-broadcast-idle', timeout=600)
            adb('install', '-g', work / 'old.apk')
            adb('install', probe_apk)
            probe('seed')
            adb('shell', 'am', 'force-stop', package)
            adb('install', '-r', '-g', work / 'new.apk')
            probe('verify')
            # A second start proves that the updated database also reopens.
            adb('shell', 'am', 'force-stop', package)
            probe('verify')
        finally:
            for name in (PROBE, package):
                adb('uninstall', name, check=False)
    print('PASS: the passphrase still works and every message is still there')


if __name__ == '__main__':
    try:
        main()
    except (Failure, subprocess.TimeoutExpired) as error:
        sys.exit(f'FAIL: {error}')
