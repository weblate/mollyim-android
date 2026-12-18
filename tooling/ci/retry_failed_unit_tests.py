#!/usr/bin/env python3
"""Rerun the failed classes of a unit test shard once, and report the ones that pass as flaky.

Usage: retry_failed_unit_tests.py [--results DIR] [--max-classes N] -- ./gradlew <the shard's test arguments>

The shard's Gradle command already failed. This script reads the shard's JUnit XML, reruns only the
failed classes with the same arguments plus ``--tests <class>``, and puts the other classes' XML back,
because Gradle clears the task's result directory before it runs. It exits 0 only when every rerun
class passes. A failure without failed test classes (a compile error, a crashed test JVM) and a
failure across many classes are not retried: those are not flakes.

Classes that pass on the rerun are written to build/ci/flaky-tests.json and reported as warnings,
so the flake is recorded in CI instead of blocking the pull request or being forgotten.
"""

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ElementTree


DEFAULT_RESULTS = Path("app/build/test-results/testProdWebsiteDebugUnitTest")
DEFAULT_MAX_CLASSES = 3
FLAKY_REPORT = Path("build/ci/flaky-tests.json")
KNOWN_FLAKES_DOC = "docs/agents/known-flaky-tests.md"


def read_suites(results):
    """Map class name to (tests, failed) for every TEST-*.xml in results."""
    suites = {}
    for path in sorted(results.glob("TEST-*.xml")):
        try:
            root = ElementTree.parse(path).getroot()
        except ElementTree.ParseError:
            continue
        name = root.get("name")
        if not name:
            continue
        tests = int(root.get("tests", "0") or 0)
        failed = int(root.get("failures", "0") or 0) + int(root.get("errors", "0") or 0)
        suites[name] = (tests, failed, path.name)
    return suites


def annotation(text):
    """Escape text for a GitHub workflow command so test names cannot inject commands."""
    return text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def retry(results, max_classes, command, run=subprocess.run, out=sys.stdout):
    before = read_suites(results)
    failed = sorted(name for name, (_tests, failures, _file) in before.items() if failures)
    if not failed:
        print("No failed test classes in the shard results; the failure is not a test failure, so it is not retried.", file=out)
        return 1
    if len(failed) > max_classes:
        print(f"{len(failed)} test classes failed (more than {max_classes}); that is not a flake, so nothing is retried.", file=out)
        return 1

    print("Rerunning failed test classes once: " + ", ".join(failed), file=out)
    with tempfile.TemporaryDirectory() as backup_dir:
        backup = Path(backup_dir) / "results"
        shutil.copytree(results, backup)
        args = list(command)
        for name in failed:
            args += ["--tests", name]
        rerun = run(args, check=False)
        results.mkdir(parents=True, exist_ok=True)
        retried_files = {before[name][2] for name in failed}
        for path in backup.iterdir():
            if path.name not in retried_files and not (results / path.name).exists():
                if path.is_dir():
                    shutil.copytree(path, results / path.name)
                else:
                    shutil.copy2(path, results / path.name)

    after = read_suites(results)
    passed = [name for name in failed if name in after and after[name][0] > 0 and after[name][1] == 0]
    still_failing = [name for name in failed if name not in passed]
    FLAKY_REPORT.parent.mkdir(parents=True, exist_ok=True)
    FLAKY_REPORT.write_text(json.dumps({"retried": failed, "passed_on_retry": passed, "still_failing": still_failing}, indent=2) + "\n")

    summary_lines = []
    for name in passed:
        print(f"::warning title=Flaky test::{annotation(name)} failed, then passed when rerun alone. "
              f"Record it in {KNOWN_FLAKES_DOC} and fix it.", file=out)
        summary_lines.append(f"- `{name}` failed, then passed when rerun alone.")
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary and summary_lines:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write("## Flaky unit tests\n\n" + "\n".join(summary_lines) +
                         f"\n\nThese did not fail the job. Record them in `{KNOWN_FLAKES_DOC}`.\n")

    if still_failing or rerun.returncode != 0:
        print("Still failing after one rerun: " + ", ".join(still_failing or failed), file=out)
        return 1
    print("Every failed class passed on its rerun; the shard passes with the flakes reported above.", file=out)
    return 0


def main(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    if "--" not in argv:
        print("usage: retry_failed_unit_tests.py [--results DIR] [--max-classes N] -- <gradle command>", file=sys.stderr)
        return 2
    split = argv.index("--")
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--results", type=Path, default=DEFAULT_RESULTS)
    parser.add_argument("--max-classes", type=int, default=DEFAULT_MAX_CLASSES)
    args = parser.parse_args(argv[:split])
    command = argv[split + 1:]
    if not command:
        print("missing Gradle command after --", file=sys.stderr)
        return 2
    return retry(args.results, args.max_classes, command)


if __name__ == "__main__":
    sys.exit(main())
