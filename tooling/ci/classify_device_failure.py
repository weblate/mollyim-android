#!/usr/bin/env python3
"""Decide whether a failed emulator step failed because of the hosted emulator, and if so, allow one retry.

Hosted emulators sometimes never boot ("could not connect to TCP port 5554") or go bad partway
through, which fails every remaining test class at once. Neither says anything about the change
under test, so the job gets one more attempt on a fresh emulator. Any other failure is a test
failure and is not retried.

- The device step's script touches --started-marker first. No marker means the emulator never
  booted far enough to run it.
- With --summary (run_ui_smoke.py's summary.json), a failure in at least --device-wide-classes
  classes and in at least half of the classes that ran counts as the device going bad.

Writes retry=true|false to $GITHUB_OUTPUT. When retrying, moves --evidence to <evidence>-attempt-1
so the retry starts clean and both attempts are kept.
"""

import argparse
import json
import os
from pathlib import Path
import shutil
import sys


DEFAULT_DEVICE_WIDE_CLASSES = 3


def classify(started_marker, summary=None, device_wide_classes=DEFAULT_DEVICE_WIDE_CLASSES):
    """Return (retry, reason)."""
    if not started_marker.exists():
        return True, "the emulator never booted far enough to start the test script"
    if summary is None:
        return False, "the test script ran, so this is a test failure"
    try:
        entries = json.loads(summary.read_text())
    except (OSError, ValueError):
        return False, "the test script ran but left no readable summary, so this is treated as a test failure"
    if not isinstance(entries, list):
        return False, "the summary has an unexpected shape, so this is treated as a test failure"
    failed = [entry for entry in entries if isinstance(entry, dict) and entry.get("error")]
    if len(failed) >= device_wide_classes and 2 * len(failed) >= len(entries):
        return True, f"{len(failed)} of {len(entries)} test classes failed at once, which points at the device"
    return False, f"{len(failed)} of {len(entries)} test classes failed, which points at the tests"


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--started-marker", type=Path, required=True)
    parser.add_argument("--summary", type=Path)
    parser.add_argument("--evidence", type=Path)
    parser.add_argument("--device-wide-classes", type=int, default=DEFAULT_DEVICE_WIDE_CLASSES)
    args = parser.parse_args(argv)
    retry, reason = classify(args.started_marker, args.summary, args.device_wide_classes)
    print(("Retrying on a fresh emulator: " if retry else "Not retrying: ") + reason + ".")
    if retry and args.evidence and args.evidence.exists():
        attempt = args.evidence.with_name(args.evidence.name + "-attempt-1")
        shutil.rmtree(attempt, ignore_errors=True)
        shutil.move(str(args.evidence), str(attempt))
    if retry:
        args.started_marker.unlink(missing_ok=True)
    output = os.environ.get("GITHUB_OUTPUT")
    if output:
        with open(output, "a", encoding="utf-8") as handle:
            handle.write(f"retry={'true' if retry else 'false'}\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
