#!/usr/bin/env python3
# Copyright 2026 Collie contributors
# SPDX-License-Identifier: AGPL-3.0-only
"""Compute Collieglot dev SHA-256 pins from a reviewed local APK.

Avoids manual copy-pasting of the 64-character APK and current-signer digests
when building TrailBlazer's local beta instrumentation variant.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
SHA256_RE = re.compile(r'^[0-9a-f]{64}$')
SIGNER_SHA256_RE = re.compile(
    r'^Signer\s+#(\d+)\s+certificate\s+SHA-256\s+digest:\s*([0-9a-fA-F]{64})\s*$'
)


def compute_apk_sha256(apk_path: Path) -> str:
    digest = hashlib.sha256()
    with apk_path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def parse_single_signer_sha256(apksigner_output: str) -> str:
    signers: dict[str, str] = {}
    for line in apksigner_output.splitlines():
        match = SIGNER_SHA256_RE.match(line.strip())
        if match:
            signer_index, digest = match.group(1), match.group(2).lower()
            signers[signer_index] = digest
    if not signers:
        raise ValueError('apksigner output did not include a certificate SHA-256 digest')
    if len(signers) != 1:
        raise ValueError(
            f'Collieglot dev pinning requires a single current signer; found {len(signers)}'
        )
    digest = next(iter(signers.values()))
    if not SHA256_RE.fullmatch(digest):
        raise ValueError(f'unexpected signer SHA-256 format: {digest}')
    return digest


def read_local_properties_sdk(root: Path = ROOT) -> Path | None:
    local_props = root / 'local.properties'
    if not local_props.is_file():
        return None
    for line in local_props.read_text(encoding='utf-8', errors='replace').splitlines():
        if line.startswith('sdk.dir='):
            value = line.split('=', 1)[1].strip()
            if value:
                return Path(value).expanduser()
    return None


def find_apksigner(explicit: str | None = None, root: Path = ROOT) -> Path:
    if explicit:
        path = Path(explicit).expanduser().resolve()
        if path.is_file():
            return path
        raise FileNotFoundError(f'apksigner not found at {path}')

    on_path = shutil.which('apksigner')
    if on_path:
        return Path(on_path).resolve()

    sdk_candidates = []
    for env_var in ('ANDROID_HOME', 'ANDROID_SDK_ROOT'):
        if os.environ.get(env_var):
            sdk_candidates.append(Path(os.environ[env_var]).expanduser())
    local_sdk = read_local_properties_sdk(root)
    if local_sdk is not None:
        sdk_candidates.append(local_sdk)
    sdk_candidates.extend([
        Path.home() / 'Android/Sdk',
        Path('/var/home') / os.environ.get('USER', '') / 'Android/Sdk',
        Path.home() / '.local/share/android/sdk',
        Path.home() / '.var/app/com.t3tools.t3code/data/t3code/android/sdk/current',
    ])

    for sdk in sdk_candidates:
        build_tools = sdk / 'build-tools'
        if not build_tools.is_dir():
            continue
        versions = sorted(build_tools.iterdir(), reverse=True)
        for version_dir in versions:
            candidate = version_dir / 'apksigner'
            if candidate.is_file():
                return candidate.resolve()

    raise FileNotFoundError(
        'apksigner not found on PATH or under ANDROID_HOME/build-tools'
    )


def extract_signer_sha256(apk_path: Path, apksigner_path: Path) -> str:
    result = subprocess.run(
        [str(apksigner_path), 'verify', '--print-certs', str(apk_path)],
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        check=False,
    )
    if result.returncode != 0:
        raise ValueError(
            f'apksigner verify failed (exit {result.returncode}): {result.stdout.strip()}'
        )
    return parse_single_signer_sha256(result.stdout)


def format_gradle_flags(signer_sha256: str, apk_sha256: str) -> list[str]:
    if not SHA256_RE.fullmatch(signer_sha256):
        raise ValueError(f'invalid signer SHA-256: {signer_sha256}')
    if not SHA256_RE.fullmatch(apk_sha256):
        raise ValueError(f'invalid APK SHA-256: {apk_sha256}')
    return [
        '-PcollieBetaInstrumentation=true',
        f'-PcollieglotDevSignerSha256={signer_sha256}',
        f'-PcollieglotDevApkSha256={apk_sha256}',
    ]


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', required=True, help='Path to the reviewed Collieglot dev APK')
    parser.add_argument('--apksigner', help='Optional explicit path to apksigner')
    parser.add_argument(
        '--format',
        choices=('shell', 'json'),
        default='shell',
        help='Output format when not executing Gradle (default: shell)',
    )
    parser.add_argument(
        '--exec-gradle',
        action='store_true',
        help='Run tooling/ci/gradle-local.sh with the computed -P flags and any remaining arguments',
    )
    parser.add_argument(
        'gradle_args',
        nargs=argparse.REMAINDER,
        help='Gradle arguments passed after -- when --exec-gradle is set',
    )
    args = parser.parse_args(argv)

    apk_path = Path(args.apk).expanduser().resolve()
    if not apk_path.is_file():
        print(f'error: APK not found: {apk_path}', file=sys.stderr)
        return 1

    try:
        apksigner_path = find_apksigner(args.apksigner)
        apk_sha256 = compute_apk_sha256(apk_path)
        signer_sha256 = extract_signer_sha256(apk_path, apksigner_path)
        flags = format_gradle_flags(signer_sha256, apk_sha256)
    except (FileNotFoundError, ValueError, OSError) as error:
        print(f'error: {error}', file=sys.stderr)
        return 1

    if args.exec_gradle:
        extra = list(args.gradle_args)
        if extra and extra[0] == '--':
            extra = extra[1:]
        if not extra:
            print('error: pass Gradle tasks after -- when using --exec-gradle', file=sys.stderr)
            return 2
        gradle_local = ROOT / 'tooling/ci/gradle-local.sh'
        return subprocess.run([str(gradle_local), *flags, *extra], cwd=ROOT).returncode

    if args.format == 'json':
        print(
            json.dumps(
                {
                    'apk': str(apk_path),
                    'collieglotDevSignerSha256': signer_sha256,
                    'collieglotDevApkSha256': apk_sha256,
                    'gradleFlags': flags,
                },
                indent=2,
            )
        )
    else:
        print(' '.join(shlex.quote(flag) for flag in flags))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
