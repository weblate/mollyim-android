#!/usr/bin/env python3
# Copyright 2026 Collie contributors
# SPDX-License-Identifier: AGPL-3.0-only
import hashlib
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import collieglot_dev_pins as pins


class CollieglotDevPinsTest(unittest.TestCase):
    def test_parse_single_signer_sha256_normalizes_lowercase(self):
        sample = (
            'Signer #1 certificate DN: CN=Collieglot Dev\n'
            'Signer #1 certificate SHA-256 digest: '
            + 'A1B2C3D4' * 8
            + '\n'
            'Signer #1 certificate SHA-1 digest: '
            + '00' * 20
            + '\n'
        )
        self.assertEqual(pins.parse_single_signer_sha256(sample), 'a1b2c3d4' * 8)

    def test_parse_single_signer_sha256_rejects_multiple_signers(self):
        sample = (
            f'Signer #1 certificate SHA-256 digest: {"1" * 64}\n'
            f'Signer #2 certificate SHA-256 digest: {"2" * 64}\n'
        )
        with self.assertRaises(ValueError):
            pins.parse_single_signer_sha256(sample)

    def test_parse_single_signer_sha256_rejects_missing_digest(self):
        with self.assertRaises(ValueError):
            pins.parse_single_signer_sha256('Verified using v2 scheme (APK Signature Scheme v2): true\n')

    def test_compute_apk_sha256_and_format_gradle_flags(self):
        payload = b'fake-collieglot-apk-bytes'
        expected_apk = hashlib.sha256(payload).hexdigest()
        expected_signer = 'b' * 64
        with tempfile.TemporaryDirectory() as tmpdir:
            apk = Path(tmpdir) / 'collieglot.apk'
            apk.write_bytes(payload)
            actual_apk = pins.compute_apk_sha256(apk)
        self.assertEqual(actual_apk, expected_apk)
        self.assertEqual(
            pins.format_gradle_flags(expected_signer, actual_apk),
            [
                '-PcollieBetaInstrumentation=true',
                f'-PcollieglotDevSignerSha256={expected_signer}',
                f'-PcollieglotDevApkSha256={expected_apk}',
            ],
        )


if __name__ == '__main__':
    unittest.main()
