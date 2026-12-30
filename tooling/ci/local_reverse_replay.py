#!/usr/bin/env python3
"""Compare historical conflict sizes for changed paths in a trusted checkout."""

import argparse
from collections import Counter
import re
import subprocess

import fork_footprint as fp
import rebase_grade as grade


def reverse_merge_tree(repo, latest, revision, prior):
    """Replay the same upstream change backwards on both sides of a PR."""
    result = subprocess.run(
        ["git", f"--attr-source={revision}", "-c", "core.hooksPath=/dev/null",
         "-c", "core.fsmonitor=false", "-c", "merge.conflictStyle=merge",
         "merge-tree", "--write-tree", "--name-only", "--no-messages", "-z",
         f"--merge-base={latest}", revision, prior],
        cwd=repo, stdout=subprocess.PIPE,
    )
    tree, *paths = result.stdout.split(b"\0")
    # Git can append a revision to a path displaced by a directory/file conflict.
    suffix = re.compile(rf"~(?:{revision}|{prior})$")
    conflicts = {suffix.sub("", p.decode("utf-8", "surrogateescape")) for p in paths if p}
    if result.returncode != int(bool(conflicts)) or not re.fullmatch(rb"[0-9a-f]{40,64}", tree):
        raise ValueError("Git did not return a valid reverse replay")
    return tree.decode("ascii"), conflicts


def measure_window(repo, latest, prior, base, head, paths):
    targets = set(paths)
    # Reverse replay can put a selected file's conflict at its old upstream
    # name. Detect renames across the full trees before filtering by path.
    renames = subprocess.check_output(
        ["git", "diff", "--no-ext-diff", "--no-textconv", "--find-renames",
         "--diff-filter=R", "--name-status", "-z", latest, prior, "--"],
        cwd=repo,
    )
    fields = iter(renames.decode("utf-8", "surrogateescape").split("\0")[:-1])
    for _, current, previous in zip(fields, fields, fields, strict=True):
        if current in targets:
            targets.add(previous)
    sides = []
    counts = []
    for rev in (base, head):
        tree, conflicts = reverse_merge_tree(repo, latest, rev, prior)
        counts.append(len(conflicts))
        sides.append(grade.batch_conflict_regions(repo, tree, conflicts & targets))
    before, after = sides
    return {
        "repo_conflicting_paths_before": counts[0],
        "repo_conflicting_paths_after": counts[1],
        "target_paths": compare_paths(before, after),
    }


def compare_paths(before, after):
    rows = {}
    for path in sorted(before.keys() | after.keys()):
        row = {}
        for side, paths in (("before", before), ("after", after)):
            # Missing means clean. None means Git reported a conflict without
            # measurable markers (e.g. modify/delete), never a one-region edit.
            regions = paths.get(path, Counter())
            if regions is None:
                count = lines = largest = None
            else:
                count = sum(regions.values())
                lines = grade.region_lines(regions)
                # Each distinct body contains one separator. Multiplicity
                # affects the total, never the size of the largest block.
                largest = max((len(body.splitlines()) - 1 for body in regions), default=0)
            row[f"regions_{side}"] = count
            row[f"region_lines_{side}"] = lines
            row[f"largest_block_{side}"] = largest
        rows[path] = row
    return rows


def describe(row):
    def pair(key):
        return f"{row[key + '_before']}->{row[key + '_after']}"

    if None in (row["regions_before"], row["regions_after"]):
        def side(key):
            count = row[f"regions_{key}"]
            if count is None:
                return "unmeasured conflict"
            if not count:
                return "clean"
            return f"{count} regions, {row[f'region_lines_{key}']} body lines, largest {row[f'largest_block_{key}']} lines"
        return f"{side('before')} -> {side('after')}"

    text = (f"regions {pair('regions')}, body lines {pair('region_lines')}, "
            f"largest block {pair('largest_block')} lines")
    if row["regions_after"] < row["regions_before"]:
        if row["largest_block_after"] > row["largest_block_before"]:
            text += " (fewer regions, larger block)"
        elif row["region_lines_after"] > row["region_lines_before"]:
            text += " (fewer regions, more conflict lines)"
    return text


def report_lines(rows):
    if not rows:
        yield "No conflicts on the selected paths."
        return
    for path, row in rows.items():
        yield f"{path}: {describe(row)}"
    if len(rows) > 1 and all(None not in row.values() for row in rows.values()):
        totals = {}
        for side in ("before", "after"):
            totals[f"regions_{side}"] = sum(row[f"regions_{side}"] for row in rows.values())
            totals[f"region_lines_{side}"] = sum(row[f"region_lines_{side}"] for row in rows.values())
            totals[f"largest_block_{side}"] = max(row[f"largest_block_{side}"] for row in rows.values())
        yield f"Total: {describe(totals)}"


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", required=True, help="PR base or first parent of the merge")
    parser.add_argument("--head", default="HEAD")
    parser.add_argument("--latest", required=True, help="integrated upstream revision")
    parser.add_argument("--prior", required=True, help="earlier upstream revision to replay")
    parser.add_argument("--paths", nargs="+", help="limit to exact repository paths (default: changed paths)")
    args = parser.parse_args(argv)
    try:
        base, head, latest, prior = map(fp.resolve, (args.base, args.head, args.latest, args.prior))
        paths = args.paths or fp.paths_between(base, head)
        window = measure_window(fp.REPO, latest, prior, base, head, paths)
    except (ValueError, subprocess.CalledProcessError) as error:
        parser.error(str(error))
    print(f"Reverse replay {latest[:10]} -> {prior[:10]} on {base[:10]} vs {head[:10]}")
    for line in report_lines(window["target_paths"]):
        print(line)


if __name__ == "__main__":
    main()
