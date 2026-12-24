#!/usr/bin/env python3
"""Advisory estimate of *additional* upstream integration cost, not merge permission."""

import argparse
from collections import Counter
import json
from pathlib import Path
import re
import sys
import traceback

import check_upstream_hotspots as hot
import rebase_baselines as baselines

GRADES = ("S", "A+", "A", "B", "C", "D", "F")
HISTORY_UPGRADES = 6
MIN_CONFIDENT_UPGRADES = 3
RUBRIC = "shadow-v1"
OUTCOMES_PATH = Path(__file__).with_name("rebase_outcomes.json")
MIN_TRACK_RECORD = 10
MAX_DRIVERS = 5
UNAVAILABLE = "Grade unavailable; see the log for the cause"
SHALLOW = ("Shallow history; fetch the full history first: "
           "`git fetch --unshallow --filter=blob:none origin`")
LOCALIZATION_PATH = re.compile(r"/res/values[^/]*/(?:strings|plurals)[0-9]*\.xml$")


# Exceeding any limit applies the ceiling: paths, hunks, changed source lines,
# and replaced or deleted source lines.
SPREAD_CEILINGS = (
    ("A", 1, 1, 3, 0, "More than a single tiny insertion or replacement of upstream behavior"),
    ("B", 3, 4, 12, 3, "Multiple seams or changed upstream behavior"),
    ("C", 6, 10, 40, 12, "Scattered edits or substantial upstream divergence"),
    ("D", 15, 30, 120, 50, "Broad integration surface or rewrite"),
)
LOCALIZATION_SPREAD = "Edits spread across upstream localization resources"
COMBINED_SPREAD = "Combined spread of source and localization edits"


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
    source_hunks = sum(r["hunks"] for r in source)
    lines = sum(r["lines"] for r in source)
    replacements = sum(r["replaced"] + r["deleted"] for r in source)
    localization_lines = sum(r["lines"] for r in active if r["localization"])
    if owned_runtime:
        cap("A+", "Collie-owned runtime changes: semantic API coupling not measured")
    if generated:
        cap("A+", "Generated paths changed; regeneration/validation still required")
    if active:
        cap("A+", "Non-restoring upstream edits")
    for ceiling, max_paths, max_hunks, max_lines, max_replacements, reason in SPREAD_CEILINGS:
        if len(source) > max_paths or source_hunks > max_hunks or lines > max_lines or replacements > max_replacements:
            cap(ceiling, reason)
        elif len(active) > max_paths or hunks > max_hunks:
            # Do not describe a translation batch as a source rewrite.
            cap(ceiling, COMBINED_SPREAD if source else LOCALIZATION_SPREAD)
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
        return {"grade": "?", "reason": SHALLOW, "base": base, "head": head}
    if hot.range_has_upstream_merge(origin, head):
        return {"grade": "?", "reason": ("This merges an upstream release, so its conflict resolutions need review instead of a grade. List them "
                           "with `backtest_rebase_grade.py --integrations --limit 1 --history <head>`"),
                "base": base, "head": head}

    def cached(key, getter):
        if key not in cache:
            cache[key] = getter()
        return cache[key]

    history = cached(("history", origin), lambda: fp.upstream_merges(origin))
    refs = dict(fp.latest_upstreams(history))
    evidence = {kind: {"source": "recorded_merge", "upstream_parent": ref,
                       "ref": next((m["ref"] for m in history if m["kind"] == kind), "")} for kind, ref in refs.items()}
    for kind in sorted({"signal", "molly"} - refs.keys()):
        pin = cached(("recovered", origin, kind), lambda: baselines.recover(fp, origin, kind))
        if pin:
            refs[kind] = pin["upstream_parent"]
            evidence[kind] = pin
    if not refs:
        return {"grade": "?", "reason": "No verified reachable upstream baseline", "base": base, "head": head,
                "lineages": {}, "baseline_evidence": {}, "evidence_status": "unavailable"}
    full = set(refs) == {"signal", "molly"} and all(e["source"] == "recorded_merge" for e in evidence.values())

    def tree(ref):
        return cached(("tree", ref), lambda: tree_entries(fp, ref))

    # Only the current and recent historical upstream path identities are used.
    # This prevents a retained, previously renamed/removed upstream file from
    # being mistaken for new Collie-owned code.
    histories = {kind: [m for m in history if m["kind"] == kind][:HISTORY_UPGRADES]
                 for kind in refs}
    upstream = {kind: tree(ref) for kind, ref in refs.items()}
    historical = {kind: set(upstream[kind]).union(*(tree(m["upstream_parent"]) for m in merges))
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
            entries = (before.get(path), after.get(path), upstream[kind].get(path))
            restoration, delta = (None, None) if copied else path_restoration(fp, origin, head, ref, path, *entries)
            if path not in edits:
                edits[path] = hot.file_edit(origin, origin, head, path)
            edit = edits[path]
            row = {"path": path, "hunks": edit.hunks, "lines": edit.replaced + edit.inserted + edit.deleted,
                   "replaced": edit.replaced, "deleted": edit.deleted, "churn": churn.get(path, 0),
                   "prior_conflicts": occurrences[path], "restored": bool(restoration), "restoration": restoration,
                   "text_delta": delta, "generated": is_generated,
                   "localization": bool(LOCALIZATION_PATH.search(path)),
                   "opaque": not edit.hunks, "copied": copied,
                   "deleted_file": path in before and path not in after}
            rows.append(row)
        rows_by_kind[kind] = rows
    credit_convergence(rows_by_kind)

    lineage = {kind: grade_rows(rows, owned_runtime, generated) for kind, rows in rows_by_kind.items()}
    # Overall union adds breadth spanning both lineages.
    union = combine_lineages(rows_by_kind)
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
    notes = []
    if base != origin:
        notes.append("branch is behind its target")
    for kind in ("signal", "molly"):
        merges = histories.get(kind, [])
        if kind not in refs:
            notes.append(f"{kind.capitalize()} baseline missing")
            continue
        if evidence[kind]["source"] == "reachable_release":
            notes.append(f"{kind.capitalize()} release {evidence[kind]['ref']} is a reachable snapshot, not an exact recorded integration")
        if len(merges) < MIN_CONFIDENT_UPGRADES:
            notes.append(f"{len(merges)} recorded {kind.capitalize()} "
                         f"{'upgrade' if len(merges) == 1 else 'upgrades'}, {MIN_CONFIDENT_UPGRADES} needed")
    # Preserve the measured grade for a full pair; partial/recovered evidence
    # cannot authorize S/A+ or imply the unobserved lineage has zero debt.
    estimate = GRADES[max(GRADES.index(total["grade"]), GRADES.index("A"))]
    if not full:
        total = {**total, "grade": "?", "estimated_grade": estimate,
                 "observed_grade": total["grade"], "reason": "Incomplete integration provenance"}
    return {**total, "baseline_evidence": evidence,
            "evidence_status": "full" if full else ("recovered" if len(refs) == 2 else "partial"),
            "base": base, "head": head, "origin": origin, "rubric": RUBRIC,
            "lineages": lineage, "upstreams": refs, "debt": debt, "owned_runtime": owned_runtime,
            "rows": rows_by_kind, "drivers": drivers, "confidence": "low" if notes else "moderate",
            "confidence_notes": notes}


def divergence_hunks(fp, upstream, revision, path, attr_source):
    """Return the fork's edits to one upstream file, keyed by upstream position.

    None means Git could not compare the file as text.
    """
    raw = fp.git(f"--attr-source={attr_source}", "--literal-pathspecs", "diff", "--no-ext-diff", "--no-textconv",
                 "--no-color", "--no-renames", "--unified=0", "--inter-hunk-context=0", upstream, revision, "--", path)
    hunks = Counter()
    position, added = None, []
    lines = raw.split(b"\n")
    for line in lines:
        match = re.match(rb"^@@ -(\d+)(?:,(\d+))? \+\d+(?:,(\d+))? @@", line)
        if match:
            if position:
                hunks[(*position, tuple(added))] += 1
            position, added = (int(match[1]), int(match[2] or 1), int(match[3] or 1)), []
        elif position and line.startswith((b"+", b"\\")):
            added.append(line)
    if position:
        hunks[(*position, tuple(added))] += 1
    return hunks or None


def path_restoration(fp, origin, head, upstream, path, before, after, target):
    """Classify how a change moves one path towards an upstream snapshot.

    "exact" means the tree entry now matches upstream. "partial" means the change
    only removed fork edits: every remaining edit existed before, unchanged. The
    second value is the text divergence (before, after), or None if unmeasured.
    """
    if before == target:
        return None, None
    if after == target:
        return "exact", None
    if None in (before, after, target) or after[0] not in (before[0], target[0]):
        return None, None
    old, new = (divergence_hunks(fp, upstream, revision, path, origin) for revision in (origin, head))
    if old is None or new is None:
        return None, None
    # Hunks are keyed by upstream position, so a subset reproduces the file by
    # applying fewer of the same edits. A shorter rewrite does not qualify.
    delta = tuple(sum((removed + added) * count for (_, removed, added, _), count in hunks.items())
                  for hunks in (old, new))
    return ("partial" if new < old else None), delta


def credit_convergence(rows_by_kind):
    """Credit a restoration in one lineage that also shrinks the other's divergence.

    Where Signal and Molly differ, restoring one cannot match the other. Without
    this, removing fork code would grade like adding it. Growth still counts.
    """
    restored = {row["path"] for rows in rows_by_kind.values() for row in rows if row["restored"]}
    for rows in rows_by_kind.values():
        for row in rows:
            delta = row["text_delta"]
            if not row["restored"] and row["path"] in restored and delta and delta[1] < delta[0]:
                row["restored"], row["restoration"] = True, "converging"


def combine_lineages(rows_by_kind):
    """Merge rows per path, ignoring evidence from a lineage where it was restored."""
    grouped = {}
    for rows in rows_by_kind.values():
        for row in rows:
            grouped.setdefault(row["path"], []).append(row)
    union = {}
    for path, rows in grouped.items():
        live = [row for row in rows if not row["restored"]] or rows
        union[path] = {**live[0],
                       **{field: any(row[field] for row in live) for field in ("opaque", "copied", "deleted_file")},
                       **{field: max(row[field] for row in live) for field in ("churn", "prior_conflicts")}}
    return union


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


def plural(count, noun):
    return f"{count} {noun}{'' if count == 1 else 's'}"


def track_record(report):
    """Say how earlier pull requests with the same grade turned out. Counts, not a forecast."""
    try:
        table = json.loads(OUTCOMES_PATH.read_text(encoding="utf-8"))
        if report["evidence_status"] != "full" or table["rubric"] != report["rubric"]:
            return []
        lines = []
        for kind, lineage in report["lineages"].items():
            record = table["lineages"][kind]
            row = record["grades"].get(lineage["grade"], {"measured": 0, "more_work": 0})
            measured, more = int(row["measured"]), int(row["more_work"])
            text = (f"{more} of {measured} earlier PRs graded {lineage['grade']} added conflict work at the next upgrade "
                    f"({plural(int(record['upgrades']), 'upgrade')} checked)" if measured >= MIN_TRACK_RECORD
                    else f"too few earlier PRs graded {lineage['grade']} to compare ({measured})")
            lines.append(f"- {kind.capitalize()} track record: {text}.")
        return lines
    except (OSError, ValueError, KeyError, TypeError, AttributeError) as error:
        log_failure(error)
        return []


def path_advice(rows):
    """Suggest the most useful next step for one path. A prompt for review, not a required fix."""
    if any(r["opaque"] for r in rows):
        return "Git cannot show this change as text, so check it by hand"
    if any(r["copied"] for r in rows):
        return "this copies an upstream file; call the original through a small hook if possible"
    if any(r["localization"] for r in rows):
        return "keep Collie strings in Collie-owned resource files"
    if any(r["deleted_file"] for r in rows):
        return "upstream edits to this removed file will conflict; check its callers in both upstreams"
    if any(r["prior_conflicts"] or r["churn"] >= hot.DEFAULT_MIN_COMMITS for r in rows):
        return "upstream changes this file often; keep the logic in a Collie-owned file and only a small hook here"
    return None


def driver_lines(report, inline_code):
    lines = []
    for item in report["drivers"][:MAX_DRIVERS]:
        rows = [r for rows in report["rows"].values() for r in rows if r["path"] == item["path"] and not r["restored"]]
        facts = [plural(item["hunks"], "edit"), f"{plural(item['churn'], 'upstream commit')} in {hot.DEFAULT_DAYS} days"]
        if item["prior_conflicts"]:
            facts.append(f"conflicted in {plural(item['prior_conflicts'], 'past upgrade')}")
        advice = path_advice(rows)
        lines.append(f"- {inline_code(item['path'])} (**{item['grade']}**): {', '.join(facts)}."
                     + (f" Suggestion: {advice}." if advice else ""))
    hidden = len(report["drivers"]) - MAX_DRIVERS
    if hidden > 0:
        lines.append(f"- {plural(hidden, 'more file')} not listed.")
    return lines


def release(report, kind):
    """Name the upstream release a lineage was compared with. Upgrade refs look like "v8.40.2" or "main@<commit>"."""
    ref = report["baseline_evidence"].get(kind, {}).get("ref", "").split("@")[0]
    return f" {ref}" if re.fullmatch(r"[\w.-]{1,40}", ref) else ""


def render(report, inline_code=None):
    if report["grade"] == "?" and "estimated_grade" not in report:
        return ["## Rebase burden: ? (advisory)", "", report["reason"] + ".", ""]
    estimated = report["grade"] == "?"
    lineage = report["lineages"]
    title = f"~{report['estimated_grade']} or worse (estimate, advisory)" if estimated else f"{report['grade']} (advisory)"
    lines = [f"## Rebase burden: {title}", "",
             "Extra work this pull request adds to the next Signal or Molly upgrade, from S (none measured) to F.", "",
             "- " + " · ".join(f"{kind.capitalize()}{release(report, kind)}: **{lineage.get(kind, {}).get('grade', '?')}**"
                               for kind in ("signal", "molly"))
             + f". {'; '.join(report['reasons']) or 'No measured added upstream edits'}."]
    scope = [f"{plural(report['hunks'], 'edit')} in {plural(report['paths'], 'upstream file')}"]
    scope += [text for count, text in (
        (report["localization"], f"{report['localization']} of those with translations or strings"),
        (report["restored"], f"{plural(report['restored'], 'file')} moved back towards upstream"),
        (report["generated"], f"{plural(report['generated'], 'generated file')} to regenerate, not merge by hand")) if count]
    if report["paths"] or len(scope) > 1:
        lines.append(f"- Scope: {'; '.join(scope)}.")
    lines += track_record(report)
    # Divergence is only worth a line when this pull request touches it.
    lines += [f"- Difference from {kind.capitalize()} in the touched files: {plural(d['before'], 'file')} → {d['after']}"
              + (f", {d['before_text_lines']} → {d['after_text_lines']} changed lines"
                 if None not in (d["before_text_lines"], d["after_text_lines"]) else "") + "."
              for kind, d in report["debt"].items() if d["before"] or d["after"]]
    lines.append(f"- Confidence: {report['confidence']}" + "".join(f"; {note}" for note in report["confidence_notes"]) + ".")
    lines += ["", "This compares text only. A clean merge can still break behavior, and no grade replaces a required check.", ""]
    if inline_code is not None and report["drivers"]:
        lines += ["Files that cost the most:", "", *driver_lines(report, inline_code), ""]
    return lines


def safe_analyze(fp, base, head):
    try:
        return analyze(fp, base, head)
    except Exception as error:
        log_failure(error)
        return {"grade": "?", "reason": UNAVAILABLE, "base": base, "head": head}


def log_failure(error):
    """Keep the cause in the log. repr() stops PR-controlled text from forging log lines."""
    details = "".join(traceback.format_tb(error.__traceback__))
    print(f"Rebase burden grade failed:\n{details}{error!r}", file=sys.stderr)
    if getattr(error, "stderr", None):
        print(f"stderr: {error.stderr!r}", file=sys.stderr)


def report_lines(fp, base, head):
    """Render the advisory grade; a grader fault must never lose the surrounding report."""
    try:
        return render(safe_analyze(fp, base, head), fp.inline_code)
    except Exception as error:
        log_failure(error)
        return render({"grade": "?", "reason": UNAVAILABLE})


def main():
    import fork_footprint as fp
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", required=True)
    parser.add_argument("--head", default="HEAD")
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args()
    if args.json:
        print(json.dumps(safe_analyze(fp, args.base, args.head), ensure_ascii=True))
    else:
        print("\n".join(report_lines(fp, args.base, args.head)))


if __name__ == "__main__":
    main()
