#!/usr/bin/env python3
"""Advisory estimate of *additional* upstream integration cost, not merge permission."""

import argparse
from collections import Counter
import json
import re
import subprocess

import check_upstream_hotspots as hot

GRADES = ("S", "A+", "A", "B", "C", "D", "F")
HISTORY_UPGRADES = 6
RUBRIC = "shadow-v1"
LOCALIZATION_PATH = re.compile(r"/res/values[^/]*/(?:strings|plurals)[0-9]*\.xml$")


def grade_rows(rows, owned_runtime=0, generated=0):
    """Strict ceilings: a serious signal cannot be averaged away."""
    ceilings = []

    def cap(grade, reason):
        ceilings.append((GRADES.index(grade), reason))

    active = [r for r in rows if not r["restored"] and not r["generated"]]
    # Separate translation/resource work from source rewrites, but count its
    # scatter: a localization batch can still have mechanical conflicts.
    source = [r for r in active if not r["localization"]]
    hunks = sum(r["hunks"] for r in active)
    lines = sum(r["lines"] for r in source)
    replacements = sum(r["replaced"] + r["deleted"] for r in source)
    localization_lines = sum(r["lines"] for r in active if r["localization"])
    if owned_runtime:
        cap("A+", "Collie-owned runtime changes: semantic API coupling not measured")
    if generated:
        cap("A+", "Generated paths changed; regeneration/validation still required")
    if active:
        cap("A+", "Non-restoring upstream edits")
    if len(active) > 1 or hunks > 1 or lines > 3 or replacements:
        cap("A", "More than a single tiny insertion or replacement of upstream behavior")
    if len(active) > 3 or hunks > 4 or lines > 12 or replacements > 3:
        cap("B", "Multiple seams or changed upstream behavior")
    if len(active) > 6 or hunks > 10 or lines > 40 or replacements > 12:
        cap("C", "Scattered edits or substantial upstream divergence")
    if len(active) > 15 or hunks > 30 or lines > 120 or replacements > 50:
        cap("D", "Broad integration surface or rewrite")
    for limit, ceiling in ((20, "A"), (100, "B"), (300, "C"), (1500, "D")):
        if localization_lines > limit:
            cap(ceiling, "Volume of edits in upstream localization resources")
    if len(source) > 40 or lines > 400 or replacements > 200:
        cap("F", "Extensive upstream implementation changes")
    for row in active:
        if row["churn"] >= hot.DEFAULT_MIN_COMMITS or row["prior_conflicts"]:
            cap("B", "Busy or previously conflicted upstream path")
        if row["prior_conflicts"] >= 2:
            cap("C", "Conflicted in multiple distinct upstream upgrades")
        if row["opaque"]:
            cap("D", "Binary, mode-only or otherwise unmeasured upstream edit")
        if row["copied"]:
            cap("C", "Exact upstream content copied to a new path")
        if row["deleted_file"] and not row["localization"]:
            cap("D", "Upstream file removed or relocated")
    rank = max((n for n, _ in ceilings), default=0)
    return {"grade": GRADES[rank], "reasons": sorted({reason for n, reason in ceilings if n == rank}),
            "paths": len(active), "hunks": hunks,
            "restored": sum(r["restored"] for r in rows), "generated": generated,
            "localization": sum(r["localization"] for r in active)}


def analyze(fp, base, head, cache=None):
    """Use immutable history at the PR's origin, not the PR's own claims.

    fp supplies the existing trusted footprint Git helpers. Cache is scoped to
    a single repository/backtest; results contain no PR body or waiver input.
    """
    cache = {} if cache is None else cache
    base, head = fp.resolve(base), fp.resolve(head)
    origin = fp.git("merge-base", base, head).decode().strip()
    hot.REPO_DIR = fp.REPO
    if hot.git("rev-parse", "--is-shallow-repository").strip() == "true":
        return {"grade": "?", "reason": "Shallow history", "base": base, "head": head}
    if hot.range_has_upstream_merge(origin, head):
        return {"grade": "?", "reason": "Upstream integration PR; evaluate actual resolutions separately",
                "base": base, "head": head}

    def cached(key, getter):
        if key not in cache:
            cache[key] = getter()
        return cache[key]

    history = cached(("history", origin), lambda: fp.upstream_merges(origin))
    refs = fp.latest_upstreams(history)
    if set(refs) != {"signal", "molly"}:
        return {"grade": "?", "reason": "Both upstream baselines are required", "base": base, "head": head}

    def tree(ref):
        return cached(("tree", ref), lambda: tree_entries(fp, ref))

    # Only the current and recent historical upstream path identities are used.
    # This prevents a retained, previously renamed/removed upstream file from
    # being mistaken for new Collie-owned code.
    histories = {kind: [m for m in history if m["kind"] == kind][:HISTORY_UPGRADES]
                 for kind in refs}
    upstream = {kind: tree(ref) for kind, ref in refs.items()}
    historical = {kind: set().union(*(tree(m["upstream_parent"]) for m in merges))
                  for kind, merges in histories.items()}
    before, after = tree(origin), tree(head)
    changed = fp.paths_between(origin, head)
    # Batch missing blobs in a partial clone before per-path hunk reads.
    fp.git(f"--attr-source={origin}", "diff", "--numstat", "--no-ext-diff", "--no-textconv", "--no-renames", origin, head, "--")
    all_paths = set().union(*historical.values())
    # Exact copied blobs are a lower bound on copied implementations. Empty
    # blobs and very common identical resource files are not treated as code.
    source_blobs = {kind: {entry[1] for p, entry in t.items() if p.endswith(hot.SOURCE_SUFFIXES)}
                    for kind, t in upstream.items()}
    edits = {}
    rows_by_kind = {}
    generated = sum(bool(hot.GENERATED_PATH_RE.match(p)) for p in changed)
    owned_runtime = sum(p not in all_paths and not p.startswith(("tooling/", "docs/", "website/", "fastlane/", ".github/"))
                        and not re.search(r"/src/(?:test|androidTest|testFixtures)/", p)
                        and (fp.runtime_path(p) or p.endswith((".c", ".cc", ".cpp", ".h", ".rs"))) for p in changed)
    for kind, ref in refs.items():
        churn = cached(("churn", ref), lambda: hot.signal_churn(ref, hot.DEFAULT_DAYS))
        occurrences = Counter()
        for merge in histories[kind]:
            section = merge_message_section(fp, merge, cache)
            occurrences.update(section)
        rows = []
        for path in changed:
            copied = (path not in all_paths and path.endswith(hot.SOURCE_SUFFIXES)
                      and path in after and after[path][1] in source_blobs[kind] and before.get(path) != after.get(path))
            if path not in historical[kind] and not copied:
                continue
            is_generated = bool(hot.GENERATED_PATH_RE.match(path))
            # No numerical credit for a partially reduced diff unless the
            # resulting blob is exactly the upstream blob (or deletion).
            restored = (not copied and before.get(path) != upstream[kind].get(path)
                        and after.get(path) == upstream[kind].get(path))
            if path not in edits:
                edits[path] = hot.file_edit(origin, origin, head, path)
            edit = edits[path]
            row = {"path": path, "hunks": edit.hunks, "lines": edit.replaced + edit.inserted + edit.deleted,
                   "replaced": edit.replaced, "deleted": edit.deleted, "churn": churn.get(path, 0),
                   "prior_conflicts": occurrences[path], "restored": restored, "generated": is_generated,
                   "localization": bool(LOCALIZATION_PATH.search(path)),
                   "opaque": not edit.hunks, "copied": copied,
                   "deleted_file": path in before and path not in after}
            rows.append(row)
        rows_by_kind[kind] = rows

    lineage = {kind: grade_rows(rows, owned_runtime, generated) for kind, rows in rows_by_kind.items()}
    # Overall union adds breadth spanning both lineages. A restoration in one
    # lineage never hides a new divergence in the other.
    union = {}
    for rows in rows_by_kind.values():
        for row in rows:
            path = row["path"]
            if path not in union:
                union[path] = dict(row)
                continue
            prior = union[path]
            for field in ("opaque", "copied", "deleted_file"):
                prior[field] |= row[field]
            for field in ("churn", "prior_conflicts"):
                prior[field] = max(prior[field], row[field])
            prior["restored"] &= row["restored"]
    total = grade_rows(list(union.values()), owned_runtime, generated)
    drivers = []
    for path, row in union.items():
        ranked = grade_rows([row])
        if ranked["grade"] != "S":
            drivers.append({"path": path, "grade": ranked["grade"], "hunks": row["hunks"],
                            "churn": row["churn"], "prior_conflicts": row["prior_conflicts"],
                            "reasons": ranked["reasons"]})
    drivers.sort(key=lambda r: (-GRADES.index(r["grade"]), -r["hunks"], -r["churn"], r["path"]))
    debt = {}
    for kind, t in upstream.items():
        touched = sorted(historical[kind] & set(changed))
        debt[kind] = {"before": sum(before.get(p) != t.get(p) for p in touched),
                      "after": sum(after.get(p) != t.get(p) for p in touched),
                      "before_text_lines": text_delta(fp, refs[kind], origin, touched, origin),
                      "after_text_lines": text_delta(fp, refs[kind], head, touched, origin)}
    return {**total, "base": base, "head": head, "origin": origin, "rubric": RUBRIC,
            "lineages": lineage, "upstreams": refs, "debt": debt, "owned_runtime": owned_runtime,
            "rows": rows_by_kind, "drivers": drivers, "confidence": "low" if base != origin or any(len(m) < 3 for m in histories.values()) else "moderate"}


def tree_entries(fp, ref):
    entries = {}
    for record in fp.git("ls-tree", "-r", "-z", "--full-tree", ref).split(b"\0"):
        if record:
            metadata, path = record.split(b"\t", 1)
            mode, _kind, oid = metadata.split()
            entries[path.decode("utf-8", errors="surrogateescape")] = (mode, oid)
    return entries


def text_delta(fp, upstream, revision, paths, attr_source):
    """Added + removed lines on the same paths, not a semantic measure."""
    total = 0
    for offset in range(0, len(paths), 100):
        batch = paths[offset:offset + 100]
        # Literal paths and trusted attributes; no custom diff/textconv.
        raw = fp.git(f"--attr-source={attr_source}", "--literal-pathspecs", "diff", "--no-ext-diff",
                     "--no-textconv", "--no-renames", "--numstat", "-z", upstream, revision, "--", *batch)
        for record in raw.split(b"\0"):
            if not record:
                continue
            added, deleted, path = record.split(b"\t", 2)
            if path.decode("utf-8", errors="surrogateescape") not in batch:
                continue
            if b"-" in (added, deleted):
                return None
            total += int(added) + int(deleted)
    return total


def merge_message_section(fp, merge, cache):
    key = ("conflicts", merge["commit"])
    if key not in cache:
        msg = fp.git("show", "-s", "--format=%B", merge["commit"]).decode(errors="replace")
        section = re.search(r"Conflicts at merge time:\s*(.*?)(?:\n\n|\Z)", msg, re.S)
        cache[key] = fp.conflict_paths(section.group(1)) if section else set()
    return cache[key]


def render(report, inline_code=None):
    if report["grade"] == "?":
        return [f"## Rebase burden: ? (advisory)", "", report["reason"], ""]
    lineage = report["lineages"]
    debt = report["debt"]
    lines = [f"## Rebase burden: {report['grade']} (advisory; {report['confidence']} confidence)", "",
            f"- Signal: **{lineage['signal']['grade']}** · Molly: **{lineage['molly']['grade']}**",
            f"- {report['paths']} non-restoring upstream paths, {report['hunks']} hunks; {report['restored']} restored, "
            f"{report['generated']} generated, {report['localization']} localization paths.",
            "- Changed-path cumulative divergence (files): " + "; ".join(
                f"{kind} {d['before']} → {d['after']}" for kind, d in debt.items()) + ".",
            "- Changed-path text delta (added + removed lines): " + "; ".join(
                f"{kind} {d['before_text_lines'] if d['before_text_lines'] is not None else 'unknown'} → "
                f"{d['after_text_lines'] if d['after_text_lines'] is not None else 'unknown'}"
                for kind, d in debt.items()) + ".",
            "- Grade ceiling: " + ("; ".join(report["reasons"]) or "No measured added upstream edits") + ".",
            "- Structural estimate only; clean text merges do not establish API or behavioral compatibility. "
            "Existing merge policy remains independent; explanations cannot raise the grade.", ""]
    if inline_code is not None and report["drivers"]:
        lines += ["Highest individual path ceilings (aggregate breadth can lower the overall grade):", ""]
        for item in report["drivers"][:5]:
            lines.append(f"- {inline_code(item['path'])}: {item['grade']} · {item['hunks']} hunks · "
                         f"{item['churn']} upstream commits · {item['prior_conflicts']} recorded conflicting upgrades")
        lines.append("")
    return lines


def safe_analyze(fp, base, head):
    try:
        return analyze(fp, base, head)
    except (OSError, ValueError, subprocess.CalledProcessError):
        return {"grade": "?", "reason": "Grade unavailable: incomplete Git evidence", "base": base, "head": head}


def main():
    import fork_footprint as fp
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", required=True)
    parser.add_argument("--head", default="HEAD")
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args()
    report = safe_analyze(fp, args.base, args.head)
    print(json.dumps(report, ensure_ascii=True) if args.json else "\n".join(render(report, fp.inline_code)))


if __name__ == "__main__":
    main()
