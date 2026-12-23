#!/usr/bin/env python3
"""Replay accepted PRs against the first later upstream revision per lineage.

Read-only with respect to refs/worktree (merge-tree writes disposable objects).
Only run on a trusted history. Never execute candidate code or infer semantic
correctness from absence of conflict paths.
"""
import argparse
from collections import Counter, defaultdict
import json
import re
import subprocess
import sys

import fork_footprint as fp
import rebase_grade as grade


def replay(base, upstream):
    # --no-messages removes the informational block so NUL records are only
    # the result tree and conflict names. The exit status distinguishes a
    # successful merge, a conflicted merge, and a real invocation error.
    # Attributes come from the replayed revision, not the current checkout.
    result = subprocess.run(["git", f"--attr-source={base}", "-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false",
                             "-c", "merge.conflictStyle=merge", "merge-tree", "--write-tree", "--name-only", "--no-messages", "-z", base, upstream],
                            cwd=fp.REPO, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if result.returncode not in (0, 1):
        raise ValueError("merge-tree did not produce a valid replay")
    fields = result.stdout.split(b"\0")
    if not fields or not re.fullmatch(b"[0-9a-f]{40,64}", fields[0]):
        raise ValueError("merge-tree output missing result tree")
    paths = {p.decode("utf-8", errors="surrogateescape") for p in fields[1:] if p}
    if bool(paths) != (result.returncode == 1):
        raise ValueError("merge-tree conflict status disagrees with paths")
    return fields[0].decode("ascii"), paths


def replay_conflicts(base, upstream):
    return replay(base, upstream)[1]


def conflict_regions(tree, path):
    """Extract textual conflict regions; ignore the variable commit labels.

    Binary, delete/modify and other non-text conflicts remain unknown.
    """
    try:
        data = fp.git("cat-file", "blob", f"{tree}:{path}")
    except subprocess.CalledProcessError:
        return None
    if b"\0" in data:
        return None
    regions = []
    current = None
    for line in data.splitlines(keepends=True):
        if re.match(rb"^<{7,} ", line):
            if current is not None:
                return None
            current = []
        elif re.match(rb"^>{7,} ", line):
            if current is None:
                return None
            regions.append(b"".join(current))
            current = None
        elif current is not None:
            current.append(line)
    return Counter(regions) if regions and current is None else None


def shared_region_outcomes(before_tree, after_tree, touched):
    result = {"shared_regions_changed": [], "shared_regions_more": [], "shared_regions_unknown": []}
    for path in sorted(touched):
        before, after = conflict_regions(before_tree, path), conflict_regions(after_tree, path)
        if before is None or after is None:
            result["shared_regions_unknown"].append(path)
        elif before != after:
            result["shared_regions_changed"].append(path)
            if sum(after.values()) > sum(before.values()):
                result["shared_regions_more"].append(path)
    return result


def compare(before, after):
    return {"added": sorted(after - before), "removed": sorted(before - after),
            "shared_unresolved": sorted(before & after)}


def samples(history, per_window, windows):
    # Scan accepted PR merge commits backwards. Track first *later* upstream
    # integration separately per lineage, including inner upgrade merges.
    known = {m["commit"]: m for m in fp.upstream_merges(history)}
    scheduled, counts, seen_windows = {}, Counter(), defaultdict(set)
    log = fp.git("log", "--first-parent", "--merges", "--format=%H%x00%P%x00%s", history).decode().splitlines()
    for line in log:
        commit, ps, title = line.split("\0", 2)
        parents = ps.split()
        if len(parents) != 2:
            continue
        base, head = parents
        introduced = set(fp.git("rev-list", "--merges", f"{base}..{commit}").decode().splitlines()) & known.keys()
        if introduced:
            # Ignore the upgrade PR itself. Pick the earliest newly introduced
            # integration for a lineage if an outer merge bundles several.
            for kind in {known[i]["kind"] for i in introduced}:
                candidates = [m for m in reversed(list(known.values())) if m["commit"] in introduced and m["kind"] == kind]
                scheduled[kind] = candidates[0]
            continue
        pr = re.match(r"Merge pull request #(\d+)\b", title)
        if not pr:
            continue
        for kind, upcoming in sorted(scheduled.items()):
            window = upcoming["commit"]
            if window not in seen_windows[kind] and len(seen_windows[kind]) >= windows:
                continue
            seen_windows[kind].add(window)
            if counts[kind, window] >= per_window:
                continue
            counts[kind, window] += 1
            yield {"pr": int(pr.group(1)), "base": base, "head": head, "accepted": commit,
                   "lineage": kind, "upstream": upcoming["upstream_parent"], "upgrade": window}
        if all(len(seen_windows[k]) >= windows and all(counts[k, w] >= per_window for w in seen_windows[k])
               for k in ("signal", "molly")):
            break


def summarize(results):
    """Count outcomes per lineage grade. Only textual evidence, never a pass rate."""
    grades = {}
    for result in results:
        if "error" in result:
            continue
        row = grades.setdefault(result["lineage_grade"], Counter(pairs=0, added_conflicts=0, changed_regions=0, unknown_regions=0))
        row["pairs"] += 1
        row["added_conflicts"] += bool(result["added"])
        row["changed_regions"] += bool(result["shared_regions_changed"])
        row["unknown_regions"] += bool(result["shared_regions_unknown"])
    return {"pairs": len(results), "failed": sum("error" in result for result in results),
            "ungraded": grades.get("?", Counter())["pairs"],
            "by_lineage_grade": {g: dict(grades[g]) for g in (*grade.GRADES, "?") if g in grades}}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--history", default="HEAD")
    parser.add_argument("--per-window", type=int, default=6)
    parser.add_argument("--windows", type=int, default=2)
    args = parser.parse_args(argv)
    if not (1 <= args.per_window <= 50 and 1 <= args.windows <= 10):
        parser.error("sample bounds exceeded")
    cache, results = {}, []
    for sample in samples(fp.resolve(args.history), args.per_window, args.windows):
        print(f"PR #{sample['pr']} ({sample['lineage']}): predicting", file=sys.stderr, flush=True)
        try:
            report = grade.analyze(fp, sample["base"], sample["head"], cache)
            # Predict on PR target/head; measure accepted delta vs the same
            # next upstream parent, without intervening unrelated PRs.
            print(f"PR #{sample['pr']}: replaying", file=sys.stderr, flush=True)
            before_tree, before = replay(sample["base"], sample["upstream"])
            after_tree, after = replay(sample["accepted"], sample["upstream"])
            outcome = compare(before, after)
            outcome["shared_touched"] = sorted((before & after) & set(fp.paths_between(sample["base"], sample["accepted"])))
            outcome.update(shared_region_outcomes(before_tree, after_tree, outcome["shared_touched"]))
            results.append({**sample, "grade": report["grade"],
                            "lineage_grade": report.get("lineages", {}).get(sample["lineage"], {}).get("grade", "?"),
                            **outcome})
        except (OSError, ValueError, subprocess.CalledProcessError) as error:
            results.append({**sample, "error": str(error)})
        print(json.dumps(results[-1], ensure_ascii=True), flush=True)
    summary = summarize(results)
    print(json.dumps({"summary": summary}, ensure_ascii=True), file=sys.stderr)
    if not results:
        print("No replayable pull requests found; this is not a pass.", file=sys.stderr)
    return 1 if not results or summary["failed"] else 0


if __name__ == "__main__":
    sys.exit(main())
