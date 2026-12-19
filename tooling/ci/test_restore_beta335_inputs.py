"""Regression coverage for the archived v3 release bundle."""

import hashlib
import io
import json
import lzma
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import patch

from tooling.ci import restore_beta335_inputs as restore


class RestoreBeta335InputsTest(unittest.TestCase):
    def test_reads_payload_after_separately_compressed_approval_header(self):
        payload = b"fixture"
        name = "im/collie/native/example.jar"
        raw = io.BytesIO()
        with tarfile.open(fileobj=raw, mode="w") as bundle:
            for path, data in [("approval.json", b"{}"), (restore.PREFIX + name, payload)]:
                entry = tarfile.TarInfo(path)
                entry.size = len(data)
                bundle.addfile(entry, io.BytesIO(data))
                if path == "approval.json":
                    boundary = raw.tell()

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            archive = root / "input.tar"
            manifest = root / "manifest.json"
            content = raw.getvalue()
            archive.write_bytes(lzma.compress(content[:boundary]) + lzma.compress(content[boundary:]))
            item = {"path": name, "bytes": len(payload), "sha256": hashlib.sha256(payload).hexdigest()}
            manifest.write_text(json.dumps({"files": [item]}))

            with patch.object(restore, "ARCHIVE_SHA256", hashlib.sha256(archive.read_bytes()).hexdigest()), \
                    patch.object(restore, "MANIFEST_SHA256", hashlib.sha256(manifest.read_bytes()).hexdigest()):
                restore.restore(archive, manifest, root / "maven")
            self.assertEqual(payload, (root / "maven" / name).read_bytes())
            self.assertFalse((root / "maven/approval.json").exists())
