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
    # A file that conflicts with a directory is listed as "path~<commit>". Drop the
    # commit, or the same conflict looks new for every replayed revision.
    paths = {re.sub(f"~({base}|{upstream})$", "", p.decode("utf-8", errors="surrogateescape")) for p in fields[1:] if p}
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
    return parse_conflict_regions(data)


def parse_conflict_regions(data):
    if b"\0" in data:
        return None
    regions = []
    current = None
    marker_width = None
    separator = False
    for line in data.splitlines(keepends=True):
        opening = re.match(rb"^(<{7,}) ", line)
        closing = re.match(rb"^(>{7,}) ", line)
        if opening:
            if current is not None:
                return None
            current, marker_width, separator = [], len(opening[1]), False
        elif closing:
            if current is None or len(closing[1]) != marker_width or not separator:
                return None
            regions.append(b"".join(current))
            current = None
        elif current is not None:
            if line.rstrip(b"\r\n") == b"=" * marker_width:
                if separator:
                    return None
                separator = True
            current.append(line)
    return Counter(regions) if regions and current is None else None


def batch_conflict_regions(tree, paths):
    """Read the requested blobs in one Git invocation (NUL-safe paths/headers)."""
    names = sorted(paths)
    if not names:
        return {}
    queries = b"".join(tree.encode("ascii") + b":" + p.encode("utf-8", "surrogateescape") + b"\0" for p in names)
    proc = subprocess.run(["git", "cat-file", "--batch", "-Z"], cwd=fp.REPO, input=queries,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
    data, pos, result = proc.stdout, 0, {}
    for path in names:
        end = data.index(b"\0", pos)
        header = data[pos:end]
        pos = end + 1
        if header.endswith(b" missing"):
            result[path] = None
            continue
        match = re.fullmatch(rb"[0-9a-f]{40,64} (\w+) (\d+)", header)
        if not match:
            raise ValueError("Malformed cat-file batch header")
        size = int(match[2])
        end = pos + size
        if end >= len(data) or data[end] != 0:
            raise ValueError("Malformed cat-file batch body")
        result[path] = parse_conflict_regions(data[pos:end]) if match[1] == b"blob" else None
        pos = end + 1
    if pos != len(data):
        raise ValueError("Unexpected trailing cat-file batch records")
    return result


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


def region_lines(regions):
    """Count region-body lines, excluding the separator; not elapsed labor."""
    return sum(max(0, len(body.splitlines()) - 1) * count for body, count in regions.items())


def conflict_magnitude(before_tree, after_tree, before, after):
    """Compare every conflicted path, including indirect/shared paths.

    Marker bodies are never emitted. Multiset differences quantify changed
    bodies without inventing a one-to-one pairing. Counts are mechanical, not
    semantic. A shared conflict without readable regions (binary, or edited on
    one side and deleted on the other) is unchanged if both replays left the
    same file: the pull request did not affect it. Otherwise it is unknown.
    """
    rows = []
    left_entries, right_entries = (grade.tree_entries(fp, t) if before & after else {} for t in (before_tree, after_tree))
    left_regions, right_regions = batch_conflict_regions(before_tree, before), batch_conflict_regions(after_tree, after)
    for path in sorted(before | after):
        left = left_regions[path] if path in before else Counter()
        right = right_regions[path] if path in after else Counter()
        classification = "new_path" if path not in before else "removed_path" if path not in after else "shared_path"
        row = {"path": path, "classification": classification,
               "before_regions": None if left is None else sum(left.values()),
               "after_regions": None if right is None else sum(right.values())}
        entry = left_entries.get(path)
        if classification == "shared_path" and entry and entry == right_entries.get(path):
            row.update(added_bodies=0, removed_bodies=0, added_body_lines=0, removed_body_lines=0, outcome="unchanged")
        elif left is None or right is None:
            row.update(added_bodies=None, removed_bodies=None, added_body_lines=None, removed_body_lines=None,
                       outcome="unknown")
        else:
            added, removed = right - left, left - right
            row.update(added_bodies=sum(added.values()), removed_bodies=sum(removed.values()),
                       added_body_lines=region_lines(added), removed_body_lines=region_lines(removed),
                       outcome="changed" if added or removed else "unchanged")
        rows.append(row)
    known = [r for r in rows if r["outcome"] != "unknown"]
    # An unchanged opaque conflict has no region counts.
    measured = [r for r in known if r["before_regions"] is not None]
    totals = {field: sum(r[field] for r in measured) for field in
              ("before_regions", "after_regions", "added_bodies", "removed_bodies", "added_body_lines", "removed_body_lines")}
    totals.update(new_paths=len(after - before), removed_paths=len(before - after),
                  shared_paths=len(before & after),
                  shared_more_regions=sum(r["classification"] == "shared_path" and r["after_regions"] > r["before_regions"] for r in measured),
                  shared_fewer_regions=sum(r["classification"] == "shared_path" and r["after_regions"] < r["before_regions"] for r in measured),
                  shared_changed_same_count=sum(r["classification"] == "shared_path" and r["outcome"] == "changed" and
                                                r["before_regions"] == r["after_regions"] for r in measured),
                  unknown_paths=sum(r["outcome"] == "unknown" for r in rows),
                  measured_paths=len(known))
    return {"totals": totals, "paths": rows}


def integration_resolution(merge):
    """Compare an actual recorded two-parent upstream merge to its automatic replay.

    Changed paths that were not conflicted are separate adaptations. A binary
    numstat is unknown; textual deltas include removed markers and are only a
    proxy for resolution work. No attribution to individual PRs or labor time.
    """
    tree, conflicts = replay(merge["parent"], merge["upstream_parent"])
    paths = set(fp.paths_between(tree, merge["commit"]))
    raw = fp.git(f"--attr-source={merge['parent']}", "diff", "--no-ext-diff", "--no-textconv",
                 "--no-renames", "--numstat", "-z", tree, merge["commit"], "--")
    rows = []
    for record in raw.split(b"\0"):
        if not record:
            continue
        added, removed, path = record.split(b"\t", 2)
        name = path.decode("utf-8", errors="surrogateescape")
        rows.append({"path": name, "classification": "conflict_resolution" if name in conflicts else "adaptation",
                     "added_lines": None if added == b"-" else int(added),
                     "removed_lines": None if removed == b"-" else int(removed)})
    return {"merge": merge, "auto_conflicts": sorted(conflicts),
            "resolution_paths": sorted(paths & conflicts), "adaptation_paths": sorted(paths - conflicts),
            "unchanged_auto_conflicts": sorted(conflicts - paths), "path_deltas": rows}


def frozen_pairs(path, offset, limit):
    """Read an explicit frozen list of locally trusted immutable commit pairs."""
    with open(path, encoding="utf-8") as f:
        rows = json.load(f)
    keys = set()
    for row in rows:
        key = (row["pr"], row["lineage"])
        if key in keys or type(row["pr"]) is not int or row["lineage"] not in ("signal", "molly"):
            raise ValueError("Invalid/duplicate frozen pair identity")
        keys.add(key)
        for field in ("base", "head", "accepted", "upstream", "upgrade"):
            if not re.fullmatch(r"[0-9a-f]{40,64}", str(row[field])):
                raise ValueError("Frozen pair requires immutable commit IDs")
    return rows[offset:None if limit is None else offset + limit]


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
        # A grade against a recovered baseline is an estimate; do not mix it with recorded ones.
        row = grades.setdefault(result["lineage_grade"] if result["grade"] != "?" else "?", Counter(pairs=0, added_conflicts=0, changed_regions=0, unknown_regions=0))
        row["pairs"] += 1
        row["added_conflicts"] += bool(result["added"])
        row["changed_regions"] += bool(result["shared_regions_changed"])
        row["unknown_regions"] += bool(result["shared_regions_unknown"])
    return {"pairs": len(results), "failed": sum("error" in result for result in results),
            "ungraded": grades.get("?", Counter())["pairs"],
            "by_lineage_grade": {g: dict(grades[g]) for g in (*grade.GRADES, "?") if g in grades}}


def more_conflict_work(magnitude):
    """Did a pull request leave more to resolve at the next upgrade? None if that is not measurable.

    More means a newly conflicted path, or a longer textual conflict in a path
    that already conflicted. An edit that shortens a conflict is not more work.
    """
    if magnitude["totals"]["new_paths"] or any(
            (r["added_body_lines"] or 0) > (r["removed_body_lines"] or 0) for r in magnitude["paths"]):
        return True
    return None if magnitude["totals"]["unknown_paths"] else False


def outcome_table(results, history):
    """Count measured outcomes per lineage and grade. Counts only: no model and no forecast.

    Skips pull requests graded against a recovered or missing baseline, because
    their grades are estimates and new pull requests never have one.
    """
    pairs, lineages = set(), {}
    for result in results:
        pair = (result["pr"], result["lineage"])
        if pair in pairs or "error" in result or "magnitude" not in result:
            raise ValueError(f"PR #{pair[0]} ({pair[1]}) is duplicated, failed or has no magnitude")
        pairs.add(pair)
        if result["grade"] == "?":
            continue
        lineage = lineages.setdefault(result["lineage"], {"upgrades": set(), "grades": {}})
        lineage["upgrades"].add(result["upgrade"])
        row = lineage["grades"].setdefault(result["lineage_grade"], {"measured": 0, "more_work": 0, "unknown": 0})
        more = more_conflict_work(result["magnitude"])
        row["unknown" if more is None else "measured"] += 1
        row["more_work"] += bool(more)
    order = (*grade.GRADES, "?")
    return {"rubric": grade.RUBRIC, "history": history,
            "lineages": {kind: {"upgrades": len(row["upgrades"]),
                                "grades": {g: row["grades"][g] for g in order if g in row["grades"]}}
                         for kind, row in sorted(lineages.items(), reverse=True)}}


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
    parser.add_argument("--integrations", action="store_true",
                        help="Actual recorded upstream merge resolution evidence; --history may be a BASE..HEAD range")
    parser.add_argument("--outcomes-from", nargs="+", metavar="JSONL",
                        help="Print the outcome table for finished --magnitude replays of --history")
    args = parser.parse_args(argv)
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
        history = "..".join(fp.resolve(revision) for revision in args.history.split(".."))
        merges = fp.upstream_merges(history)[args.offset:]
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
    pair_iter = frozen_pairs(args.pairs, args.offset, args.limit) if args.pairs else samples(fp.resolve(args.history), args.per_window, args.windows)
    for sample in pair_iter:
        print(f"PR #{sample['pr']} ({sample['lineage']}): predicting", file=sys.stderr, flush=True)
        try:
            report = {} if args.magnitude_only else grade.analyze(fp, sample["base"], sample["head"], cache)
            # Predict on PR target/head; measure accepted delta vs the same
            # next upstream parent, without intervening unrelated PRs.
            print(f"PR #{sample['pr']}: replaying", file=sys.stderr, flush=True)
            before_tree, before = replay(sample["base"], sample["upstream"])
            after_tree, after = replay(sample["accepted"], sample["upstream"])
            outcome = compare(before, after)
            outcome["shared_touched"] = sorted((before & after) & set(fp.paths_between(sample["base"], sample["accepted"])))
            outcome.update(shared_region_outcomes(before_tree, after_tree, outcome["shared_touched"]))
            if args.magnitude or args.magnitude_only:
                outcome["magnitude"] = conflict_magnitude(before_tree, after_tree, before, after)
            results.append({**sample, "grade": report.get("grade", "?"),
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
