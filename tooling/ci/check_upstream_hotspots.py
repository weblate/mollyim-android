#!/usr/bin/env python3
"""Keep edits to busy upstream files small enough to merge Signal releases cleanly.

A file is busy when Signal changed it in at least ``--min-commits`` commits during the
``--days`` before the latest Signal release merged into the base branch. The window is
anchored to that release's commit date, not the wall clock, so reruns give the same answer.

A pull request fails when it adds more than ``--max-hunks`` separate diff hunks to a busy
file, unless the pull request description carries a line such as

    Hotspot reason: app/src/main/java/org/thoughtcrime/securesms/database/ThreadTable.kt: why the hook cannot be smaller

This script is copied out of the trusted base revision in CI, so it must stay self-contained.
"""

import argparse
from collections import Counter
from datetime import datetime, timedelta
import os
import re
import subprocess
import sys


SIGNAL_REPOSITORY = "signalapp/Signal-Android"
UPSTREAM_TRAILER_RE = re.compile(r"^Upstream: (?:signalapp/Signal-Android|mollyim/mollyim-android) ", re.M)
SIGNAL_TRAILER_RE = re.compile(rf"^Upstream: {re.escape(SIGNAL_REPOSITORY)} (.+)$", re.M)
REASON_RE = re.compile(r"^\s*(?:[-*]\s*)?Hotspot reason:\s*`?([^`\s:]+)`?\s*[:\u2014-]+\s*(.+?)\s*$", re.I | re.M)
MIN_REASON_CHARS = 20
# Generated files that dependency or profile updates must rewrite; conflicts there are regenerated, not resolved.
GENERATED_PATH_RE = re.compile(r"^(?:gradle/verification-metadata\.xml|.*/src/[^/]+/generated/.*)$")
DEFAULT_DAYS = 180
DEFAULT_MIN_COMMITS = 6
DEFAULT_MAX_HUNKS = 3
# Repository to inspect; None means the current directory. fork_footprint.py sets this.
REPO_DIR = None


def git(*args):
    env = dict(os.environ, GIT_LITERAL_PATHSPECS="1")
    return subprocess.run(
        ["git", "-c", "core.quotePath=false", *args], cwd=REPO_DIR,
        check=True, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    ).stdout.decode("utf-8", errors="surrogateescape")


def resolve(ref):
    return git("rev-parse", "--verify", "--end-of-options", f"{ref}^{{commit}}").strip()


def latest_signal_release(ref):
    """Return (upstream commit, release name) of the newest Signal merge reachable from ref."""
    raw = git("log", "--merges", "--date-order", "--format=%P%x00%B%x00", "--end-of-options", ref)
    fields = raw.split("\0")
    for parents, message in zip(fields[0::2], fields[1::2]):
        parent_list = parents.split()
        match = SIGNAL_TRAILER_RE.search(message)
        if match and len(parent_list) == 2:
            return parent_list[1], match.group(1).strip()
    return None, None


def signal_churn(signal_commit, days):
    """Count Signal's own commits per path in the window before signal_commit."""
    stamp = git("show", "-s", "--format=%cI", "--end-of-options", signal_commit).strip()
    since = datetime.fromisoformat(stamp) - timedelta(days=days)
    raw = git("log", f"--since={since.isoformat()}", "--format=%x01", "--name-only", "-z",
              "--no-renames", "--end-of-options", signal_commit)
    counts = Counter()
    for commit_block in raw.split("\x01")[1:]:
        counts.update({path.strip("\n") for path in commit_block.split("\0") if path.strip("\n")})
    return counts


def range_has_upstream_merge(base, head):
    raw = git("log", "--merges", "--format=%B%x00", "--end-of-options", f"{base}..{head}")
    return any(UPSTREAM_TRAILER_RE.search(message) for message in raw.split("\0"))


def changed_paths(merge_base, head):
    raw = git("diff", "--name-only", "-z", "--no-renames", "--no-ext-diff", "--end-of-options", merge_base, head)
    return [path for path in raw.split("\0") if path]


def hunk_count(merge_base, head, path):
    raw = git("diff", "--no-ext-diff", "--no-textconv", "--no-color", "--unified=0", "--no-renames",
              "--end-of-options", merge_base, head, "--", path)
    return sum(1 for line in raw.splitlines() if line.startswith("@@"))


def parse_reasons(text):
    reasons = {}
    for path, reason in REASON_RE.findall(text or ""):
        if len(reason) >= MIN_REASON_CHARS:
            reasons[path] = reason
    return reasons


def reason_for(path, reasons):
    return reasons.get(path) or reasons.get(path.rsplit("/", 1)[-1])


def busy_file_edits(base, head, days=DEFAULT_DAYS, min_commits=DEFAULT_MIN_COMMITS):
    """Return (release, rows) where rows are (path, hunks, signal_commits) for busy upstream files."""
    signal_commit, release = latest_signal_release(base)
    if not signal_commit:
        return None, []
    churn = signal_churn(signal_commit, days)
    merge_base = git("merge-base", "--end-of-options", base, head).strip()
    rows = []
    for path in changed_paths(merge_base, head):
        commits = churn.get(path, 0)
        if commits >= min_commits and not GENERATED_PATH_RE.match(path):
            rows.append((path, hunk_count(merge_base, head, path), commits))
    rows.sort(key=lambda row: (-row[1], row[0]))
    return release, rows


def check(base, head, reasons_text, days, min_commits, max_hunks, out=sys.stdout):
    base, head = resolve(base), resolve(head)
    if range_has_upstream_merge(base, head):
        print("SKIP: this range merges an upstream release; its own Signal and Molly changes are not budgeted.", file=out)
        print("PASS: Busy upstream files", file=out)
        return True
    release, rows = busy_file_edits(base, head, days, min_commits)
    if release is None:
        print("SKIP: no merged Signal release found in the base history.", file=out)
        print("PASS: Busy upstream files", file=out)
        return True
    reasons = parse_reasons(reasons_text)
    over = [(path, hunks, commits) for path, hunks, commits in rows if hunks > max_hunks]
    unexplained = [row for row in over if not reason_for(row[0], reasons)]
    print(f"Busy upstream files: Signal changed them in {min_commits}+ commits during the {days} days "
          f"before {release}. Budget: {max_hunks} hunks per file.", file=out)
    for path, hunks, commits in rows:
        state = "over budget" if hunks > max_hunks else "ok"
        if hunks > max_hunks and reason_for(path, reasons):
            state = "over budget, reason given"
        print(f"  {path}: {hunks} hunks, {commits} Signal commits ({state})", file=out)
    if not unexplained:
        print("PASS: Busy upstream files", file=out)
        return True
    print("", file=out)
    print("Each extra hunk in these files is another place a Signal update can conflict. Move the logic into a "
          "Collie-owned file and leave a short hook (docs/SOFT-FORK-ARCHITECTURE.md), drop changes that only "
          "rename or reformat, or explain in the pull request description with one line per file:", file=out)
    for path, _hunks, _commits in unexplained:
        print(f"  Hotspot reason: {path}: <why this file needs the larger change>", file=out)
    print("FAIL: Busy upstream files", file=out)
    return False


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--base", required=True)
    parser.add_argument("--head", default="HEAD")
    parser.add_argument("--days", type=int, default=DEFAULT_DAYS)
    parser.add_argument("--min-commits", type=int, default=DEFAULT_MIN_COMMITS)
    parser.add_argument("--max-hunks", type=int, default=DEFAULT_MAX_HUNKS)
    parser.add_argument("--reasons-env", default="COLLIE_PR_BODY",
                        help="environment variable holding the pull request description")
    args = parser.parse_args(argv)
    ok = check(args.base, args.head, os.environ.get(args.reasons_env, ""), args.days, args.min_commits, args.max_hunks)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
