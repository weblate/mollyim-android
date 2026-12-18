#!/usr/bin/env python3
"""Conservative routing for Android APK and UI smoke builds.

--release-files leaves out only release notes, version numbers and docs, for the cache build on main.
"""
import re
import subprocess
import sys


RELEASE_FILES = ('app/src/main/assets/collie-log/releases/', 'fastlane/metadata/', 'tooling/collie-log/unreleased/',
                 'docs/')
RELEASE_PROPERTY = re.compile(rb'[+-](?:collieBuild(?:Revision|Timestamp)|(?:betaR|r)eleaseVersion(?:Name|Code))=.*')


def git_diff(*args):
    return subprocess.run(['git', 'diff', '--no-renames', *args], check=True, stdout=subprocess.PIPE).stdout


def without_release_files(paths):
    kept = [path for path in paths if not path.startswith(RELEASE_FILES) and path != 'README.md']
    if 'gradle.properties' in kept:
        hunks = git_diff('--no-ext-diff', '--no-color', '-U0', 'HEAD^1', 'HEAD', '--', 'gradle.properties').partition(b'\n@@')[2]
        changed = [line for line in hunks.split(b'\n') if line[:1] in (b'+', b'-')]
        if changed and all(RELEASE_PROPERTY.fullmatch(line) for line in changed):
            kept.remove('gradle.properties')
    return kept


def requires_android_build(paths):
    if not paths:
        return True
    for path in paths:
        parts = path.split('/')
        if path in ('README.md', 'AGENTS.md') or path.startswith(('docs/', '.github/codeql/')):
            continue
        if len(parts) >= 4 and 'src' in parts and parts[parts.index('src') + 1] == 'test' and path.endswith(('.kt', '.java')):
            continue
        # Only standalone CI unit tests are known not to affect build inputs.
        if path.startswith('tooling/ci/test_') and path.endswith('.py') and '/' not in path[len('tooling/ci/'):]:
            continue
        return True
    return False


def main():
    try:
        paths = [p.decode('utf-8') for p in git_diff('--name-only', '-z', 'HEAD^1', 'HEAD', '--').split(b'\0') if p]
        if '--release-files' in sys.argv[1:] and paths:
            required = bool(without_release_files(paths))
        else:
            required = requires_android_build(paths)
    except (subprocess.SubprocessError, OSError, UnicodeError):
        required = True
    print('required=' + str(required).lower())


if __name__ == '__main__':
    main()
