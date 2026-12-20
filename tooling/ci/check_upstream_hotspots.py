#!/usr/bin/env python3
"""Keep edits to busy upstream files small enough to merge Signal releases cleanly.

A file is busy when Signal changed it in at least ``--min-commits`` commits during the
``--days`` before the latest Signal release merged into the base branch. The window is
anchored to that release's commit date. Recorded conflicts in that merge also qualify.

Other upstream Java and Kotlin files get six hunks. Both tiers allow nine replacements.
Larger changes require a per-file comparison in the PR description.

This script is copied out of the trusted base revision in CI, so it must stay self-contained.
"""

import argparse
from collections import Counter
from datetime import datetime, timedelta
import os
import re
import subprocess
import sys
from typing import NamedTuple


SIGNAL_REPOSITORY = "signalapp/Signal-Android"
UPSTREAM_TRAILER_RE = re.compile(r"^Upstream: (?:signalapp/Signal-Android|mollyim/mollyim-android) ", re.M)
SIGNAL_TRAILER_RE = re.compile(rf"^Upstream: {re.escape(SIGNAL_REPOSITORY)} (.+)$", re.M)
SOURCE_SUFFIXES = (".java", ".kt", ".kts")
REVIEW_INSTRUCTION = (
    "Implement the best overall option. Compare correctness, user experience, maintainability and upstream "
    "compatibility. If another design wins, change the code instead of defending the current patch. "
    "Accept extra merge work for better quality. Prefer upstream compatibility when quality is comparable."
)
INVESTIGATIONS = {
    "Scattered edits": "Check whether one shared hook can replace repeated edits without obscuring behavior.",
    "Replacements": "Identify which upstream behavior the rewrite takes over. Can the original implementation still handle it?",
    "Branching": "Compare inline conditions with a Collie helper. Test the upstream default and the Collie path.",
    "Existing changes": "Check whether an existing Collie integration can be reused or simplified.",
    "Prior conflict": "Review the last Signal merge resolution and verify the behavior it preserved.",
    "Deletions": "Verify which removed behavior must stay removed on the next upgrade.",
}
COMPARISON = {
    "Choice": "what you implemented and why it wins overall",
    "Alternative": "a viable alternative, what it improves and what it costs",
    "Compatibility": "how both options affect upstream behavior and future merges",
    "Evidence": "a test, measurement or specific code constraint supporting the tradeoff",
}
MIN_FIELD_CHARS = 20
SOURCE_MAX_HUNKS = 6
# Generated files that dependency or profile updates must rewrite; conflicts there are regenerated, not resolved.
GENERATED_PATH_RE = re.compile(r"^(?:gradle/verification-metadata\.xml|.*/src/[^/]+/generated/.*)$")
DEFAULT_DAYS = 180
DEFAULT_MIN_COMMITS = 6
DEFAULT_MAX_HUNKS = 3
MAX_REPLACED = 9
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
    """Return the latest Signal parent, release name and recorded conflict paths."""
    raw = git("log", "--merges", "--date-order", "--format=%P%x00%B%x00", "--end-of-options", ref)
    fields = raw.split("\0")
    for parents, message in zip(fields[0::2], fields[1::2]):
        parent_list = parents.split()
        match = SIGNAL_TRAILER_RE.search(message)
        if match and len(parent_list) == 2:
            section = message.partition("Conflicts at merge time:")[2].strip().split("\n\n", 1)[0]
            conflicts = set(re.findall(r"^[-*] (.+) \([^)]+\)$", section, re.M))
            return parent_list[1], match.group(1).strip(), conflicts
    return None, None, set()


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


class Edit(NamedTuple):
    hunks: int
    replaced: int
    inserted: int
    deleted: int
    decisions: int

    def over_budget(self, max_hunks=DEFAULT_MAX_HUNKS):
        return self.hunks > max_hunks or self.replaced > MAX_REPLACED

    def summary(self):
        return (f"{self.hunks} {'hunk' if self.hunks == 1 else 'hunks'}, {self.replaced} replaced, +{self.inserted} inserted, "
                f"-{self.deleted} deleted, {self.decisions} decision {'line' if self.decisions == 1 else 'lines'}")


HUNK = re.compile(r"^@@ -\d+(?:,(\d+))? \+\d+(?:,(\d+))? @@")
DECISION = re.compile(r"\b(?:if|when|switch|for|while|catch)\s*\(|\bcase\s|&&|\|\||\?:")


def file_edit(base, merge_base, head, path):
    """Pair lines only within a contiguous edit. A nearby insertion is not a replacement."""
    raw = git(f"--attr-source={base}", "diff", "--no-ext-diff", "--no-textconv", "--no-color",
              "--unified=0", "--inter-hunk-context=0", "--no-renames", "--numstat", "-z", "--patch",
              "--end-of-options", merge_base, head, "--", path)
    # A literal path can also select descendants after a file becomes a directory.
    # Git emits numstat records and patches in the same order, even for binary files.
    records, _, patches = raw.partition("\0\0")
    code = path.endswith(SOURCE_SUFFIXES)
    hunks = replaced = inserted = deleted = decisions = 0
    for record, section in zip(records.split("\0"), patches.split("\ndiff --git ")):
        if not record or record.split("\t", 2)[2] != path:
            continue
        for line in section.split("\n"):
            match = HUNK.match(line)
            if match:
                hunks += 1
                old, new = (int(n or 1) for n in match.groups())
                paired = min(old, new)
                replaced += paired
                inserted += new - paired
                deleted += old - paired
            elif code and hunks and line.startswith("+"):
                content = line[1:].lstrip()
                if not content.startswith(("//", "/*", "*")) and DECISION.search(content):
                    decisions += 1
    return Edit(hunks, replaced, inserted, deleted, decisions)


def compared_paths(text):
    """Require a complete comparison in one block. Reviewers judge the tradeoffs."""
    paths = set()
    labels = {key.casefold() for key in COMPARISON}
    for block in re.split(r"(?im)^[ \t]*(?:[-*] )?Hotspot:[ \t]*", text or "")[1:]:
        lines = block.splitlines()
        if not lines:
            continue
        path = lines[0].strip().strip("`")
        fields = {}
        for line in lines[1:]:
            label, _, value = line.strip().partition(":")
            if label.casefold() not in labels:
                break
            value = " ".join(value.split()).casefold()
            if len(value) >= MIN_FIELD_CHARS and not value.startswith("<"):
                fields[label.casefold()] = value
        if len(set(fields.values())) == len(COMPARISON):
            paths.add(path)
    return paths


def upstream_sources(base, signal_commit):
    """Use exact paths in trusted upstream trees, never a PR's directory conventions."""
    refs = [signal_commit]
    parents = git("log", "-1", "--merges", "--date-order", "--format=%P",
                  "--grep=^Upstream: mollyim/mollyim-android ", "--end-of-options", base).split()
    if len(parents) == 2:
        refs.append(parents[1])
    return {path for ref in refs for path in git("ls-tree", "-r", "--name-only", "-z", ref).split("\0")
            if path.endswith(SOURCE_SUFFIXES)}


class BusyFile(NamedTuple):
    path: str
    edit: Edit
    commits: int
    conflicted: bool
    limit: int = DEFAULT_MAX_HUNKS

    def over_budget(self):
        return self.edit.over_budget(self.limit)

    def investigations(self, existing=False):
        if self.edit.hunks > self.limit:
            yield "Scattered edits"
        if self.edit.replaced > MAX_REPLACED:
            yield "Replacements"
        if self.edit.decisions:
            yield "Branching"
        if existing:
            yield "Existing changes"
        if self.conflicted:
            yield "Prior conflict"
        if self.edit.deleted:
            yield "Deletions"

    def summary(self):
        conflict = ", conflicted in last Signal merge" if self.conflicted else ""
        return f"{self.edit.summary()}, limit {self.limit} hunks, {self.commits} Signal {'commit' if self.commits == 1 else 'commits'}{conflict}"


def busy_file_edits(base, head, days=DEFAULT_DAYS, min_commits=DEFAULT_MIN_COMMITS, edits=None,
                    max_hunks=DEFAULT_MAX_HUNKS):
    """Return the release and checked files, largest replacements first."""
    signal_commit, release, conflicts = latest_signal_release(base)
    if not signal_commit:
        return None, []
    churn = signal_churn(signal_commit, days)
    merge_base = git("merge-base", "--end-of-options", base, head).strip()
    sources = upstream_sources(base, signal_commit)
    rows = []
    for path in changed_paths(merge_base, head):
        commits = churn.get(path, 0)
        busy = commits >= min_commits or path in conflicts
        if (busy or path in sources) and not GENERATED_PATH_RE.match(path):
            edit = edits[path] if edits and path in edits else file_edit(base, merge_base, head, path)
            rows.append(BusyFile(path, edit, commits, path in conflicts, max_hunks if busy else SOURCE_MAX_HUNKS))
    rows.sort(key=lambda row: (-row.edit.replaced, -row.edit.hunks, row.path))
    return release, rows


def check(base, head, reasons_text, days, min_commits, max_hunks, out=sys.stdout):
    base, head = resolve(base), resolve(head)
    if range_has_upstream_merge(base, head):
        print("SKIP: this range merges an upstream release; its own Signal and Molly changes are not budgeted.", file=out)
        print("PASS: Busy upstream files", file=out)
        return True
    release, rows = busy_file_edits(base, head, days, min_commits, max_hunks=max_hunks)
    if release is None:
        print("SKIP: no merged Signal release found in the base history.", file=out)
        print("PASS: Busy upstream files", file=out)
        return True
    reasons = compared_paths(reasons_text)
    over = [row for row in rows if row.over_budget()]
    names = Counter(os.path.basename(row.path) for row in over)
    unexplained = set()
    for row in over:
        name = os.path.basename(row.path)
        if row.path not in reasons and not (names[name] == 1 and name in reasons):
            unexplained.add(row.path)
    if unexplained:
        print(f"Implementation review required for {len(unexplained)} {'file' if len(unexplained) == 1 else 'files'}.", file=out)
        print(REVIEW_INSTRUCTION, file=out)
    print(f"Busy upstream files: Signal changed them in {min_commits}+ commits during the {days} days "
          f"before {release}, or they conflicted in that merge. Limit {max_hunks} hunks. "
          f"Other upstream Java/Kotlin files allow {SOURCE_MAX_HUNKS} hunks. Both allow {MAX_REPLACED} replaced lines per file.", file=out)
    for row in sorted(rows, key=lambda row: row.path not in unexplained):
        state = "ok"
        if row.over_budget():
            state = "over budget" if row.path in unexplained else "over budget, comparison provided"
        print(f"  {row.path}: {row.summary()} ({state})", file=out)
        if row.path in unexplained:
            for task in row.investigations():
                print(f"    {INVESTIGATIONS[task]}", file=out)
    if not unexplained:
        print("PASS: Busy upstream files", file=out)
        return True
    print("", file=out)
    print(f"After committing changes, rerun python3 tooling/ci/check_upstream_hotspots.py --base {base} --head HEAD", file=out)
    print("For each file still over budget, compare implementations in the PR description "
          "(docs/SOFT-FORK-ARCHITECTURE.md). Use at least 20 characters per field:", file=out)
    for path in sorted(unexplained):
        print(f"Hotspot: {path}", file=out)
        for label, prompt in COMPARISON.items():
            print(f"{label}: <{prompt}>", file=out)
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
