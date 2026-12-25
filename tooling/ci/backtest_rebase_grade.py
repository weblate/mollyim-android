#!/usr/bin/env python3
# Copyright 2026 Collie contributors
# SPDX-License-Identifier: AGPL-3.0-only
"""Replay accepted PRs against the first later upstream revision per lineage.

Read-only with respect to refs/worktree (merge-tree writes disposable objects).
Only run on a trusted history. Never execute candidate code or infer semantic
correctness from absence of conflict paths.
"""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import json
import re
import subprocess
import sys

import fork_footprint as fp
import fork_grader_config as fg_config
import rebase_baselines as baselines
import rebase_grade as grade


def _get_config(config=None) -> fg_config.ForkGraderConfig:
    return config if config is not None else fg_config.load_config()


def replay(base, upstream):
    return grade.merge_tree_conflicts(fp.REPO, base, upstream)


def replay_conflicts(base, upstream):
    return replay(base, upstream)[1]


def conflict_regions(tree, path):
    """Extract textual conflict regions; ignore the variable commit labels."""
    try:
        data = fp.git("cat-file", "blob", f"{tree}:{path}")
    except subprocess.CalledProcessError:
        return None
    return parse_conflict_regions(data)


def parse_conflict_regions(data):
    return grade.parse_conflict_regions(data)


def batch_conflict_regions(tree, paths):
    """Read the requested blobs in one Git invocation (NUL-safe paths/headers)."""
    return grade.batch_conflict_regions(fp.REPO, tree, paths)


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
    return {
        "added": sorted(after - before),
        "removed": sorted(before - after),
        "shared_unresolved": sorted(before & after),
    }


def region_lines(regions):
    """Count region-body lines, excluding the separator; not elapsed labor."""
    return grade.region_lines(regions)


def conflict_magnitude(before_tree, after_tree, before, after):
    """Compare every conflicted path, including indirect/shared paths."""
    return grade.conflict_magnitude(fp, before_tree, after_tree, before, after)


def integration_resolution(merge):
    """Compare an actual recorded two-parent upstream merge to its automatic replay."""
    tree, conflicts = replay(merge["parent"], merge["upstream_parent"])
    paths = set(fp.paths_between(tree, merge["commit"]))
    raw = fp.git(
        f"--attr-source={merge['parent']}", "diff", "--no-ext-diff", "--no-textconv",
        "--no-renames", "--numstat", "-z", tree, merge["commit"], "--",
    )
    rows = []
    for record in raw.split(b"\0"):
        if not record:
            continue
        added, removed, path = record.split(b"\t", 2)
        name = path.decode("utf-8", errors="surrogateescape")
        rows.append({
            "path": name,
            "classification": "conflict_resolution" if name in conflicts else "adaptation",
            "added_lines": None if added == b"-" else int(added),
            "removed_lines": None if removed == b"-" else int(removed),
        })
    return {
        "merge": merge,
        "auto_conflicts": sorted(conflicts),
        "resolution_paths": sorted(paths & conflicts),
        "adaptation_paths": sorted(paths - conflicts),
        "unchanged_auto_conflicts": sorted(conflicts - paths),
        "path_deltas": rows,
    }


def frozen_pairs(path, offset, limit, config=None):
    """Read an explicit frozen list of locally trusted immutable commit pairs."""
    cfg = _get_config(config)
    allowed_lineages = set(cfg.lineage_keys)
    with open(path, encoding="utf-8") as f:
        rows = json.load(f)
    keys = set()
    for row in rows:
        key = (row["pr"], row["lineage"])
        if key in keys or type(row["pr"]) is not int or row["lineage"] not in allowed_lineages:
            raise ValueError("Invalid/duplicate frozen pair identity")
        keys.add(key)
        for field in ("base", "head", "accepted", "upstream", "upgrade"):
            if not re.fullmatch(r"[0-9a-f]{40,64}", str(row[field])):
                raise ValueError("Frozen pair requires immutable commit IDs")
    return rows[offset:None if limit is None else offset + limit]


def samples(history, per_window, windows, config=None):
    """Scan accepted PR merge commits backwards and stop at upstream parents and pins."""
    cfg = _get_config(config)
    lineage_kinds = cfg.lineage_keys
    known = {m["commit"]: m for m in fp.upstream_merges(history, config=cfg)}
    stop_oids = {m["upstream_parent"] for m in known.values()}
    for upstream in cfg.upstreams.values():
        for pin in upstream.pins:
            stop_oids.add(pin.commit)
        for oid in upstream.fork_bases:
            stop_oids.add(oid)
    stop_refs = [f"^{oid}" for oid in sorted(stop_oids) if baselines.is_ancestor(fp, oid, history)]

    scheduled, counts, seen_windows = {}, Counter(), defaultdict(set)
    log = fp.git("log", "--first-parent", "--merges", "--format=%H%x00%P%x00%s", history, *stop_refs).decode().splitlines()
    for line in log:
        commit, ps, title = line.split("\0", 2)
        parents = ps.split()
        if len(parents) != 2:
            continue
        base, head = parents
        introduced = set(fp.git("rev-list", "--merges", f"{base}..{commit}").decode().splitlines()) & known.keys()
        if introduced:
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
            yield {
                "pr": int(pr.group(1)),
                "base": base,
                "head": head,
                "accepted": commit,
                "lineage": kind,
                "upstream": upcoming["upstream_parent"],
                "upgrade": window,
            }
        if all(
            len(seen_windows[k]) >= windows and all(counts[k, w] >= per_window for w in seen_windows[k])
            for k in lineage_kinds
        ):
            break


def summarize(results):
    """Count outcomes per lineage grade. Only textual evidence, never a pass rate."""
    grades = {}
    for result in results:
        if "error" in result:
            continue
        graded = result["grade"] != "?" and result.get("evidence_status") in {"full", "fork_base"}
        row = grades.setdefault(
            result["lineage_grade"] if graded else "?",
            Counter(pairs=0, added_conflicts=0, changed_regions=0, unknown_regions=0),
        )
        row["pairs"] += 1
        row["added_conflicts"] += bool(result["added"])
        row["changed_regions"] += bool(result["shared_regions_changed"])
        row["unknown_regions"] += bool(result["shared_regions_unknown"])
    return {
        "pairs": len(results),
        "failed": sum("error" in result for result in results),
        "ungraded": grades.get("?", Counter())["pairs"],
        "by_lineage_grade": {g: dict(grades[g]) for g in (*grade.GRADES, "?") if g in grades},
    }


def more_conflict_work(magnitude):
    """Did a pull request leave more to resolve at the next upgrade? None if unmeasurable."""
    if magnitude["totals"]["new_paths"] or any(
        (r["added_body_lines"] or 0) > (r["removed_body_lines"] or 0) for r in magnitude["paths"]
    ):
        return True
    return None if magnitude["totals"]["unknown_paths"] else False


def outcome_table(results, history):
    """Count measured outcomes per lineage and grade. Counts only: no model and no forecast."""
    pairs, lineages = set(), {}
    for result in results:
        pair = (result["pr"], result["lineage"])
        if pair in pairs or "error" in result or "magnitude" not in result:
            raise ValueError(f"PR #{pair[0]} ({pair[1]}) is duplicated, failed or has no magnitude")
        pairs.add(pair)
        if result["grade"] == "?" or result.get("evidence_status") not in {"full", "fork_base"}:
            continue
        lineage = lineages.setdefault(result["lineage"], {"upgrades": set(), "grades": {}})
        lineage["upgrades"].add(result["upgrade"])
        row = lineage["grades"].setdefault(result["lineage_grade"], {"measured": 0, "more_work": 0, "unknown": 0})
        more = more_conflict_work(result["magnitude"])
        row["unknown" if more is None else "measured"] += 1
        row["more_work"] += bool(more)
    order = (*grade.GRADES, "?")
    return {
        "rubric": grade.RUBRIC,
        "history": history,
        "lineages": {
            kind: {
                "upgrades": len(row["upgrades"]),
                "grades": {g: row["grades"][g] for g in order if g in row["grades"]},
            }
            for kind, row in sorted(lineages.items(), reverse=True)
        },
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--history", default="HEAD")
    parser.add_argument("--per-window", type=int, default=6)
    parser.add_argument("--windows", type=int, default=2)
    parser.add_argument("--pairs", help="Frozen JSON pair list (trusted local history)")
    parser.add_argument("--offset", type=int, default=0, help="Skip this many pairs or integrations")
    parser.add_argument("--limit", type=int, help="Default: all remaining pairs or integrations")
    parser.add_argument("--magnitude", action="store_true", help="Include numeric conflict magnitude")
    parser.add_argument("--magnitude-only", action="store_true", help="Replay outcomes without rerunning grades")
    parser.add_argument(
        "--integrations",
        action="store_true",
        help="Actual recorded upstream merge resolution evidence; --history may be a BASE..HEAD range",
    )
    parser.add_argument(
        "--outcomes-from",
        nargs="+",
        metavar="JSONL",
        help="Print the outcome table for finished --magnitude replays of --history",
    )
    args = parser.parse_args(argv)
    cfg = _get_config()
    if args.outcomes_from:
        results = []
        for path in args.outcomes_from:
            with open(path, encoding="utf-8") as f:
                results += [json.loads(line) for line in f]
        print(json.dumps(outcome_table(results, fp.resolve(args.history)), indent=2))
        return 0
    if not (1 <= args.per_window <= 500 and 1 <= args.windows <= 10):
        parser.error("sample bounds exceeded")
    if args.offset < 0 or (args.limit is not None and args.limit < 1):
        parser.error("invalid frozen pair bounds")
    if args.integrations:
        if args.pairs:
            parser.error("--integrations and --pairs are mutually exclusive")
        parts = args.history.split("..")
        if len(parts) not in (1, 2):
            parser.error("--history must be a revision or BASE..HEAD range")
        history = "..".join(fp.resolve(revision) for revision in parts)
        merges = fp.upstream_merges(history, config=cfg)[args.offset:]
        merges = merges[:args.limit]
        errors = 0
        for merge in merges:
            try:
                result = integration_resolution(merge)
            except (OSError, ValueError, subprocess.CalledProcessError) as error:
                result = {"merge": merge, "error": str(error)}
                errors += 1
            print(json.dumps(result, ensure_ascii=True), flush=True)
        return 1 if errors or not merges else 0
    cache, results = {}, []
    pair_iter = (
        frozen_pairs(args.pairs, args.offset, args.limit, config=cfg)
        if args.pairs
        else samples(fp.resolve(args.history), args.per_window, args.windows, config=cfg)
    )
    for sample in pair_iter:
        print(f"PR #{sample['pr']} ({sample['lineage']}): predicting", file=sys.stderr, flush=True)
        try:
            report = {} if args.magnitude_only else grade.analyze(fp, sample["base"], sample["head"], cache, config=cfg)
            print(f"PR #{sample['pr']}: replaying", file=sys.stderr, flush=True)
            before_tree, before = replay(sample["base"], sample["upstream"])
            after_tree, after = replay(sample["accepted"], sample["upstream"])
            outcome = compare(before, after)
            outcome["shared_touched"] = sorted((before & after) & set(fp.paths_between(sample["base"], sample["accepted"])))
            outcome.update(shared_region_outcomes(before_tree, after_tree, outcome["shared_touched"]))
            if args.magnitude or args.magnitude_only:
                outcome["magnitude"] = conflict_magnitude(before_tree, after_tree, before, after)
            results.append({
                **sample,
                "grade": report.get("grade", "?"),
                "lineage_grade": report.get("lineages", {}).get(sample["lineage"], {}).get("grade", "?"),
                "evidence_status": report.get("evidence_status"),
                **outcome,
            })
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
