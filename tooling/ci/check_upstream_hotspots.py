#!/usr/bin/env python3
# Copyright 2026 Collie contributors
# SPDX-License-Identifier: AGPL-3.0-only
"""Keep edits to busy upstream files small enough to merge upstream releases cleanly.

A file is busy when the primary upstream changed it in at least ``--min-commits``
commits during the ``--days`` before the latest upstream release merged into the
base branch (or a verified pinned fork base when no upgrade merge is recorded yet).
The window is anchored to that commit's date. Recorded conflicts in that merge also
qualify.

Other upstream source files get ``max_other_hunks`` hunks. Both tiers allow
``max_replaced`` replacements. Larger changes require a per-file comparison in the
PR description.

Configuration lives in sibling ``fork_grader.toml`` (override with
``FORK_GRADER_CONFIG``).
"""
from __future__ import annotations

import argparse
from collections import Counter
from datetime import datetime, timedelta
import os
import re
import subprocess
import sys
from typing import NamedTuple

import fork_grader_config as fg_config


REVIEW_INSTRUCTION = (
    "Implement the best overall option. Compare correctness, user experience, maintainability and upstream "
    "compatibility. If another design wins, change the code instead of defending the current patch. "
    "Accept extra merge work for better quality. Prefer upstream compatibility when quality is comparable."
)
COMPARISON = {
    "Choice": "what you implemented and why it wins overall",
    "Alternative": "a viable alternative, what it improves and what it costs",
    "Compatibility": "how both options affect upstream behavior and future merges",
    "Evidence": "a test, measurement or specific code constraint supporting the tradeoff",
}
MIN_FIELD_CHARS = 20
# Repository to inspect; None means the current directory. fork_footprint.py sets this.
REPO_DIR = None


def get_config(config=None) -> fg_config.ForkGraderConfig:
    return config if config is not None else fg_config.load_config()


def investigations(cfg: fg_config.ForkGraderConfig) -> dict[str, str]:
    primary_name = cfg.primary_upstream.display_name
    owned = cfg.fork_owned_label
    return {
        "Scattered edits": "Check whether one shared hook can replace repeated edits without obscuring behavior.",
        "Replacements": "Identify which upstream behavior the rewrite takes over. Can the original implementation still handle it?",
        "Branching": f"Compare inline conditions with a {owned} helper. Test the upstream default and the {cfg.repo_label} path.",
        "Existing changes": f"Check whether an existing {cfg.repo_label} integration can be reused or simplified.",
        "Prior conflict": f"Review the last {primary_name} merge resolution and verify the behavior it preserved.",
        "Deletions": "Verify which removed behavior must stay removed on the next upgrade.",
    }


def git(*args):
    env = dict(os.environ, GIT_LITERAL_PATHSPECS="1")
    return subprocess.run(
        ["git", "-c", "core.quotePath=false", *args],
        cwd=REPO_DIR,
        check=True,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    ).stdout.decode("utf-8", errors="surrogateescape")


def resolve(ref):
    return git("rev-parse", "--verify", "--end-of-options", f"{ref}^{{commit}}").strip()


def is_ancestor(left, right):
    try:
        git("merge-base", "--is-ancestor", "--end-of-options", left, right)
        return True
    except subprocess.CalledProcessError as error:
        if error.returncode == 1:
            return False
        try:
            git("cat-file", "-e", "--end-of-options", f"{left}^{{commit}}")
        except subprocess.CalledProcessError:
            return False
        raise


def _latest_fork_base(ref, upstream: fg_config.UpstreamConfig):
    candidates = [oid for oid in sorted(upstream.fork_bases) if is_ancestor(oid, ref)]
    maxima = [
        oid for oid in candidates
        if not any(other != oid and is_ancestor(oid, other) for other in candidates)
    ]
    if len(maxima) != 1:
        return None
    return maxima[0]


def _latest_upstream_merge(ref, lineage_key, cfg):
    raw = git("log", "--merges", "--date-order", "--format=%P%x00%B%x00", "--end-of-options", ref)
    fields = raw.split("\0")
    for parents, message in zip(fields[0::2], fields[1::2]):
        parent_list = parents.split()
        if len(parent_list) != 2:
            continue
        match = cfg.match_upstream_trailer(message, lineage=lineage_key)
        if match:
            _, _, upstream_ref = match
            section = message.partition("Conflicts at merge time:")[2].strip().split("\n\n", 1)[0]
            conflicts = set(re.findall(r"^[-*] (.+) \([^)]+\)$", section, re.M))
            return parent_list[1], upstream_ref, conflicts
    return None, None, set()


def latest_upstream_release(ref, config=None):
    """Return the latest primary upstream parent, release name and recorded conflict paths.

    Falls back to a uniquely maximal verified ``fork_bases`` ancestor when no
    recorded merge commit exists in ``ref``.
    """
    cfg = get_config(config)
    parent, upstream_ref, conflicts = _latest_upstream_merge(ref, cfg.hotspot.primary_lineage, cfg)
    if parent:
        return parent, upstream_ref, conflicts
    fork_base = _latest_fork_base(ref, cfg.primary_upstream)
    if fork_base:
        return fork_base, f"fork-base@{fork_base[:12]}", set()
    return None, None, set()


latest_signal_release = latest_upstream_release


def upstream_churn(upstream_commit, days):
    """Count upstream commits per path in the window before ``upstream_commit``."""
    stamp = git("show", "-s", "--format=%cI", "--end-of-options", upstream_commit).strip()
    since = datetime.fromisoformat(stamp) - timedelta(days=days)
    raw = git(
        "log", f"--since={since.isoformat()}", "--format=%x01", "--name-only", "-z",
        "--no-renames", "--end-of-options", upstream_commit,
    )
    counts = Counter()
    for commit_block in raw.split("\x01")[1:]:
        counts.update({path.strip("\n") for path in commit_block.split("\0") if path.strip("\n")})
    return counts


signal_churn = upstream_churn


def range_has_upstream_merge(base, head, config=None):
    cfg = get_config(config)
    raw = git("log", "--merges", "--format=%P%x00%B%x00", "--end-of-options", f"{base}..{head}")
    fields = raw.split("\0")
    for parents, message in zip(fields[0::2], fields[1::2]):
        if len(parents.split()) == 2 and cfg.match_upstream_trailer(message):
            return True
    return False


def changed_paths(merge_base, head):
    raw = git("diff", "--name-only", "-z", "--no-renames", "--no-ext-diff", "--end-of-options", merge_base, head)
    return [path for path in raw.split("\0") if path]


class Edit(NamedTuple):
    hunks: int
    replaced: int
    inserted: int
    deleted: int
    decisions: int

    def over_budget(self, max_hunks=3, max_replaced=9):
        return self.hunks > max_hunks or self.replaced > max_replaced

    def summary(self):
        return (
            f"{self.hunks} {'hunk' if self.hunks == 1 else 'hunks'}, {self.replaced} replaced, "
            f"+{self.inserted} inserted, -{self.deleted} deleted, "
            f"{self.decisions} decision {'line' if self.decisions == 1 else 'lines'}"
        )


HUNK = re.compile(r"^@@ -\d+(?:,(\d+))? \+\d+(?:,(\d+))? @@")


def file_edit(base, merge_base, head, path, config=None):
    """Pair lines only within a contiguous edit. A nearby insertion is not a replacement."""
    cfg = get_config(config)
    raw = git(
        f"--attr-source={base}", "diff", "--no-ext-diff", "--no-textconv", "--no-color",
        "--unified=0", "--inter-hunk-context=0", "--no-renames", "--numstat", "-z", "--patch",
        "--end-of-options", merge_base, head, "--", path,
    )
    records, _, patches = raw.partition("\0\0")
    code = path.lower().endswith(cfg.hotspot.source_suffixes)
    decision_re = cfg.hotspot.decision_re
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
                if not content.startswith(("//", "/*", "*")) and decision_re.search(content):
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


def upstream_sources(base, upstream_commit, config=None):
    """Use exact paths in trusted upstream trees, never a PR's directory conventions."""
    cfg = get_config(config)
    suffixes = cfg.hotspot.source_suffixes
    refs = [upstream_commit]
    seen = {upstream_commit}
    for key in cfg.lineage_keys:
        if key == cfg.hotspot.primary_lineage:
            continue
        other_commit, _, _ = _latest_upstream_merge(base, key, cfg)
        if not other_commit:
            other_commit = _latest_fork_base(base, cfg.upstreams[key])
        if other_commit and other_commit not in seen:
            seen.add(other_commit)
            refs.append(other_commit)
    sources = set()
    for ref in refs:
        sources.update(
            path for path in git("ls-tree", "-r", "--name-only", "-z", ref).split("\0")
            if path.lower().endswith(suffixes) and not cfg.is_fork_owned(path)
        )
    return sources


class BusyFile(NamedTuple):
    path: str
    edit: Edit
    commits: int
    conflicted: bool
    limit: int = 3
    max_replaced: int = 9
    upstream_name: str = "upstream"

    def over_budget(self):
        return self.edit.over_budget(self.limit, self.max_replaced)

    def investigations(self, existing=False):
        if self.edit.hunks > self.limit:
            yield "Scattered edits"
        if self.edit.replaced > self.max_replaced:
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
        conflict = f", conflicted in last {self.upstream_name} merge" if self.conflicted else ""
        return (
            f"{self.edit.summary()}, limit {self.limit} hunks, {self.commits} {self.upstream_name} "
            f"{'commit' if self.commits == 1 else 'commits'}{conflict}"
        )


def busy_file_edits(base, head, days=None, min_commits=None, edits=None, max_hunks=None, config=None):
    """Return the release label and checked files, largest replacements first."""
    cfg = get_config(config)
    days = cfg.hotspot.days if days is None else days
    min_commits = cfg.hotspot.min_commits if min_commits is None else min_commits
    max_hunks = cfg.hotspot.max_busy_hunks if max_hunks is None else max_hunks
    max_other = cfg.hotspot.max_other_hunks
    max_replaced = cfg.hotspot.max_replaced
    primary_name = cfg.primary_upstream.display_name

    upstream_commit, release, conflicts = latest_upstream_release(base, config=cfg)
    if not upstream_commit:
        return None, []
    churn = upstream_churn(upstream_commit, days)
    merge_base = git("merge-base", "--end-of-options", base, head).strip()
    sources = upstream_sources(base, upstream_commit, config=cfg)
    rows = []
    for path in changed_paths(merge_base, head):
        if cfg.is_fork_owned(path) or cfg.is_generated(path):
            continue
        commits = churn.get(path, 0)
        busy = commits >= min_commits or path in conflicts
        if busy or path in sources:
            edit = edits[path] if edits and path in edits else file_edit(base, merge_base, head, path, config=cfg)
            rows.append(
                BusyFile(
                    path,
                    edit,
                    commits,
                    path in conflicts,
                    max_hunks if busy else max_other,
                    max_replaced,
                    primary_name,
                )
            )
    rows.sort(key=lambda row: (-row.edit.replaced, -row.edit.hunks, row.path))
    return release, rows


def check(base, head, reasons_text, days=None, min_commits=None, max_hunks=None, out=sys.stdout, config=None):
    cfg = get_config(config)
    days = cfg.hotspot.days if days is None else days
    min_commits = cfg.hotspot.min_commits if min_commits is None else min_commits
    max_hunks = cfg.hotspot.max_busy_hunks if max_hunks is None else max_hunks
    primary_name = cfg.primary_upstream.display_name
    tasks_text = investigations(cfg)

    base, head = resolve(base), resolve(head)
    if range_has_upstream_merge(base, head, config=cfg):
        print(f"SKIP: this range merges an upstream release; its own {primary_name} changes are not budgeted.", file=out)
        print("PASS: Busy upstream files", file=out)
        return True
    release, rows = busy_file_edits(base, head, days, min_commits, max_hunks=max_hunks, config=cfg)
    if release is None:
        print(f"SKIP: no verified {primary_name} baseline found in the base history.", file=out)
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
    print(
        f"Busy upstream files: {primary_name} changed them in {min_commits}+ commits during the {days} days "
        f"before {release}, or they conflicted in that merge. Limit {max_hunks} hunks. "
        f"Other upstream source files allow {cfg.hotspot.max_other_hunks} hunks. "
        f"Both allow {cfg.hotspot.max_replaced} replaced lines per file.",
        file=out,
    )
    for row in sorted(rows, key=lambda row: row.path not in unexplained):
        state = "ok"
        if row.over_budget():
            state = "over budget" if row.path in unexplained else "over budget, comparison provided"
        print(f"  {row.path}: {row.summary()} ({state})", file=out)
        if row.path in unexplained:
            for task in row.investigations():
                print(f"    {tasks_text[task]}", file=out)
    if not unexplained:
        print("PASS: Busy upstream files", file=out)
        return True
    print("", file=out)
    print(f"After committing changes, rerun python3 tooling/ci/check_upstream_hotspots.py --base {base} --head HEAD", file=out)
    print(
        f"For each file still over budget, compare implementations in the PR description "
        f"({cfg.docs_ref}). Use at least {MIN_FIELD_CHARS} characters per field:",
        file=out,
    )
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
    parser.add_argument("--days", type=int, default=None)
    parser.add_argument("--min-commits", type=int, default=None)
    parser.add_argument("--max-hunks", type=int, default=None)
    parser.add_argument(
        "--reasons-env",
        default=None,
        help="environment variable holding the pull request description",
    )
    args = parser.parse_args(argv)
    cfg = get_config()
    days = cfg.hotspot.days if args.days is None else args.days
    min_commits = cfg.hotspot.min_commits if args.min_commits is None else args.min_commits
    max_hunks = cfg.hotspot.max_busy_hunks if args.max_hunks is None else args.max_hunks
    reasons_env = cfg.reasons_env if args.reasons_env is None else args.reasons_env
    ok = check(
        args.base,
        args.head,
        os.environ.get(reasons_env, ""),
        days,
        min_commits,
        max_hunks,
        config=cfg,
    )
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
