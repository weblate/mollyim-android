#!/usr/bin/env python3
# Copyright 2026 Collie contributors
# SPDX-License-Identifier: AGPL-3.0-only
"""Advisory estimate of *additional* upstream integration cost, not merge permission."""
from __future__ import annotations

import argparse
from collections import Counter
import json
import os
from pathlib import Path
import posixpath
import re
import subprocess
import sys
import traceback

import check_upstream_hotspots as hot
import fork_grader_config as fg_config
import rebase_baselines as baselines


GRADES = ("S", "A+", "A", "B", "C", "D", "F")
HISTORY_UPGRADES = 6
MIN_CONFIDENT_UPGRADES = 3
RUBRIC = "shadow-v1"
OUTCOMES_PATH = Path(__file__).with_name("rebase_outcomes.json")
MIN_TRACK_RECORD = 10
MAX_DRIVERS = 5
MAX_LISTED_PATHS = 5
WAITING_UPSTREAM_ENV = "FORK_GRADER_WAITING_UPSTREAM"
WAITING_LINEAGE_RE = re.compile(r"\A[a-z][a-z0-9_-]*\Z")
WAITING_SHA_RE = re.compile(r"\A[0-9a-fA-F]{4,64}\Z")
JVM_SUFFIXES = (".kt", ".java", ".kts")
JS_SUFFIXES = (".ts", ".tsx", ".mts", ".cts", ".js", ".jsx", ".mjs", ".cjs")
JS_RESOLVE_EXTS = (".ts", ".tsx", ".mts", ".cts", ".js", ".jsx", ".mjs", ".cjs", ".d.ts")
JS_INDEX_EXTS = (".ts", ".tsx", ".mts", ".cts", ".js", ".jsx", ".mjs", ".cjs")
JS_TO_TS_MAP = {".js": (".ts", ".tsx"), ".jsx": (".tsx", ".ts"), ".mjs": (".mts",), ".cjs": (".cts",)}
RUST_SUFFIXES = (".rs",)
KOTLIN_JAVA_IMPORT_RE = re.compile(
    r"^[ \t]*import[ \t]+(?:static[ \t]+)?([A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*(?:\.\*)?)",
    re.M,
)
JS_FROM_RE = re.compile(
    r"""^[ \t]*(?:import|export)\s+(?:type\s+)?(?:[^{};'"]|\{[^{}]*\})*?\bfrom\s+['"]([^'"\r\n]+)['"]""",
    re.M,
)
JS_SIDE_EFFECT_IMPORT_RE = re.compile(r"""^[ \t]*import\s+['"]([^'"\r\n]+)['"]""", re.M)
JS_REQUIRE_RE = re.compile(r"""\brequire\(\s*['"]([^'"\r\n]+)['"]\s*\)""")
JS_DYNAMIC_IMPORT_RE = re.compile(r"""\bimport\(\s*['"]([^'"\r\n]+)['"]\s*\)""")
RUST_CRATE_RE = re.compile(r"\bcrate::([A-Za-z_][A-Za-z0-9_]*(?:::[A-Za-z_][A-Za-z0-9_]*)*)")
RUST_CRATE_BRACE_RE = re.compile(r"\bcrate::\{([^{}]+)\}")
UNAVAILABLE = "Grade unavailable; see the log for the cause"
SHALLOW = (
    "Shallow history; fetch the full history first: "
    "`git fetch --unshallow --filter=blob:none origin`"
)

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


def get_config(config=None) -> fg_config.ForkGraderConfig:
    return config if config is not None else fg_config.load_config()


def lineage_label(cfg: fg_config.ForkGraderConfig, kind: str) -> str:
    return cfg.lineage_names.get(kind, kind.capitalize())


def grade_rows(rows, owned_runtime=0, generated=0, config=None):
    """Strict ceilings: a serious signal cannot be averaged away."""
    cfg = get_config(config)
    min_commits = cfg.hotspot.min_commits
    ceilings = []

    def cap(grade, reason):
        ceilings.append((GRADES.index(grade), reason))

    active = [r for r in rows if not r["restored"] and not r["generated"]]
    source = [r for r in active if not r["localization"]]
    hunks = sum(r["hunks"] for r in active)
    source_hunks = sum(r["hunks"] for r in source)
    lines = sum(r["lines"] for r in source)
    replacements = sum(r["replaced"] + r["deleted"] for r in source)
    localization_lines = sum(r["lines"] for r in active if r["localization"])
    if owned_runtime:
        cap("A+", f"{cfg.fork_owned_label} runtime changes: semantic API coupling not measured")
    if generated:
        cap("A+", "Generated paths changed; regeneration/validation still required")
    if active:
        cap("A+", "Non-restoring upstream edits")
    for ceiling, max_paths, max_hunks, max_lines, max_replacements, reason in SPREAD_CEILINGS:
        if len(source) > max_paths or source_hunks > max_hunks or lines > max_lines or replacements > max_replacements:
            cap(ceiling, reason)
        elif len(active) > max_paths or hunks > max_hunks:
            cap(ceiling, COMBINED_SPREAD if source else LOCALIZATION_SPREAD)
    for limit, ceiling in ((20, "A"), (100, "B"), (300, "C"), (1500, "D")):
        if localization_lines > limit:
            cap(ceiling, "Volume of edits in upstream localization resources")
    if len(source) > 40 or lines > 400 or replacements > 200:
        cap("F", "Extensive upstream implementation changes")
    for row in active:
        if row["churn"] >= min_commits or row["prior_conflicts"]:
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
    return {
        "grade": GRADES[rank],
        "reasons": sorted({reason for n, reason in ceilings if n == rank}),
        "paths": len(active),
        "hunks": hunks,
        "restored": sum(r["restored"] for r in rows),
        "generated": generated,
        "localization": sum(r["localization"] for r in active),
    }


def parse_waiting_upstreams(
    entries: list[str] | tuple[str, ...] | None = None,
    env_value: str | None = None,
) -> dict[str, tuple[str, str]]:
    """Parse ``LINEAGE=REF@SHA`` or ``LINEAGE=SHA`` entries from env and CLI flags."""
    result: dict[str, tuple[str, str]] = {}
    tokens: list[str] = []
    if env_value:
        tokens.extend(part.strip() for part in env_value.split(",") if part.strip())
    if entries:
        tokens.extend(part.strip() for part in entries if part and part.strip())
    for token in tokens:
        if "=" not in token:
            raise ValueError(f"invalid waiting upstream entry {token!r}; expected LINEAGE=REF@SHA or LINEAGE=SHA")
        lineage, spec = token.split("=", 1)
        lineage, spec = lineage.strip(), spec.strip()
        if not WAITING_LINEAGE_RE.fullmatch(lineage):
            raise ValueError(f"invalid waiting upstream lineage {lineage!r} in {token!r}")
        if "@" in spec:
            ref_label, sha = spec.rsplit("@", 1)
            ref_label, sha = ref_label.strip(), sha.strip()
        else:
            ref_label, sha = "", spec
        if not WAITING_SHA_RE.fullmatch(sha):
            raise ValueError(f"invalid waiting upstream commit SHA {sha!r} in {token!r}")
        sha = sha.lower()
        if not ref_label:
            ref_label = sha[:12]
        result[lineage] = (ref_label, sha)
    return result


def merge_tree_conflicts(repo, base: str, upstream: str) -> tuple[str, set[str]]:
    """Run ``git merge-tree --write-tree`` and return ``(tree_oid, conflict_paths)``."""
    result = subprocess.run(
        [
            "git", f"--attr-source={base}", "-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false",
            "-c", "merge.conflictStyle=merge", "merge-tree", "--write-tree", "--name-only", "--no-messages", "-z",
            base, upstream,
        ],
        cwd=repo,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    if result.returncode not in (0, 1):
        raise ValueError("merge-tree did not produce a valid replay")
    fields = result.stdout.split(b"\0")
    if not fields or not re.fullmatch(rb"[0-9a-f]{40,64}", fields[0]):
        raise ValueError("merge-tree output missing result tree")
    suffix_re = re.compile(rf"~(?:{re.escape(base)}|{re.escape(upstream)})$")
    paths = {
        suffix_re.sub("", p.decode("utf-8", errors="surrogateescape"))
        for p in fields[1:] if p
    }
    if bool(paths) != (result.returncode == 1):
        raise ValueError("merge-tree conflict status disagrees with paths")
    return fields[0].decode("ascii"), paths


def parse_conflict_regions(data: bytes) -> Counter | None:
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


def batch_conflict_regions(repo, tree: str, paths) -> dict[str, Counter | None]:
    """Read the requested blobs in one Git invocation (NUL-safe paths/headers)."""
    names = sorted(paths)
    if not names:
        return {}
    queries = b"".join(tree.encode("ascii") + b":" + p.encode("utf-8", "surrogateescape") + b"\0" for p in names)
    proc = subprocess.run(
        ["git", "cat-file", "--batch", "-Z"],
        cwd=repo,
        input=queries,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=True,
    )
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


def region_lines(regions: Counter) -> int:
    """Count region-body lines, excluding the separator; not elapsed labor."""
    return sum(max(0, len(body.splitlines()) - 1) * count for body, count in regions.items())


def conflict_magnitude(fp, before_tree: str, after_tree: str, before: set[str], after: set[str]) -> dict:
    """Compare every conflicted path, including indirect/shared paths."""
    rows = []
    left_entries, right_entries = (
        tree_entries(fp, t) if before & after else {}
        for t in (before_tree, after_tree)
    )
    left_regions = batch_conflict_regions(fp.REPO, before_tree, before)
    right_regions = batch_conflict_regions(fp.REPO, after_tree, after)
    for path in sorted(before | after):
        left = left_regions[path] if path in before else Counter()
        right = right_regions[path] if path in after else Counter()
        classification = "new_path" if path not in before else "removed_path" if path not in after else "shared_path"
        row = {
            "path": path,
            "classification": classification,
            "before_regions": None if left is None else sum(left.values()),
            "after_regions": None if right is None else sum(right.values()),
        }
        entry = left_entries.get(path)
        if classification == "shared_path" and entry and entry == right_entries.get(path):
            row.update(added_bodies=0, removed_bodies=0, added_body_lines=0, removed_body_lines=0, outcome="unchanged")
        elif left is None or right is None:
            row.update(
                added_bodies=None,
                removed_bodies=None,
                added_body_lines=None,
                removed_body_lines=None,
                outcome="unknown",
            )
        else:
            added, removed = right - left, left - right
            row.update(
                added_bodies=sum(added.values()),
                removed_bodies=sum(removed.values()),
                added_body_lines=region_lines(added),
                removed_body_lines=region_lines(removed),
                outcome="changed" if added or removed else "unchanged",
            )
        rows.append(row)
    known = [r for r in rows if r["outcome"] != "unknown"]
    measured = [r for r in known if r["before_regions"] is not None]
    totals = {
        field: sum(r[field] for r in measured)
        for field in ("before_regions", "after_regions", "added_bodies", "removed_bodies", "added_body_lines", "removed_body_lines")
    }
    totals.update(
        new_paths=len(after - before),
        removed_paths=len(before - after),
        shared_paths=len(before & after),
        shared_more_regions=sum(r["classification"] == "shared_path" and r["after_regions"] > r["before_regions"] for r in measured),
        shared_fewer_regions=sum(r["classification"] == "shared_path" and r["after_regions"] < r["before_regions"] for r in measured),
        shared_changed_same_count=sum(
            r["classification"] == "shared_path" and r["outcome"] == "changed" and r["before_regions"] == r["after_regions"]
            for r in measured
        ),
        unknown_paths=sum(r["outcome"] == "unknown" for r in rows),
        measured_paths=len(known),
    )
    return {"totals": totals, "paths": rows}


def _resolve_waiting_upstreams(fp, origin: str, waiting_upstreams) -> dict[str, tuple[str, str]]:
    """Keep only locally reachable waiting commits that are not already in ``origin``."""
    resolved: dict[str, tuple[str, str]] = {}
    if not waiting_upstreams:
        return resolved
    for kind, entry in waiting_upstreams.items():
        if not entry or len(entry) != 2:
            continue
        ref_label, raw_sha = entry
        try:
            sha = fp.resolve(raw_sha)
        except Exception:
            continue
        try:
            if baselines.is_ancestor(fp, sha, origin):
                continue
        except Exception:
            continue
        resolved[kind] = (ref_label or sha[:12], sha)
    return resolved


def run_live_replay(fp, origin: str, head: str, waiting: dict[str, tuple[str, str]]) -> dict[str, dict]:
    """Compare ``origin`` (merge-base) vs ``head`` merged with each waiting upstream commit."""
    results: dict[str, dict] = {}
    for kind, (ref_label, sha) in waiting.items():
        try:
            origin_tree, origin_conflicts = merge_tree_conflicts(fp.REPO, origin, sha)
            head_tree, head_conflicts = merge_tree_conflicts(fp.REPO, head, sha)
            added_paths = sorted(head_conflicts - origin_conflicts)
            magnitude = conflict_magnitude(fp, origin_tree, head_tree, origin_conflicts, head_conflicts)
            unknown_paths = sorted(
                row["path"]
                for row in magnitude["paths"]
                if row["outcome"] == "unknown" and row["classification"] != "removed_path"
            )
            results[kind] = {
                "ref": ref_label,
                "commit": sha,
                "added_conflict_paths": added_paths,
                "unknown_paths": unknown_paths,
                "base_conflict_count": len(origin_conflicts),
                "head_conflict_count": len(head_conflicts),
                "added_conflict_lines": int(magnitude["totals"]["added_body_lines"]),
                "status": "ok",
            }
        except Exception as error:
            log_failure(error)
            results[kind] = {
                "ref": ref_label,
                "commit": sha,
                "added_conflict_paths": [],
                "unknown_paths": [],
                "base_conflict_count": 0,
                "head_conflict_count": 0,
                "added_conflict_lines": 0,
                "status": "unavailable",
            }
    return results


def _build_jvm_indexes(all_paths: set[str]):
    by_basename: dict[str, list[tuple[str, str]]] = {}
    by_dirname: dict[str, list[tuple[str, str]]] = {}
    for p in all_paths:
        if not p.lower().endswith(JVM_SUFFIXES):
            continue
        stem = p.rsplit(".", 1)[0]
        dirname, _, base = stem.rpartition("/")
        by_basename.setdefault(base, []).append((p, stem))
        if dirname:
            by_dirname.setdefault(dirname.rpartition("/")[2], []).append((p, dirname))
    return by_basename, by_dirname


def _match_jvm_imports(text: str, by_basename, by_dirname) -> set[str]:
    matched: set[str] = set()
    for raw in KOTLIN_JAVA_IMPORT_RE.findall(text):
        wildcard = raw.endswith(".*")
        symbol = raw[:-2] if wildcard else raw
        parts = symbol.split(".")
        if len(parts) < 2:
            continue
        if wildcard:
            pkg_path = "/".join(parts)
            tail = "/" + pkg_path
            for p, dirname in by_dirname.get(parts[-1], ()):
                if dirname == pkg_path or dirname.endswith(tail):
                    matched.add(p)
            for p, stem in by_basename.get(parts[-1], ()):
                if stem == pkg_path or stem.endswith(tail):
                    matched.add(p)
            continue
        # Walk up nested/static member segments while keeping at least 2 path segments.
        for length in range(len(parts), 1, -1):
            candidate = "/".join(parts[:length])
            tail = "/" + candidate
            hits = [
                p for p, stem in by_basename.get(parts[length - 1], ())
                if stem == candidate or stem.endswith(tail)
            ]
            if hits:
                matched.update(hits)
                break
    return matched


def _resolve_js_specifier(spec: str, importer_path: str, all_paths: set[str]) -> str | None:
    cleaned = spec.split("?", 1)[0].split("#", 1)[0].strip()
    if not cleaned:
        return None
    if cleaned.startswith(("./", "../")):
        base_cand = posixpath.normpath(posixpath.join(posixpath.dirname(importer_path), cleaned))
    elif cleaned.startswith(("ts/", "app/")):
        base_cand = posixpath.normpath(cleaned)
    elif cleaned.startswith("/"):
        base_cand = posixpath.normpath(cleaned.lstrip("/"))
    else:
        return None
    if base_cand == ".." or base_cand.startswith("../"):
        return None
    candidates = [base_cand]
    stem, ext = posixpath.splitext(base_cand)
    for alt_ext in JS_TO_TS_MAP.get(ext.lower(), ()):
        candidates.append(stem + alt_ext)
    candidates.extend(base_cand + suffix for suffix in JS_RESOLVE_EXTS)
    candidates.extend(base_cand + "/index" + suffix for suffix in JS_INDEX_EXTS)
    for cand in candidates:
        if cand in all_paths:
            return cand
    return None


def _match_js_imports(text: str, importer_path: str, all_paths: set[str]) -> set[str]:
    matched: set[str] = set()
    specs = (
        JS_FROM_RE.findall(text)
        + JS_SIDE_EFFECT_IMPORT_RE.findall(text)
        + JS_REQUIRE_RE.findall(text)
        + JS_DYNAMIC_IMPORT_RE.findall(text)
    )
    for spec in specs:
        target = _resolve_js_specifier(spec, importer_path, all_paths)
        if target is not None:
            matched.add(target)
    return matched


def _rust_src_root(path: str) -> str | None:
    marker = "/src/"
    idx = path.rfind(marker)
    if idx != -1:
        return path[: idx + len("/src")]
    if path.startswith("src/"):
        return "src"
    return None


def _match_rust_imports(text: str, importer_path: str, all_paths: set[str]) -> set[str]:
    src_root = _rust_src_root(importer_path)
    if src_root is None:
        return set()
    exprs = list(RUST_CRATE_RE.findall(text))
    for body in RUST_CRATE_BRACE_RE.findall(text):
        for item in body.split(","):
            match = re.match(r"([A-Za-z_][A-Za-z0-9_]*)", item.strip())
            if match and match[1] != "self":
                exprs.append(match[1])
    matched: set[str] = set()
    for expr in exprs:
        parts = expr.split("::")
        for length in range(len(parts), 0, -1):
            rel = "/".join(parts[:length])
            file_cand = f"{src_root}/{rel}.rs"
            mod_cand = f"{src_root}/{rel}/mod.rs"
            if file_cand in all_paths:
                matched.add(file_cand)
                break
            if mod_cand in all_paths:
                matched.add(mod_cand)
                break
    return matched


def analyze_owned_coupling(
    fp,
    head: str,
    owned_paths: list[str],
    all_paths: set[str],
    refs: dict[str, str],
    waiting: dict[str, tuple[str, str]],
) -> dict:
    """Advisory static import coupling from fork-owned runtime files into upstream modules."""
    if not owned_paths or not all_paths:
        return {"owned_files": len(owned_paths), "upstream_modules": [], "changed_in_waiting": {}}
    jvm_index = None
    upstream_modules: set[str] = set()
    for path in owned_paths:
        low = path.lower()
        if not low.endswith(JVM_SUFFIXES + JS_SUFFIXES + RUST_SUFFIXES):
            continue
        try:
            raw = fp.git("show", f"{head}:{path}")
        except subprocess.CalledProcessError:
            continue
        if b"\0" in raw:
            continue
        text = raw.decode("utf-8", errors="replace")
        if low.endswith(JVM_SUFFIXES):
            if jvm_index is None:
                jvm_index = _build_jvm_indexes(all_paths)
            upstream_modules.update(_match_jvm_imports(text, *jvm_index))
        elif low.endswith(JS_SUFFIXES):
            upstream_modules.update(_match_js_imports(text, path, all_paths))
        elif low.endswith(RUST_SUFFIXES):
            upstream_modules.update(_match_rust_imports(text, path, all_paths))
    modules_sorted = sorted(upstream_modules)
    changed_in_waiting: dict[str, list[str]] = {}
    if waiting:
        module_set = set(modules_sorted)
        for kind, (_ref_label, sha) in waiting.items():
            baseline_sha = refs.get(kind)
            if not baseline_sha:
                continue
            try:
                changed_paths = set(fp.paths_between(baseline_sha, sha))
                changed_in_waiting[kind] = sorted(module_set & changed_paths)
            except Exception as error:
                log_failure(error)
    return {
        "owned_files": len(owned_paths),
        "upstream_modules": modules_sorted,
        "changed_in_waiting": changed_in_waiting,
    }


def analyze(fp, base, head, cache=None, config=None, waiting_upstreams=None):
    """Use immutable history at the PR's origin, not the PR's own claims.

    ``fp`` supplies trusted footprint Git helpers. ``cache`` is scoped to a
    single repository/backtest; results contain no PR body or waiver input.
    """
    cfg = get_config(config)
    cache = {} if cache is None else cache
    base, head = fp.resolve(base), fp.resolve(head)
    origin = fp.git("merge-base", base, head).decode().strip()
    hot.REPO_DIR = fp.REPO
    if hot.git("rev-parse", "--is-shallow-repository").strip() == "true":
        return {"grade": "?", "reason": SHALLOW, "base": base, "head": head}
    if hot.range_has_upstream_merge(origin, head, config=cfg):
        return {
            "grade": "?",
            "reason": (
                "This merges an upstream release, so its conflict resolutions need review instead of a grade. "
                f"List them with `python3 tooling/ci/backtest_rebase_grade.py --integrations --history {origin[:12]}..{head[:12]}`"
            ),
            "base": base,
            "head": head,
        }

    def cached(key, getter):
        if key not in cache:
            cache[key] = getter()
        return cache[key]

    lineage_kinds = cfg.lineage_keys
    history = cached(("history", origin), lambda: fp.upstream_merges(origin, config=cfg))
    refs = dict(fp.latest_upstreams(history))
    evidence = {
        kind: {
            "source": "recorded_merge",
            "upstream_parent": ref,
            "ref": next((m["ref"] for m in history if m["kind"] == kind), ""),
        }
        for kind, ref in refs.items()
    }
    for kind in sorted(set(lineage_kinds) - refs.keys()):
        pin = cached(("recovered", origin, kind), lambda k=kind: baselines.recover(fp, origin, k, config=cfg))
        if pin:
            refs[kind] = pin["upstream_parent"]
            evidence[kind] = pin
    if not refs:
        return {
            "grade": "?",
            "reason": "No verified reachable upstream baseline",
            "base": base,
            "head": head,
            "lineages": {},
            "baseline_evidence": {},
            "evidence_status": "unavailable",
        }
    full = set(refs) == set(lineage_kinds) and all(e["source"] == "recorded_merge" for e in evidence.values())
    exact = set(refs) == set(lineage_kinds) and all(
        e["source"] in {"recorded_merge", "fork_base"} for e in evidence.values()
    )

    def tree(ref):
        return cached(("tree", ref), lambda r=ref: tree_entries(fp, r))

    histories = {kind: [m for m in history if m["kind"] == kind][:HISTORY_UPGRADES] for kind in refs}
    upstream = {kind: tree(ref) for kind, ref in refs.items()}
    historical = {
        kind: {
            p for p in set(upstream[kind]).union(*(tree(m["upstream_parent"]) for m in merges))
            if not cfg.is_fork_owned(p)
        }
        for kind, merges in histories.items()
    }
    before, after = tree(origin), tree(head)
    changed = fp.paths_between(origin, head)
    fp.git(f"--attr-source={origin}", "diff", "--numstat", "--no-ext-diff", "--no-textconv", "--no-renames", origin, head, "--")
    all_paths = set().union(*historical.values()) if historical else set()
    suffixes = cfg.hotspot.source_suffixes
    source_blobs = {
        kind: {
            entry[1] for p, entry in t.items()
            if p.lower().endswith(suffixes) and not cfg.is_fork_owned(p)
        }
        for kind, t in upstream.items()
    }
    edits = {}
    rows_by_kind = {}
    generated = sum(cfg.is_generated(p) for p in changed)
    owned_runtime_paths = [
        p for p in changed
        if p not in all_paths
        and not cfg.is_generated(p)
        and not cfg.is_test_path(p)
        and not cfg.is_localization(p)
        and cfg.is_runtime_path(p)
    ]
    owned_runtime = len(owned_runtime_paths)
    owned_existing_paths = [p for p in owned_runtime_paths if p in after]

    for kind, ref in refs.items():
        churn = cached(("churn", ref), lambda r=ref: hot.upstream_churn(r, cfg.hotspot.days))
        occurrences = Counter()
        for merge in histories[kind]:
            occurrences.update(merge_message_section(fp, merge, cache))
        rows = []
        for path in changed:
            copied = (
                path not in all_paths
                and path.lower().endswith(suffixes)
                and not cfg.is_fork_owned(path)
                and path in after
                and after[path][1] in source_blobs[kind]
                and before.get(path) != after.get(path)
            )
            if path not in historical[kind] and not copied:
                continue
            is_generated = cfg.is_generated(path)
            entries = (before.get(path), after.get(path), upstream[kind].get(path))
            restoration, delta = (None, None) if copied else path_restoration(fp, origin, head, ref, path, *entries)
            if path not in edits:
                edits[path] = hot.file_edit(origin, origin, head, path, config=cfg)
            edit = edits[path]
            rows.append({
                "path": path,
                "hunks": edit.hunks,
                "lines": edit.replaced + edit.inserted + edit.deleted,
                "replaced": edit.replaced,
                "deleted": edit.deleted,
                "churn": churn.get(path, 0),
                "prior_conflicts": occurrences[path],
                "restored": bool(restoration),
                "restoration": restoration,
                "text_delta": delta,
                "generated": is_generated,
                "localization": cfg.is_localization(path),
                "opaque": not edit.hunks,
                "copied": copied,
                "deleted_file": path in before and path not in after,
            })
        rows_by_kind[kind] = rows
    credit_convergence(rows_by_kind)

    lineage = {kind: grade_rows(rows, owned_runtime, generated, config=cfg) for kind, rows in rows_by_kind.items()}
    union = combine_lineages(rows_by_kind)
    total = grade_rows(list(union.values()), owned_runtime, generated, config=cfg)
    drivers = []
    for path, row in union.items():
        ranked = grade_rows([row], config=cfg)
        if ranked["grade"] != "S":
            drivers.append({
                "path": path,
                "grade": ranked["grade"],
                "hunks": row["hunks"],
                "churn": row["churn"],
                "prior_conflicts": row["prior_conflicts"],
                "reasons": ranked["reasons"],
            })
    drivers.sort(key=lambda r: (-GRADES.index(r["grade"]), -r["hunks"], -r["churn"], r["path"]))
    debt = {}
    for kind, t in upstream.items():
        touched = sorted(historical[kind] & set(changed))
        debt[kind] = {
            "before": sum(before.get(p) != t.get(p) for p in touched),
            "after": sum(after.get(p) != t.get(p) for p in touched),
            "before_text_lines": text_delta(fp, refs[kind], origin, touched, origin),
            "after_text_lines": text_delta(fp, refs[kind], head, touched, origin),
        }
    notes = []
    if base != origin:
        notes.append("branch is behind its target")
    for kind in lineage_kinds:
        label = lineage_label(cfg, kind)
        merges = histories.get(kind, [])
        if kind not in refs:
            notes.append(f"{label} baseline missing")
            continue
        source = evidence[kind]["source"]
        if source == "reachable_release":
            notes.append(f"{label} release {evidence[kind]['ref']} is a reachable snapshot, not an exact recorded integration")
        elif source == "fork_base":
            notes.append(f"{label} release {evidence[kind]['ref']} is a verified exact fork base, not a recorded merge commit")
        if len(merges) < MIN_CONFIDENT_UPGRADES:
            notes.append(
                f"{len(merges)} recorded {label} "
                f"{'upgrade' if len(merges) == 1 else 'upgrades'}, {MIN_CONFIDENT_UPGRADES} needed"
            )
    untrailered = cached(
        ("untrailered", head, tuple(m["commit"] for m in history)),
        lambda: fp.untrailered_upstream_merges(head, merges=history, config=cfg),
    )
    max_untrailered_notes = 5
    for item in untrailered[:max_untrailered_notes]:
        labels = "/".join(lineage_label(cfg, k) for k in item.get("lineages", [item["kind"]]))
        notes.append(
            f"merge {item['commit'][:12]} looks like an untrailered {labels} upstream merge "
            f"(missing upstream trailer, baseline may be stale)"
        )
    extra_untrailered = len(untrailered) - max_untrailered_notes
    if extra_untrailered > 0:
        notes.append(
            f"and {plural(extra_untrailered, 'more untrailered upstream merge')} "
            f"(missing upstream trailer, baseline may be stale)"
        )
    evidence_status = "full" if full else ("fork_base" if exact else "recovered")
    if not exact:
        estimate = GRADES[max(GRADES.index(total["grade"]), GRADES.index("A"))]
        reason = (
            "Incomplete integration provenance"
            if set(refs) != set(lineage_kinds)
            else "Reachable release pin is not a verified exact fork base"
        )
        total = {
            **total,
            "grade": "?",
            "estimated_grade": estimate,
            "observed_grade": total["grade"],
            "reason": reason,
        }
    active_waiting = _resolve_waiting_upstreams(fp, origin, waiting_upstreams)
    live_replay = run_live_replay(fp, origin, head, active_waiting) if active_waiting else {}
    owned_coupling = analyze_owned_coupling(fp, head, owned_existing_paths, all_paths, refs, active_waiting)

    result = {
        **total,
        "baseline_evidence": evidence,
        "evidence_status": evidence_status,
        "lineage_names": {kind: lineage_label(cfg, kind) for kind in lineage_kinds},
        "base": base,
        "head": head,
        "origin": origin,
        "rubric": RUBRIC,
        "lineages": lineage,
        "upstreams": refs,
        "debt": debt,
        "owned_runtime": owned_runtime,
        "owned_coupling": owned_coupling,
        "rows": rows_by_kind,
        "drivers": drivers,
        "confidence": "low" if notes else "moderate",
        "confidence_notes": notes,
    }
    if live_replay:
        result["live_replay"] = live_replay
    if untrailered:
        result["untrailered_upstream_merges"] = untrailered
    return result


def divergence_hunks(fp, upstream, revision, path, attr_source):
    """Return the fork's edits to one upstream file, keyed by upstream position."""
    raw = fp.git(
        f"--attr-source={attr_source}", "--literal-pathspecs", "diff", "--no-ext-diff", "--no-textconv",
        "--no-color", "--no-renames", "--unified=0", "--inter-hunk-context=0", upstream, revision, "--", path,
    )
    hunks = Counter()
    position, added = None, []
    for line in raw.split(b"\n"):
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
    """Classify how a change moves one path towards an upstream snapshot."""
    if before == target:
        return None, None
    if after == target:
        return "exact", None
    if None in (before, after, target) or after[0] not in (before[0], target[0]):
        return None, None
    old, new = (divergence_hunks(fp, upstream, revision, path, origin) for revision in (origin, head))
    if old is None or new is None:
        return None, None
    delta = tuple(
        sum((removed + added) * count for (_, removed, added, _), count in hunks.items())
        for hunks in (old, new)
    )
    return ("partial" if new < old else None), delta


def credit_convergence(rows_by_kind):
    """Credit a restoration in one lineage that also shrinks another's divergence."""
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
        union[path] = {
            **live[0],
            **{field: any(row[field] for row in live) for field in ("opaque", "copied", "deleted_file")},
            **{field: max(row[field] for row in live) for field in ("churn", "prior_conflicts")},
        }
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
        raw = fp.git(
            f"--attr-source={attr_source}", "--literal-pathspecs", "diff", "--no-ext-diff",
            "--no-textconv", "--no-renames", "--numstat", "-z", upstream, revision, "--", *batch,
        )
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


def track_record(report, config=None):
    """Say how earlier pull requests with the same grade turned out. Counts, not a forecast."""
    try:
        table = json.loads(OUTCOMES_PATH.read_text(encoding="utf-8"))
        if report["evidence_status"] not in {"full", "fork_base"} or table["rubric"] != report["rubric"]:
            return []
        cfg = get_config(config)
        names = report.get("lineage_names", cfg.lineage_names)
        lines = []
        for kind, lineage in report["lineages"].items():
            if kind not in table.get("lineages", {}):
                continue
            label = names.get(kind, kind.capitalize())
            record = table["lineages"][kind]
            row = record["grades"].get(lineage["grade"], {"measured": 0, "more_work": 0})
            measured, more = int(row["measured"]), int(row["more_work"])
            text = (
                f"{more} of {measured} earlier PRs graded {lineage['grade']} added conflict work at the next upgrade "
                f"({plural(int(record['upgrades']), 'upgrade')} checked)"
                if measured >= MIN_TRACK_RECORD
                else f"too few earlier PRs graded {lineage['grade']} to compare ({measured})"
            )
            lines.append(f"- {label} track record: {text}.")
        return lines
    except FileNotFoundError:
        return []
    except Exception as error:
        log_failure(error)
        return []


def path_advice(rows, config=None):
    """Suggest the most useful next step for one path. A prompt for review, not a required fix."""
    cfg = get_config(config)
    if any(cfg.paths.is_non_code_advice(r["path"]) for r in rows):
        return fg_config.NON_CODE_ADVICE
    if any(r["opaque"] for r in rows):
        return "Git cannot show this change as text, so check it by hand"
    if any(r["copied"] for r in rows):
        return "this copies an upstream file; call the original through a small hook if possible"
    if any(r["localization"] for r in rows):
        return cfg.localization_advice
    if any(r["deleted_file"] for r in rows):
        target = "both upstreams" if len(cfg.upstreams) > 1 else "upstream"
        return f"upstream edits to this removed file will conflict; check its callers in {target}"
    if any(r["prior_conflicts"] or r["churn"] >= cfg.hotspot.min_commits for r in rows):
        return f"upstream changes this file often; keep the logic in a {cfg.fork_owned_label} file and only a small hook here"
    return None


def driver_lines(report, inline_code, config=None):
    cfg = get_config(config)
    lines = []
    for item in report["drivers"][:MAX_DRIVERS]:
        rows = [r for rows in report["rows"].values() for r in rows if r["path"] == item["path"] and not r["restored"]]
        facts = [
            plural(item["hunks"], "edit"),
            f"{plural(item['churn'], 'upstream commit')} in {cfg.hotspot.days} days",
        ]
        if item["prior_conflicts"]:
            facts.append(f"conflicted in {plural(item['prior_conflicts'], 'past upgrade')}")
        advice = path_advice(rows, config=cfg)
        if advice:
            suffix = advice if advice.endswith(".") else f"{advice}."
            lines.append(f"- {inline_code(item['path'])} (**{item['grade']}**): {', '.join(facts)}. Suggestion: {suffix}")
        else:
            lines.append(f"- {inline_code(item['path'])} (**{item['grade']}**): {', '.join(facts)}.")
    hidden = len(report["drivers"]) - MAX_DRIVERS
    if hidden > 0:
        lines.append(f"- {plural(hidden, 'more file')} not listed.")
    return lines


def release(report, kind):
    """Name the upstream release a lineage was compared with."""
    ref = report["baseline_evidence"].get(kind, {}).get("ref", "").split("@")[0]
    if re.fullmatch(r"[0-9a-f]{40,64}", ref):
        return f" {ref[:12]}"
    return f" {ref}" if re.fullmatch(r"[\w.-]{1,40}", ref) else ""


def _safe_ref_label(ref: str, commit: str = "") -> str:
    cleaned = re.sub(r"[^A-Za-z0-9._/@-]", "", ref or "")[:64]
    return cleaned or commit[:12]


def _format_path_list(paths: list[str], fmt_path, limit: int = MAX_LISTED_PATHS) -> str:
    shown = [fmt_path(p) for p in paths[:limit]]
    extra = len(paths) - limit
    if extra > 0:
        return ", ".join(shown) + f" and {extra} more"
    return ", ".join(shown)


def live_replay_lines(report, inline_code=None, config=None) -> list[str]:
    replay = report.get("live_replay") or {}
    if not replay:
        return []
    cfg = get_config(config)
    names = report.get("lineage_names", {k: lineage_label(cfg, k) for k in cfg.lineage_keys})
    fmt_path = inline_code if inline_code is not None else (lambda p: f"`{p}`")
    lines = []
    for kind, entry in replay.items():
        label = names.get(kind, kind.capitalize())
        ref = _safe_ref_label(entry.get("ref", ""), entry.get("commit", ""))
        status = entry.get("status", "ok")
        if status != "ok":
            lines.append(f"- Waiting {label} {ref}: live conflict replay unavailable.")
            continue
        added_paths = entry.get("added_conflict_paths") or []
        added_lines = int(entry.get("added_conflict_lines") or 0)
        raw_unknown = entry.get("unknown_paths")
        if isinstance(raw_unknown, int) and not isinstance(raw_unknown, bool):
            unknown_count = max(0, raw_unknown)
            unknown_list: list[str] = []
        else:
            unknown_list = list(raw_unknown or [])
            unknown_count = len(unknown_list)
        unknown_note = f"{plural(unknown_count, 'conflict')} could not be measured"
        if added_paths:
            listing = _format_path_list(added_paths, fmt_path)
            if unknown_count:
                lines.append(
                    f"- Waiting {label} {ref}: this PR adds {plural(len(added_paths), 'conflicting file')} "
                    f"({listing}); {unknown_note}."
                )
            else:
                lines.append(
                    f"- Waiting {label} {ref}: this PR adds {plural(len(added_paths), 'conflicting file')} ({listing})."
                )
        elif added_lines > 0:
            if unknown_count:
                lines.append(
                    f"- Waiting {label} {ref}: this PR adds {plural(added_lines, 'conflict line')} "
                    f"in already-conflicting file(s); {unknown_note}."
                )
            else:
                lines.append(
                    f"- Waiting {label} {ref}: this PR adds {plural(added_lines, 'conflict line')} "
                    f"in already-conflicting file(s)."
                )
        elif unknown_count:
            if unknown_list:
                listing = _format_path_list(unknown_list, fmt_path)
                lines.append(f"- Waiting {label} {ref}: {unknown_note} ({listing}).")
            else:
                lines.append(f"- Waiting {label} {ref}: {unknown_note}.")
        else:
            lines.append(f"- Waiting {label} {ref}: 0 added conflicts measured.")
    return lines


def owned_coupling_lines(report, inline_code=None, config=None) -> list[str]:
    coupling = report.get("owned_coupling") or {}
    modules = coupling.get("upstream_modules") or []
    if not modules:
        return []
    cfg = get_config(config)
    names = report.get("lineage_names", {k: lineage_label(cfg, k) for k in cfg.lineage_keys})
    fmt_path = inline_code if inline_code is not None else (lambda p: f"`{p}`")
    owned_files = int(coupling.get("owned_files") or 0)
    prefix = (
        f"- Owned-file coupling (ungraded): {plural(owned_files, f'{cfg.fork_owned_label} file')} "
        f"import{'s' if owned_files == 1 else ''} {plural(len(modules), 'upstream module')}"
    )
    changed_map = coupling.get("changed_in_waiting") or {}
    if not changed_map:
        return [prefix + "."]
    replay = report.get("live_replay") or {}
    parts = []
    any_changed = False
    for kind, changed_paths in changed_map.items():
        label = names.get(kind, kind.capitalize())
        ref = _safe_ref_label(replay.get(kind, {}).get("ref", ""), replay.get(kind, {}).get("commit", ""))
        target = f"waiting {label} {ref}".rstrip()
        if changed_paths:
            any_changed = True
            listing = _format_path_list(changed_paths, fmt_path)
            parts.append(f"{len(changed_paths)} of them changed in {target} ({listing})")
        else:
            parts.append(f"0 changed in {target}")
    if len(parts) == 1:
        return [f"{prefix}, {parts[0]}." if any_changed else f"{prefix} ({parts[0]})."]
    return [f"{prefix}; {'; '.join(parts)}."]


def render(report, inline_code=None, config=None):
    if report["grade"] == "?" and "estimated_grade" not in report:
        return ["## Rebase burden: ? (advisory)", "", report["reason"] + ".", ""]
    cfg = get_config(config)
    estimated = report["grade"] == "?"
    lineage = report["lineages"]
    names = report.get("lineage_names", {k: lineage_label(cfg, k) for k in cfg.lineage_keys})
    lineage_order = list(names.keys()) or list(lineage.keys())
    label_list = " or ".join(names.get(k, k.capitalize()) for k in lineage_order)
    title = f"~{report['estimated_grade']} or worse (estimate, advisory)" if estimated else f"{report['grade']} (advisory)"
    lines = [
        f"## Rebase burden: {title}",
        "",
        f"Extra work this pull request adds to the next {label_list} upgrade, from S (none measured) to F.",
        "",
        "- "
        + " · ".join(
            f"{names.get(kind, kind.capitalize())}{release(report, kind)}: **{lineage.get(kind, {}).get('grade', '?')}**"
            for kind in lineage_order
        )
        + f". {'; '.join(report['reasons']) or 'No measured added upstream edits'}.",
    ]
    scope = [f"{plural(report['hunks'], 'edit')} in {plural(report['paths'], 'upstream file')}"]
    scope += [
        text
        for count, text in (
            (report["localization"], f"{report['localization']} of those with translations or strings"),
            (report["restored"], f"{plural(report['restored'], 'file')} moved back towards upstream"),
            (report["generated"], f"{plural(report['generated'], 'generated file')} to regenerate, not merge by hand"),
        )
        if count
    ]
    if report["paths"] or len(scope) > 1:
        lines.append(f"- Scope: {'; '.join(scope)}.")
    lines += track_record(report, config=cfg)
    lines += [
        f"- Difference from {names.get(kind, kind.capitalize())} in the touched files: {plural(d['before'], 'file')} → {d['after']}"
        + (
            f", {d['before_text_lines']} → {d['after_text_lines']} changed lines"
            if None not in (d["before_text_lines"], d["after_text_lines"])
            else ""
        )
        + "."
        for kind, d in report["debt"].items()
        if d["before"] or d["after"]
    ]
    lines += live_replay_lines(report, inline_code=inline_code, config=cfg)
    lines += owned_coupling_lines(report, inline_code=inline_code, config=cfg)
    lines.append(f"- Confidence: {report['confidence']}" + "".join(f"; {note}" for note in report["confidence_notes"]) + ".")
    lines += ["", "This compares text only. A clean merge can still break behavior, and no grade replaces a required check.", ""]
    if inline_code is not None and report["drivers"]:
        lines += ["Files that cost the most:", "", *driver_lines(report, inline_code, config=cfg), ""]
    return lines


def safe_analyze(fp, base, head, config=None, waiting_upstreams=None):
    try:
        return analyze(fp, base, head, config=config, waiting_upstreams=waiting_upstreams)
    except Exception as error:
        log_failure(error)
        return {"grade": "?", "reason": UNAVAILABLE, "base": base, "head": head}


def log_failure(error):
    """Keep the cause in the log. repr() stops PR-controlled text from forging log lines."""
    details = "".join(traceback.format_tb(error.__traceback__))
    print(f"Rebase burden grade failed:\n{details}{error!r}", file=sys.stderr)
    if getattr(error, "stderr", None):
        print(f"stderr: {error.stderr!r}", file=sys.stderr)


def report_lines(fp, base, head, config=None, waiting_upstreams=None):
    """Render the advisory grade; a grader fault must never lose the surrounding report."""
    try:
        return render(
            safe_analyze(fp, base, head, config=config, waiting_upstreams=waiting_upstreams),
            fp.inline_code,
            config=config,
        )
    except Exception as error:
        log_failure(error)
        return render({"grade": "?", "reason": UNAVAILABLE})


def main(argv=None):
    import fork_footprint as fp

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", required=True)
    parser.add_argument("--head", default="HEAD")
    parser.add_argument("--json", action="store_true")
    parser.add_argument(
        "--waiting-upstream",
        action="append",
        default=[],
        metavar="LINEAGE=REF@SHA",
        help=f"Optional waiting upstream commit for live conflict replay (also ${WAITING_UPSTREAM_ENV})",
    )
    args = parser.parse_args(argv)
    try:
        waiting = parse_waiting_upstreams(args.waiting_upstream, os.environ.get(WAITING_UPSTREAM_ENV))
    except ValueError as error:
        parser.error(str(error))
    if args.json:
        print(json.dumps(safe_analyze(fp, args.base, args.head, waiting_upstreams=waiting), ensure_ascii=True))
    else:
        print("\n".join(report_lines(fp, args.base, args.head, waiting_upstreams=waiting)))


if __name__ == "__main__":
    main()
