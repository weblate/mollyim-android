#!/usr/bin/env python3
"""Recover the pinned Beta 335 Maven inputs from the archived v3 publication."""

import hashlib
import json
from pathlib import Path
import shutil
import sys
import tarfile

ARCHIVE_SHA256 = "867915ff00c851aa5070c01857f462af1e084537f14f4c743f9cd4c90da0cbcd"
MANIFEST_SHA256 = "21b3f2468cd27bf8a2db1167a7fe47cc616fbd01e634dc8e77f0b98bc4793342"
PREFIX = "native/native-inputs/v3/maven/"


def verify(path, expected):
    with path.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != expected:
            raise ValueError(f"SHA-256 mismatch for {path.name}")


def restore(archive, manifest, output):
    verify(manifest, MANIFEST_SHA256)
    verify(archive, ARCHIVE_SHA256)
    # Only the pinned manifest supplies output paths. Never extract archive links.
    remaining = {PREFIX + item["path"]: item for item in json.loads(manifest.read_bytes())["files"]}
    # The approval header and payload are separate XZ streams. Streaming tar mode stops after the first.
    with tarfile.open(archive, "r:xz") as bundle:
        for member in bundle:
            item = remaining.pop(member.name.removeprefix("./"), None)
            if item is None:
                continue
            if not member.isfile() or member.size != item["bytes"]:
                raise ValueError(f"Unexpected type or size for {member.name}")
            target = output / item["path"]
            target.parent.mkdir(parents=True, exist_ok=True)
            with bundle.extractfile(member) as source, target.open("xb") as dest:
                shutil.copyfileobj(source, dest)
            verify(target, item["sha256"])
    if remaining:
        raise ValueError(f"Missing Beta 335 inputs: {sorted(remaining)}")


if __name__ == "__main__":
    restore(*map(Path, sys.argv[1:]))
