#!/usr/bin/env python3
"""Require the navigation and release notes test cases and screenshots."""
import argparse
import os
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

from PIL import Image, ImageStat

HOST_CLASS = 'org.signal.appsettings.routes.AppSettingsNavigationTest'
HOST_METHODS = {
    'a split-pane window opens the default detail',
    'a split-pane window keeps the detail it was opened with',
    'a phone stays on the settings list',
    'a split-pane window leaves settings rather than emptying the detail pane',
    'a split-pane window pops stacked detail',
    'a phone pops its only detail',
    'a route the host opens as an activity stays off the back stack',
    'home selection follows a replaced section',
    'discarding edits carries out the section change they held',
    'cancelling keeps the edited screen open',
}
DEVICE_CLASS = 'org.thoughtcrime.securesms.components.settings.app.AppSettingsNavigationDeviceTest'
RELEASE_NOTES_CLASS = 'org.thoughtcrime.securesms.main.setup.StableReleaseNotesScreenshotTest'
RELEASE_NOTES_METHODS = {
    'preparedStableReleaseShowsItsHighlights',
    'stableReleaseActionOpensWhatsNewHighlightsAndCapturesBothScreens',
}
DEVICE_METHODS = {
    'splitPaneHomeSelectionFollowsSectionChange',
    'settingsHomeOpensAppearanceAndBackMatchesLayout',
    'accountAndSupportRemainAvailableWithoutSignalCheckout',
    'navigationOpensNotificationsStorageAndLinkedDevices',
    'stableCollieSettingsAndProjectLogAreVisibleWithoutBetaFeatures',
    'stableMediaMenuDoesNotOfferLocalAttachmentRemoval',
}
SCREENSHOTS = {
    'settings-home.png', 'appearance-settings.png', 'settings-support.png', 'account-settings.png',
    'stable-collie-settings.png', 'stable-project-log.png', 'stable-media-menu.png',
    'stable-release-action.png', 'stable-whats-new-highlights.png',
    'stable-prepared-whats-new.png',
    'notifications-settings.png', 'data-and-storage.png', 'linked-devices.png',
}
ANDROID = '{http://schemas.android.com/apk/res/android}'


def require_cases(directory, expected):
    expected_cases = {(classname, method) for classname, methods in expected.items() for method in methods}
    cases = []
    for path in directory.rglob('TEST-*.xml'):
        report = ET.parse(path).getroot()
        for suite in report.iter('testsuite'):
            suite_cases = suite.findall('testcase')
            if int(suite.get('tests', '0')) != len(suite_cases):
                raise ValueError(f'unexpected test count: {path}')
            if any(int(suite.get(key, '0')) for key in ('failures', 'errors', 'skipped')):
                raise ValueError(f'failed or skipped suite: {path}')
            for case in suite_cases:
                if any(case.find(tag) is not None for tag in ('failure', 'error', 'skipped')):
                    raise ValueError(f'nonpassing case: {path}')
                cases.append((case.get('classname'), case.get('name')))
    if len(cases) != len(expected_cases) or set(cases) != expected_cases:
        raise ValueError(f'missing, duplicate, or unexpected test cases: {cases}')


def hashes(path):
    result = {}
    for line in path.read_text().splitlines():
        digest, filename = line.split(maxsplit=1)
        if not re.fullmatch(r'[0-9a-f]{64}', digest) or filename in result:
            raise ValueError('invalid or duplicate APK digest')
        result[filename] = digest
    if len(result) != 2 or sum('/androidTest/' in name for name in result) != 1:
        raise ValueError('expected one app and one test APK')
    return result


def check(root, host_outcome, build_outcome, device_outcome, expected_sha):
    if (host_outcome, build_outcome, device_outcome) != ('success', 'success', 'success'):
        raise ValueError('host, build or device step failed')
    evidence = root / 'build/navigation-validation'
    identity = (evidence / 'source.txt').read_text().splitlines()
    if len(identity) != 2 or not all(re.fullmatch(r'[0-9a-f]{40}', value) for value in identity) or identity[0] != expected_sha:
        raise ValueError('missing or mismatched source identity')
    if (evidence / 'exit-code.txt').read_text().strip() != '0':
        raise ValueError('device Gradle command failed')
    if (evidence / 'device-api.txt').read_text().strip() != '35':
        raise ValueError('device is not API 35')
    if not (evidence / 'device-fingerprint.txt').read_text().strip():
        raise ValueError('missing device fingerprint')
    app = ET.parse(evidence / 'app-manifest.xml').getroot()
    test = ET.parse(evidence / 'test-manifest.xml').getroot()
    runners = test.findall('instrumentation')
    if app.get('package') != 'im.collie.app' or test.get('package') != 'im.collie.app.test' or len(runners) != 1 or runners[0].get(ANDROID + 'name') != 'org.thoughtcrime.securesms.testing.SignalTestRunner' or runners[0].get(ANDROID + 'targetPackage') != 'im.collie.app':
        raise ValueError('wrong APK package or instrumentation runner')
    if hashes(evidence / 'apk-before.txt') != hashes(evidence / 'apk-after.txt'):
        raise ValueError('APK pair changed during execution')
    app_apk = 'app/build/outputs/apk/prodWebsite/debug/app-prod-website-debug.apk'
    test_apk = 'app/build/outputs/apk/androidTest/prodWebsite/debug/app-prod-website-debug-androidTest.apk'
    if set(hashes(evidence / 'apk-before.txt')) != {app_apk, test_apk}:
        raise ValueError('expected matching prodWebsite app and Android test APKs')
    require_cases(root / 'feature/app-settings/build/test-results/testDebugUnitTest', {HOST_CLASS: HOST_METHODS})
    require_cases(evidence / 'results/navigation', {DEVICE_CLASS: DEVICE_METHODS})
    require_cases(evidence / 'results/release-notes', {RELEASE_NOTES_CLASS: RELEASE_NOTES_METHODS})
    screenshot_paths = list((evidence / 'screenshots').rglob('*.png'))
    if len(screenshot_paths) != len(SCREENSHOTS) or {path.name for path in screenshot_paths} != SCREENSHOTS:
        raise ValueError('missing, duplicate or unexpected Settings screenshots')
    for path in screenshot_paths:
        with Image.open(path, formats=['PNG']) as image:
            image.verify()
        with Image.open(path, formats=['PNG']) as image:
            image.load()
            inset = image.height // 20
            content = image.crop((0, inset, image.width, image.height - inset))
            if min(image.size) < 50 or max(ImageStat.Stat(content.convert('RGB')).var) < 1:
                raise ValueError(f'blank or undersized Settings screenshot: {path.name}')
    print(f'Passed {len(HOST_METHODS)} host navigation cases, {len(DEVICE_METHODS)} API 35 navigation cases, and {len(RELEASE_NOTES_METHODS)} Stable release-notes cases with matching APKs and decoded screenshots')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--navigation-selector', action='store_true',
                        help='print the instrumentation selector for the tablet navigation cases')
    if parser.parse_args(argv).navigation_selector:
        print(','.join(f'{DEVICE_CLASS}#{method}' for method in sorted(DEVICE_METHODS)))
        return 0
    try:
        check(Path.cwd(), os.environ.get('HOST_OUTCOME'), os.environ.get('BUILD_OUTCOME'), os.environ.get('DEVICE_OUTCOME'), os.environ.get('EXPECTED_SHA'))
    except (OSError, ValueError, ET.ParseError) as error:
        print(f'Navigation validation failed: {error}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
