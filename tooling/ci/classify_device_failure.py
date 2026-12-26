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
- A blank video frame confirmed by a direct surface copy also qualifies if instrumentation sees
  repeated paired host-emulator ColorBuffer errors. The entire suite must pass on a fresh emulator.

Writes retry=true|false to $GITHUB_OUTPUT. When retrying, moves --evidence to <evidence>-attempt-1
so the retry starts clean and both attempts are kept.
"""

import argparse
import json
import os
from pathlib import Path
import re
import shutil
import sys


DEFAULT_DEVICE_WIDE_CLASSES = 3
MEDIA_CLASS = "org.thoughtcrime.securesms.mediapreview.MediaThemeRuntimeTest"
VIDEO_METHOD = "composeVideoUpdatesItsDarkPaletteWithoutRestarting"
IMAGE_METHOD = "composeImageUpdatesItsLightPaletteWithoutRestarting"
# A single pair occurred during an earlier class in the observed failure. Require a burst
# within the failed class' own instrumentation window instead of a substring anywhere.
HOST_BUFFER_ERROR = re.compile(
    r"^ERROR[ \t]*\| Failed to find ColorBuffer: 0[ \t]*\r?\n"
    r"ERROR[ \t]*\| Failed to bind to texture: invalid color buffer\.[ \t]*\r?$", re.MULTILINE
)
# The runner also records the Android test's frame failure and PixelCopy diagnostics.
# If their format or the surface changes, leave the failure for inspection.
BLACK_POINT = r"PatternPoint\(x=\d+, y=\d+, dominantChannel=[012]\)=ff000000"
BLACK_FRAME = re.compile(
    r"^INSTRUMENTATION_STATUS: stack=java\.lang\.IllegalStateException: "
    r"The video fixture's RGB bands were not visible: " + ", ".join([BLACK_POINT] * 6) + "$", re.MULTILINE
)
EMPTY_SURFACE = re.compile(
    r"^\d+ direct-copy media-compose-video-\S+ result=0 source=\{activity=\d+ player=\d+ "
    r"surface=(\d+) valid=true\} current=\{surface=\1 valid=true\} pixels=\[0, 0, 0, 0, 0, 0\]$", re.MULTILINE
)


def media_graphics_failure(entry, evidence):
    if evidence is None or entry.get("class") != MEDIA_CLASS:
        return False
    # The smoke parser only provides these fields after validating the complete
    # instrumentation sequence. Android's terminal -1 alone means nothing.
    result = entry.get("instrumentation")
    if not isinstance(result, dict) or not (
            result.get("started") in ([IMAGE_METHOD, VIDEO_METHOD], [VIDEO_METHOD, IMAGE_METHOD])
            and result.get("passed") == [IMAGE_METHOD]
            and result.get("failed") == [VIDEO_METHOD]
            and result.get("skipped") == []
            and result.get("run_codes") == ["-1"]):
        return False
    prefix = MEDIA_CLASS.replace(".", "_")
    try:
        raw = (evidence / (prefix + ".log")).read_text(errors="replace")
        host = (evidence / (prefix + ".host-emulator.log")).read_text(errors="replace")
    except OSError:
        return False
    # Require the actual black-frame failure, not a palette, playback or chrome
    # assertion coinciding with noisy emulator output. PixelCopy.SUCCESS is 0.
    copy = EMPTY_SURFACE.search(raw)
    if not copy or not BLACK_FRAME.search(raw):
        return False
    return (f" first-frame output={copy[1]} valid=true " in raw[:copy.start()]
            and len(HOST_BUFFER_ERROR.findall(host)) >= 3)


def classify(started_marker, summary=None, device_wide_classes=DEFAULT_DEVICE_WIDE_CLASSES, evidence=None):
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
    if (len(failed) == 1 and len(entries) > 1
            and all(isinstance(entry, dict) and (entry.get("error")
                    or (type(entry.get("passed")) is int and entry["passed"] > 0)) for entry in entries)
            and media_graphics_failure(failed[0], evidence)):
        return True, "the media video-palette test failed amid repeated host-emulator invalid color buffers"
    return False, f"{len(failed)} of {len(entries)} test classes failed, which points at the tests"


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--started-marker", type=Path, required=True)
    parser.add_argument("--summary", type=Path)
    parser.add_argument("--evidence", type=Path)
    parser.add_argument("--device-wide-classes", type=int, default=DEFAULT_DEVICE_WIDE_CLASSES)
    args = parser.parse_args(argv)
    retry, reason = classify(args.started_marker, args.summary, args.device_wide_classes, args.evidence)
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
