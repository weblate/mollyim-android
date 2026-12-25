#!/usr/bin/env python3
# Copyright 2026 Collie contributors
# SPDX-License-Identifier: AGPL-3.0-only
"""Build a ref-dynamic dossier of a Collie fork's provenance and entanglement.

Driven by sibling ``fork_grader.toml`` (override with ``FORK_GRADER_CONFIG``).
"""
from __future__ import annotations

import argparse
import base64
from collections import Counter
import fnmatch
import hashlib
import json
import os
from pathlib import Path
import posixpath
import re
import subprocess
import sys
import tomllib
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

import fork_grader_config as fg_config


REPO = Path(__file__).resolve().parents[2]
MAX_PART_BYTES = 180_000
MAX_COMMENT_BYTES = 60_000


def get_config(config=None) -> fg_config.ForkGraderConfig:
    return config if config is not None else fg_config.load_config()


def git(*args):
    return subprocess.run(
        ["git", *map(str, args)],
        cwd=REPO,
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    ).stdout


def resolve(ref):
    return git("rev-parse", "--verify", "--end-of-options", f"{ref}^{{commit}}").decode().strip()


def parents(commit):
    return git("show", "-s", "--format=%P", commit).decode().split()


def is_ancestor(ancestor, descendant):
    """Return True if ``ancestor`` is a valid commit and an ancestor of ``descendant``."""
    check = subprocess.run(
        ["git", "cat-file", "-e", f"{ancestor}^{{commit}}"],
        cwd=REPO,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    if check.returncode != 0:
        return False
    res = subprocess.run(
        ["git", "merge-base", "--is-ancestor", ancestor, descendant],
        cwd=REPO,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    return res.returncode == 0


def upstream_merges(head, config=None):
    """Walk every reachable two-parent merge carrying a configured upstream trailer."""
    cfg = get_config(config)
    raw = git("log", "--merges", "--date-order", "--format=%H%x00%P%x00%B%x00", head).decode(errors="replace").split("\0")
    found = []
    for oid, parent_text, message in zip(raw[0::3], raw[1::3], raw[2::3]):
        oid, parent_text, message = oid.strip(), parent_text.strip(), message.strip()
        if not oid:
            continue
        ps = parent_text.split()
        if len(ps) != 2:
            continue
        match = cfg.match_upstream_trailer(message)
        if match:
            kind, repository, ref = match
            found.append({
                "commit": oid,
                "parent": ps[0],
                "upstream_parent": ps[1],
                "repository": repository,
                "kind": kind,
                "ref": ref,
            })
    return found


def suspicious_upstream_trailers(head, base=None, config=None):
    """Flag any non-merge (0- or 1-parent) commit carrying a configured upstream trailer."""
    cfg = get_config(config)
    rev = f"{base}..{head}" if base else head
    raw = git("log", "--no-merges", "--format=%H%x00%P%x00%B%x00", rev).decode(errors="replace").split("\0")
    flagged = []
    for oid, parent_text, message in zip(raw[0::3], raw[1::3], raw[2::3]):
        oid, parent_text, message = oid.strip(), parent_text.strip(), message.strip()
        if not oid:
            continue
        ps = parent_text.split()
        if len(ps) > 1:
            continue
        match = cfg.match_upstream_trailer(message)
        if match:
            kind, repository, ref = match
            flagged.append({
                "commit": oid,
                "parents": ps,
                "kind": kind,
                "repository": repository,
                "ref": ref,
            })
    return flagged


def untrailered_upstream_merges(head, merges=None, config=None):
    """Flag 2-parent merges after a lineage's last recorded upstream merge missing an upstream trailer.

    For each configured upstream lineage with a recorded upstream merge ``M_prev``
    (and upstream parent ``U_prev = M_prev^2``), walks ``--ancestry-path M_prev..head``
    so both direct first-parent merges and GitHub PR-wrapped merges are checked while
    upstream-internal history is skipped. A 2-parent merge ``M`` with parents ``(P1, P2)``
    triggers when ``M`` carries no configured upstream trailer, ``P1`` descends from
    ``M_prev``, ``P2`` does not descend from ``M_prev`` (excluding ordinary fork/PR merges),
    and ``U_prev`` is a strict ancestor of ``P2``.
    """
    cfg = get_config(config)
    discovered = merges if merges is not None else upstream_merges(head, config=cfg)
    latest_by_kind = {}
    for merge in discovered:
        latest_by_kind.setdefault(merge["kind"], merge)
    if not latest_by_kind:
        return []

    flagged_by_commit = {}
    for kind in cfg.lineage_keys:
        prev = latest_by_kind.get(kind)
        if not prev:
            continue
        m_prev = prev["commit"]
        u_prev = prev["upstream_parent"]
        if not is_ancestor(m_prev, head):
            continue
        raw = git(
            "log", "--ancestry-path", "--date-order", "--format=%H%x00%P%x00%B%x00", f"{m_prev}..{head}"
        ).decode(errors="replace").split("\0")
        descendants = {m_prev}
        candidates = []
        for oid, parent_text, message in zip(raw[0::3], raw[1::3], raw[2::3]):
            oid, parent_text, message = oid.strip(), parent_text.strip(), message.strip()
            if not oid:
                continue
            descendants.add(oid)
            ps = parent_text.split()
            if len(ps) == 2:
                candidates.append((oid, ps[0], ps[1], message))
        for oid, p1, p2, message in candidates:
            if p1 not in descendants or p2 in descendants:
                continue
            if cfg.match_upstream_trailer(message):
                continue
            if p2 == u_prev or not is_ancestor(u_prev, p2) or is_ancestor(p2, m_prev):
                continue
            if oid not in flagged_by_commit:
                flagged_by_commit[oid] = {
                    "commit": oid,
                    "parent": p1,
                    "upstream_parent": p2,
                    "kind": kind,
                    "lineages": [kind],
                    "after_merge": m_prev,
                    "after_upstream": u_prev,
                }
            elif kind not in flagged_by_commit[oid]["lineages"]:
                flagged_by_commit[oid]["lineages"].append(kind)
    return list(flagged_by_commit.values())


def latest_upstreams(merges):
    result = {}
    for merge in merges:
        result.setdefault(merge["kind"], merge["upstream_parent"])
    return result


def baseline_upstreams(head, merges=None, config=None):
    """Return latest upstream baseline commit(s), falling back to verified ``fork_bases``."""
    cfg = get_config(config)
    discovered = merges if merges is not None else upstream_merges(head, config=cfg)
    refs = latest_upstreams(discovered)
    for kind, upstream in cfg.upstreams.items():
        if kind in refs:
            continue
        candidates = [oid for oid in sorted(upstream.fork_bases) if is_ancestor(oid, head)]
        maxima = [
            oid for oid in candidates
            if not any(other != oid and is_ancestor(oid, other) for other in candidates)
        ]
        if len(maxima) == 1:
            refs[kind] = maxima[0]
    return refs


def is_fork_owned(path, config=None):
    return get_config(config).is_fork_owned(path)


def is_upstream_owned(path, upstream_tree_paths, config=None):
    if is_fork_owned(path, config=config):
        return False
    return path in upstream_tree_paths


def paths_between(a, b):
    raw = git("diff", "--no-ext-diff", "--no-textconv", "--name-only", "-z", "--no-renames", a, b, "--")
    return sorted({path.decode("utf-8", errors="surrogateescape") for path in raw.split(b"\0") if path})


def conflict_paths(section):
    """Parse conflict-list entries, preserving spaces and removing status suffixes."""
    result = set()
    statuses = (
        "both added", "both modified", "both deleted", "both renamed",
        "added by us", "added by them", "deleted by us", "deleted by them",
        "modified by us", "modified by them",
    )
    for line in section.split("\n"):
        if line.startswith(("- ", "* ")):
            path = line[2:]
        else:
            continue
        for status in statuses:
            suffix = f" ({status})"
            if path.endswith(suffix):
                path = path[:-len(suffix)]
                break
        if path:
            result.add(path)
    return result


def diff_text(a, b, paths=None, attr_source=None):
    if paths == []:
        return ""
    args = [f"--attr-source={attr_source}"] if attr_source else []
    args.extend(["--literal-pathspecs", "diff", "--no-ext-diff", "--no-textconv", "--no-renames", "--unified=3", a, b, "--"])
    if paths is not None:
        args.extend(paths)
    return git(*args).decode(errors="replace")


def diff_numstat(a, b, attr_source=None):
    """Return per-path added/deleted counts from Git's NUL-delimited output."""
    args = [f"--attr-source={attr_source}"] if attr_source else []
    raw = git(*args, "--literal-pathspecs", "diff", "--no-ext-diff", "--no-textconv", "--no-renames", "--numstat", "-z", a, b, "--")
    result = {}
    for record in raw.split(b"\0"):
        if not record:
            continue
        added, deleted, path = record.split(b"\t", 2)
        if added == b"-" or deleted == b"-":
            counts = (0, 0)
        else:
            counts = (int(added), int(deleted))
        result[path.decode("utf-8", errors="surrogateescape")] = counts
    return result


def diff_hunk_metadata(a, b, paths, attr_source=None):
    """Attribute hunks to exact tree paths, excluding descendants of replaced files."""
    counts, spans = Counter(), {}
    for path in paths:
        path_bytes = os.fsencode(path)
        args = [f"--attr-source={attr_source}"] if attr_source else []
        args.extend([
            "-c", "core.quotePath=true", "--literal-pathspecs", "diff", "--no-ext-diff", "--no-textconv",
            "--no-renames", "--default-prefix", "--unified=3", a, b, "--", path,
        ])
        patch = subprocess.run(
            ["git", *args],
            cwd=REPO,
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        ).stdout
        raw_header = b"diff --git a/" + path_bytes + b" b/" + path_bytes
        quoted_old = _git_quote_path(b"a/" + path_bytes)
        quoted_new = _git_quote_path(b"b/" + path_bytes)
        quoted_header = b"diff --git " + quoted_old + b" " + quoted_new
        section_path = None
        for line in patch.split(b"\n"):
            if line.startswith(b"diff --git "):
                section_path = path if line in (raw_header, quoted_header) else None
            elif section_path == path and line.startswith(b"@@"):
                counts[path] += 1
                match = re.match(rb"@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@", line)
                if match:
                    spans.setdefault(path, []).append({
                        "old_start": int(match[1]),
                        "old_count": int(match[2] or 1),
                        "new_start": int(match[3]),
                        "new_count": int(match[4] or 1),
                    })
    return sum(counts.values()), counts, spans


def _git_quote_path(path):
    """Return Git's core.quotePath=true C-style spelling for a path."""
    escapes = {
        7: b"\\a", 8: b"\\b", 9: b"\\t", 10: b"\\n", 11: b"\\v", 12: b"\\f", 13: b"\\r",
        34: b'\\"', 92: b"\\\\",
    }
    if not any(byte < 32 or byte >= 127 or byte in (34, 92) for byte in path):
        return path
    quoted = bytearray(b'"')
    for byte in path:
        if byte in escapes:
            quoted.extend(escapes[byte])
        elif byte < 32 or byte >= 127:
            quoted.extend(f"\\{byte:03o}".encode("ascii"))
        else:
            quoted.append(byte)
    quoted.append(34)
    return bytes(quoted)


def display_text(value):
    """Make arbitrary Git path bytes safe for UTF-8 JSON and Markdown output."""
    return "".join(
        f"\\x{ord(char) - 0xdc00:02x}" if 0xdc80 <= ord(char) <= 0xdcff else
        "\\\\" if char == "\\" else char
        for char in str(value)
    )


def json_safe(value):
    """Replace surrogateescaped path bytes before writing user-facing JSON."""
    if isinstance(value, str):
        return display_text(value)
    if isinstance(value, list):
        return [json_safe(item) for item in value]
    if isinstance(value, tuple):
        return [json_safe(item) for item in value]
    if isinstance(value, dict):
        return {json_safe(key): json_safe(item) for key, item in value.items()}
    return value


def domain(path, config=None):
    cfg = get_config(config)
    low = path.lower()
    hints = cfg.paths.domain_hints
    for hint in hints[:-1]:
        if any(word.lower() in low for word in hint.keywords):
            return hint.id, hint.title
    last = hints[-1]
    return last.id, last.title


def runtime_path(path, config=None):
    return get_config(config).is_runtime_path(path)


def is_string_path(path, config=None):
    return get_config(config).is_localization(path)


def tree_blobs(commit):
    output = git("ls-tree", "-r", "-z", "--full-tree", commit)
    result = {}
    for record in output.split(b"\0"):
        if not record:
            continue
        metadata, path = record.split(b"\t", 1)
        fields = metadata.split()
        if len(fields) == 3 and fields[1] == b"blob":
            result[path.decode("utf-8", errors="surrogateescape")] = fields[2].decode("ascii")
    return result


def provenance_classes(cfg: fg_config.ForkGraderConfig) -> tuple[str, ...]:
    prefix = cfg.provenance_prefix
    primary = cfg.hotspot.primary_lineage
    secondary = [k for k in cfg.lineage_keys if k != primary]
    return (
        f"{prefix}-original",
        f"{prefix}-modified",
        "upgrade-seam",
        *(f"{k}-inherited" for k in secondary),
        f"{primary}-inherited",
    )


def provenance(path, head_tree, upstream_trees, seam_paths=None, config=None):
    """Classify a head file against upstream snapshots and merge conflict evidence."""
    cfg = get_config(config)
    prefix = cfg.provenance_prefix
    primary = cfg.hotspot.primary_lineage
    current = head_tree.get(path)
    present = {kind: tree.get(path) for kind, tree in upstream_trees.items()}
    present = {kind: blob for kind, blob in present.items() if blob is not None}
    if not present:
        return f"{prefix}-original"
    if current is not None and current in (seam_paths or {}).get(path, set()):
        return "upgrade-seam"
    primary_blob = present.get(primary)
    for kind in cfg.lineage_keys:
        if kind != primary and kind in present and current == present[kind] and current != primary_blob:
            return f"{kind}-inherited"
    if primary in present and current == primary_blob:
        return f"{primary}-inherited"
    return f"{prefix}-modified"


def ref_text(head, path):
    """Read a tracked file from the requested commit, never the checkout."""
    try:
        return git("show", f"{head}:{path}").decode("utf-8", errors="replace")
    except subprocess.CalledProcessError:
        return None


def feature_matches(parts, pattern):
    """Match component-aware glob patterns (including **)."""
    segments = pattern.split("/")

    def visit(path_parts, index):
        if index == len(segments):
            return not path_parts
        segment = segments[index]
        if segment == "**":
            if index == len(segments) - 1:
                return True
            return any(visit(path_parts[offset:], index + 1) for offset in range(len(path_parts) + 1))
        return bool(path_parts and fnmatch.fnmatchcase(path_parts[0], segment) and visit(path_parts[1:], index + 1))

    return visit(parts, 0)


def drift_paths(changed, primary_tree, other_tree, head_tree, merge_trees=(), *, single_upstream=False, config=None):
    """Return local edits that overlap existing divergence."""
    result = []
    if single_upstream:
        upstream_set = set(primary_tree)
        for path in changed:
            if not is_upstream_owned(path, upstream_set, config=config):
                continue
            upstream_blob = primary_tree.get(path)
            base_blob = other_tree.get(path)
            current = head_tree.get(path)
            if upstream_blob is None or base_blob == upstream_blob:
                continue
            if current is not None and current == upstream_blob:
                continue
            if current is not None and any(tree.get(path) == current for tree in merge_trees):
                continue
            result.append(path)
        return sorted(result)

    for path in changed:
        primary_blob, other_blob, current = primary_tree.get(path), other_tree.get(path), head_tree.get(path)
        if primary_blob == other_blob or (current is not None and current in (primary_blob, other_blob)):
            continue
        if current is not None and any(tree.get(path) == current for tree in merge_trees):
            continue
        result.append(path)
    return sorted(result)


def chunks(text, limit=None):
    limit = limit or MAX_PART_BYTES
    lines, part, size = text.splitlines(keepends=True), [], 0
    result = []
    for line in lines:
        n = len(line.encode("utf-8", errors="replace"))
        if n > limit:
            if part:
                result.append("".join(part))
                part, size = [], 0
            fragment, fragment_size = [], 0
            for char in line:
                char_size = len(char.encode("utf-8", errors="replace"))
                if fragment and fragment_size + char_size > limit:
                    result.append("".join(fragment))
                    fragment, fragment_size = [], 0
                fragment.append(char)
                fragment_size += char_size
            if fragment:
                result.append("".join(fragment))
            continue
        if part and size + n > limit:
            result.append("".join(part))
            part, size = [], 0
        part.append(line)
        size += n
    if part or not result:
        result.append("".join(part))
    return result


def write_text_parts(out, stem, text, limit):
    """Write text in bounded parts and return their names."""
    parts = chunks(text, limit)
    names = []
    for i, part in enumerate(parts, 1):
        name = f"{stem}-{i:03}.md" if len(parts) > 1 else f"{stem}.md"
        (out / name).write_text(part)
        names.append(name)
    return names


def write_json_parts(out, stem, rows, limit):
    """Write complete JSON rows in bounded arrays and a compact pointer file."""
    encoded = json.dumps(json_safe(rows), ensure_ascii=True, indent=2) + "\n"
    if len(encoded.encode("utf-8")) <= limit:
        name = f"{stem}.json"
        (out / name).write_text(encoded)
        return name, [name]
    parts, current = [], []
    for row in rows:
        candidate = current + [row]
        rendered = json.dumps(json_safe(candidate), ensure_ascii=True, indent=2) + "\n"
        if current and len(rendered.encode("utf-8")) > limit:
            parts.append(current)
            current = [row]
        else:
            current = candidate
    if current:
        parts.append(current)
    names = []
    for i, part in enumerate(parts, 1):
        name = f"{stem}-{i:03}.json"
        rendered = json.dumps(json_safe(part), ensure_ascii=True, indent=2) + "\n"
        if len(rendered.encode("ascii")) > limit:
            compact = json.dumps(json_safe(part), ensure_ascii=True, separators=(",", ":")) + "\n"
            if len(compact.encode("ascii")) <= limit:
                rendered = compact
            elif len(part) == 1:
                compact_rows = [_fit_json_record(part[0], max(1, limit - 3))]
                rendered = json.dumps(json_safe(compact_rows), ensure_ascii=True, separators=(",", ":")) + "\n"
            else:
                compact_rows = [_fit_json_record(row, max(1, limit - 3)) for row in part]
                rendered = json.dumps(json_safe(compact_rows), ensure_ascii=True, separators=(",", ":")) + "\n"
        if len(rendered.encode("utf-8")) > limit:
            raise ValueError(f"JSON record in {stem} cannot fit the {limit}-byte part limit")
        (out / name).write_text(rendered)
        names.append(name)
    pointer = f"{stem}.json"
    (out / pointer).write_text(json.dumps({"count": len(rows), "parts": names}, separators=(",", ":")) + "\n")
    return pointer, names


def _fit_json_record(row, budget):
    """Shorten string values as needed to fit one valid record in a JSON part."""
    result = json_safe(row)
    current_size = len(json.dumps([result], ensure_ascii=True, separators=(",", ":")).encode("ascii")) + 1
    while current_size > budget:
        candidates = []

        def collect(value, path):
            if isinstance(value, dict):
                for child_key, child in value.items():
                    collect(child, path + [child_key])
            elif isinstance(value, list):
                for index, child in enumerate(value):
                    collect(child, path + [index])
            elif isinstance(value, str) and len(value) > 0:
                marker = "…"
                reduced = value[:max(0, len(value) // 2)] + marker
                if reduced != value:
                    reduction = (
                        len(json.dumps(value, ensure_ascii=True))
                        - len(json.dumps(reduced, ensure_ascii=True))
                    )
                    if reduction > 0:
                        candidates.append((reduction, path, reduced))

        collect(result, [])
        if not candidates:
            raise ValueError("JSON record cannot be shortened enough to fit the byte limit")
        reduction, path, reduced = max(candidates, key=lambda item: item[0])
        previous_size = current_size
        if path:
            parent = result
            for item in path[:-1]:
                parent = parent[item]
            parent[path[-1]] = reduced
        else:
            result = reduced
        current_size -= reduction
        if current_size >= previous_size:
            raise ValueError("JSON record cannot be shortened enough to fit the byte limit")
    return result


def dossiers(head_ref, out, since_ref=None, max_kb=150, config=None):
    cfg = get_config(config)
    primary = cfg.hotspot.primary_lineage
    primary_inherited = f"{primary}-inherited"
    original_class = f"{cfg.provenance_prefix}-original"
    head = resolve(head_ref)
    discovered_merges = upstream_merges(head, config=cfg)
    since = resolve(since_ref) if since_ref else None
    if since:
        incremental = set(git("rev-list", f"{since}..{head}").decode().splitlines())
        merges = [m for m in discovered_merges if m["commit"] in incremental]
    else:
        merges = discovered_merges
    max_bytes = max(1, int(max_kb * 1024))
    out.mkdir(parents=True, exist_ok=True)
    domain_ids = {hint.id.lower() for hint in cfg.paths.domain_hints}
    for path in out.iterdir():
        stem, sep, ext = path.name.rpartition(".")
        is_owned_domain = bool(
            sep
            and ext in {"md", "diff", "json"}
            and any(stem == did or stem.startswith(f"{did}-") for did in domain_ids)
        )
        if path.is_file() and (
            is_owned_domain
            or re.fullmatch(r"files-\d+\.jsonl", path.name)
            or re.fullmatch(r"security-leads(?:-\d+)?\.json", path.name)
            or re.fullmatch(r"index(?:-\d+)?\.json", path.name)
            or path.name in {"INDEX.md", "index.json", "security-leads.json", "manifest-and-build-delta.md"}
        ):
            path.unlink()
    domains = {hint.id: {"id": hint.id, "title": hint.title, "files": [], "diff_parts": []} for hint in cfg.paths.domain_hints}
    seam_domain_id = cfg.paths.domain_hints[-1].id
    manifest = []
    excluded_noise = 0
    upstream_refs = baseline_upstreams(head, discovered_merges, config=cfg)
    upstream_trees = {kind: tree_blobs(ref) for kind, ref in upstream_refs.items()}
    head_tree = tree_blobs(head)
    empty_tree = subprocess.run(
        ["git", "hash-object", "-t", "tree", "--stdin"],
        cwd=REPO,
        input=b"",
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    ).stdout.decode().strip()
    if since:
        candidate_paths = set(paths_between(since, head))
    else:
        candidate_paths = set()
        for ref in upstream_refs.values():
            candidate_paths.update(paths_between(ref, head))
        for kind in upstream_refs:
            merge = next((m for m in discovered_merges if m["kind"] == kind), None)
            if merge:
                candidate_paths.update(paths_between(merge["parent"], merge["commit"]))
    seam_paths = {}
    for merge in discovered_merges:
        message = git("show", "-s", "--format=%B", merge["commit"]).decode(errors="replace")
        section = re.search(r"Conflicts at merge time:\s*(.*?)(?:\n\n|\Z)", message, re.S)
        if section:
            merge_tree = tree_blobs(merge["commit"])
            for conflict_path in conflict_paths(section.group(1)):
                if merge_tree.get(conflict_path) is not None:
                    seam_paths.setdefault(conflict_path, set()).add(merge_tree[conflict_path])
    for path in sorted(candidate_paths):
        if not runtime_path(path, config=cfg):
            excluded_noise += 1
            continue
        classification = provenance(path, head_tree, upstream_trees, seam_paths, config=cfg)
        if classification == primary_inherited:
            continue
        key, _ = domain(path, config=cfg)
        if classification == "upgrade-seam":
            key = seam_domain_id
        context = ",".join(f"{kind}:{ref}" for kind, ref in upstream_refs.items())
        record = {
            "path": path,
            "merge": "",
            "upstream": context,
            "parent": "",
            "comparison": "head-vs-upstream",
            "provenance": classification,
        }
        domains[key]["files"].append(record)
        manifest.append(record)
        wrote_diff = False
        for kind, ref in upstream_refs.items():
            if upstream_trees[kind].get(path) is None:
                continue
            text = diff_text(ref, head, [path])
            if not text:
                merge = next(
                    (m for m in discovered_merges if m["kind"] == kind and path in paths_between(m["parent"], m["commit"])),
                    None,
                )
                if merge:
                    text = diff_text(merge["parent"], head, [path])
            if not text:
                continue
            for i, part in enumerate(chunks(text, max_bytes), 1):
                name = f"{key.lower()}-{kind}-{hashlib.sha1(path.encode('utf-8', errors='surrogateescape')).hexdigest()[:10]}-{i:03}.diff"
                (out / name).write_text(part)
                domains[key]["diff_parts"].append(name)
                wrote_diff = True
        if classification == original_class and not wrote_diff:
            source = since or empty_tree
            text = diff_text(source, head, [path])
            if text:
                for i, part in enumerate(chunks(text, max_bytes), 1):
                    name = f"{key.lower()}-original-{hashlib.sha1(path.encode('utf-8', errors='surrogateescape')).hexdigest()[:10]}-{i:03}.diff"
                    (out / name).write_text(part)
                    domains[key]["diff_parts"].append(name)
    security = security_leads(head, merges, config=cfg)
    upstream_desc = " and ".join(u.display_name for u in cfg.upstreams.values())
    for key, entry in domains.items():
        lines = [
            f"# {key}: {entry['title']}",
            "",
            f"Head: `{head}`",
            "",
            f"Since: `{since or 'latest upstream baseline'}`",
            "",
            f"Current runtime files are compared with the latest {upstream_desc} tree. `upgrade-seam` includes paths identified in recorded merge conflict messages.",
            "",
        ]
        lines += [f"- {inline_code(row['path'])} — {row['provenance']}" for row in entry["files"]]
        lines += ["", "#### Diff parts", "", *[f"- [{name}]({name})" for name in entry["diff_parts"]], ""]
        stem = key.lower()
        body = "\n".join(lines) + "\n"
        markdown_parts = write_text_parts(out, stem, body, max_bytes)
        if len(markdown_parts) > 1:
            overview = [
                f"# {key}: {entry['title']}",
                "",
                f"Head: `{head}`",
                f"Since: `{since or 'latest upstream baseline'}`",
                "",
                "Dossier content is split into bounded parts:",
                "",
            ]
            overview += [f"- [{name}]({name})" for name in markdown_parts]
            (out / f"{stem}.md").write_text("\n".join(overview) + "\n")
        manifest_pointer, manifest_parts = write_json_parts(out, f"{stem}-files", entry["files"], max_bytes)
        entry["markdown_parts"] = markdown_parts
        entry["manifest"] = manifest_pointer
        entry["manifest_parts"] = manifest_parts
        entry["file_count"] = len(entry["files"])
        entry["diff_part_count"] = len(entry["diff_parts"])
        del entry["files"]
        del entry["diff_parts"]
    security_pointer, security_parts = write_json_parts(out, "security-leads", security, max_bytes)
    delta = manifest_delta(head, merges, config=cfg)
    (out / "manifest-and-build-delta.md").write_text(delta)
    observed_provenance = Counter(row["provenance"] for row in manifest)
    provenance_counts = {name: observed_provenance[name] for name in provenance_classes(cfg)}
    index = {
        "head": head,
        "since": since,
        "upstream_merges": merges,
        "domains": domains,
        "security_leads": len(security),
        "security_lead_manifest": security_pointer,
        "security_lead_parts": security_parts,
        "runtime_file_rows": len(manifest),
        "excluded_non_runtime_rows": excluded_noise,
        "provenance_counts": dict(provenance_counts),
        "bounded_part_bytes": max_bytes,
    }
    index_text = json.dumps(json_safe(index), indent=2, ensure_ascii=True) + "\n"
    if len(index_text.encode("utf-8")) <= max_bytes:
        (out / "index.json").write_text(index_text)
    else:
        compact = {key: value for key, value in index.items() if key not in ("domains", "upstream_merges")}
        part_base = {**compact, "domains": {}, "upstream_merges": []}
        groups = []
        current = {"domains": {}, "upstream_merges": []}
        entries = [("domains", key, value) for key, value in domains.items()]
        entries += [("upstream_merges", str(i), merge) for i, merge in enumerate(merges)]
        for section, key, value in entries:
            candidate = {
                **current,
                section: {**current[section], key: value} if section == "domains" else current[section] + [value],
            }
            if (current["domains"] or current["upstream_merges"]) and len(
                (json.dumps({**part_base, **candidate}, separators=(",", ":"), ensure_ascii=True) + "\n").encode()
            ) > max_bytes:
                groups.append(current)
                current = {"domains": {}, "upstream_merges": []}
                candidate = {**current, section: {key: value} if section == "domains" else [value]}
            current = candidate
        if current["domains"] or current["upstream_merges"]:
            groups.append(current)
        names = []
        for i, group in enumerate(groups, 1):
            name = f"index-{i:03}.json"
            (out / name).write_text(json.dumps({**part_base, **group}, separators=(",", ":"), ensure_ascii=True) + "\n")
            names.append(name)
        (out / "index.json").write_text(json.dumps({**compact, "parts": names}, separators=(",", ":")) + "\n")
    md = [
        f"# {cfg.repo_label} fork review dossiers",
        "",
        f"Head: `{head}`",
        f"Since: `{since or 'all history'}`",
        "",
        "| Domain | Runtime files | Diff parts |",
        "|---|---:|---:|",
    ]
    for key, entry in domains.items():
        md.append(f"| [{key}: {entry['title']}]({key.lower()}.md) | {entry['file_count']} | {entry['diff_part_count']} |")
    md += ["", f"See [manifest and build delta](manifest-and-build-delta.md) and [security leads]({security_pointer})."]
    (out / "INDEX.md").write_text("\n".join(md) + "\n")
    return index


def manifest_delta(head, merges, config=None):
    cfg = get_config(config)
    changed_by_merge = {m["commit"]: paths_between(m["parent"], m["commit"]) for m in merges}
    names = cfg.paths.manifest_filenames
    paths = sorted({
        p for changed in changed_by_merge.values() for p in changed
        if posixpath.basename(p) in names or p in names
    })
    rows = ["# Manifest and build delta", "", f"Head: `{head}`", "", "| Path | Upstream merge |", "|---|---|"]
    rows += [f"| {inline_code(p)} | `{m['commit'][:12]}` |" for m in merges for p in paths if p in changed_by_merge[m["commit"]]]
    footer = ["", "No manifest or build files changed in discovered upgrades."] if not paths else ["", f"{len(paths)} distinct manifest/build paths."]
    return "\n".join(rows + footer) + "\n"


def security_leads(head, merges, config=None):
    """Discover content-driven security review leads from upstream merges and CodeQL reviews."""
    cfg = get_config(config)
    sec_re = cfg.paths.security_re
    result = []
    if sec_re is not None:
        scan_suffixes = cfg.paths.runtime_suffixes or cfg.hotspot.source_suffixes
        for merge in merges:
            additions = diff_numstat(merge["parent"], merge["commit"])
            for path in paths_between(merge["parent"], merge["commit"]):
                if scan_suffixes and not path.lower().endswith(scan_suffixes):
                    continue
                if additions.get(path, (0, 0))[0] == 0:
                    continue
                patch = diff_text(merge["parent"], merge["commit"], [path])
                matches = [
                    (line.strip()[:180], sec_re.search(line).group(0).lower())
                    for line in added_patch_lines(patch)
                    if sec_re.search(line)
                ]
                for evidence, rule in matches[:30]:
                    result.append({
                        "kind": "upstream-added-code-match",
                        "path": path,
                        "merge": merge["commit"],
                        "upstream": merge["repository"],
                        "rule": rule,
                        "evidence": evidence,
                        "truncated": len(matches) > 30,
                    })
    head_files = tree_blobs(head)
    reviewed_path = ".github/codeql/reviewed-findings.json"
    reviewed_text = ref_text(head, reviewed_path) if reviewed_path in head_files else None
    if reviewed_text is not None:
        try:
            data = json.loads(reviewed_text)
            for finding in data.get("reviews", []):
                result.append({
                    "source": reviewed_path,
                    "kind": "reviewed-codeql",
                    "id": finding.get("id"),
                    "rule": finding.get("rule"),
                    "disposition": finding.get("disposition"),
                    "path": finding.get("location", {}).get("uri"),
                })
        except (ValueError, OSError):
            pass
    return result


def added_patch_lines(patch):
    """Return additions without treating unified-diff file headers as content."""
    result, in_hunk = [], False
    for line in patch.split("\n"):
        if line.startswith("diff --git "):
            in_hunk = False
        elif line.startswith("@@"):
            in_hunk = True
        elif in_hunk and line.startswith("+"):
            result.append(line[1:])
    return result


def entanglement(base_ref, head_ref, history_ref=None, config=None):
    cfg = get_config(config)
    head = resolve(head_ref)
    history = resolve(history_ref) if history_ref else head
    merges = upstream_merges(history, config=cfg)
    latest_refs = baseline_upstreams(history, merges, config=cfg)
    primary = cfg.hotspot.primary_lineage
    if base_ref:
        base = resolve(base_ref)
    elif merges:
        base = resolve(merges[0]["upstream_parent"])
    elif primary in latest_refs:
        base = latest_refs[primary]
    else:
        base = git("rev-list", "--max-parents=0", head).decode().splitlines()[-1]
    upgrade_rows, hunk_scatter = [], []
    for merge in merges:
        first = paths_between(merge["parent"], merge["commit"])
        second = paths_between(merge["upstream_parent"], merge["commit"])
        overlap = sorted(set(first) & set(second))
        numstat = diff_numstat(merge["upstream_parent"], merge["commit"], attr_source=history if history_ref else None)
        hunks, path_hunks, spans = diff_hunk_metadata(
            merge["upstream_parent"],
            merge["commit"],
            second,
            attr_source=history if history_ref else None,
        )
        added_lines = sum(numstat.get(path, (0, 0))[0] for path in second)
        row = {
            "commit": merge["commit"],
            "kind": merge["kind"],
            "ref": merge["ref"],
            "first_parent_files": len(first),
            "upstream_files": len(second),
            "shared_files": len(overlap),
            "hunks": hunks,
            "added_lines": added_lines,
            "hunk_scatter": dict(path_hunks.most_common()),
            "hunk_spans": spans,
            "shared_paths": overlap,
            "upstream_paths": second,
        }
        upgrade_rows.append(row)
        hunk_scatter.append({"commit": merge["commit"], "files": len(second), "hunks": hunks, "spans": spans})
    delta_base = git("merge-base", base, head).decode().strip()
    changed = paths_between(delta_base, head)
    layer_paths = {}
    commits = git("rev-list", "--no-merges", f"{base}..{head}").decode().splitlines()
    for commit in commits:
        layer = git("show", "-s", "--format=%(trailers:key=Layer,valueonly)", commit).decode().strip()
        if not layer:
            continue
        for path in paths_between(f"{commit}^", commit):
            layer_paths.setdefault(path, set()).add(layer)
    feature_collisions = {
        path: sorted(layers) for path, layers in layer_paths.items()
        if path in changed and len(layers) > 2
    }
    catalog_ref = history if history_ref else head
    for catalog_path in cfg.paths.catalog_paths:
        text = ref_text(catalog_ref, catalog_path)
        if not text:
            continue
        try:
            catalog = tomllib.loads(text)
            if catalog.get("layers"):
                feature_paths = {}
                for name, spec in catalog["layers"].items():
                    if "alias_of" in spec:
                        continue
                    patterns = spec.get("paths", [])
                    for path in changed:
                        if any(feature_matches(path.split("/"), pattern) for pattern in patterns):
                            feature_paths.setdefault(path, set()).add(name)
                feature_collisions = {p: sorted(names) for p, names in feature_paths.items() if len(names) > 2}
                break
            if catalog.get("features"):
                feature_paths = {}
                for name, spec in catalog["features"].items():
                    patterns = spec.get("paths", []) + spec.get("shared_paths", [])
                    for path in changed:
                        if any(feature_matches(path.split("/"), pattern) for pattern in patterns):
                            feature_paths.setdefault(path, set()).add(name)
                feature_collisions = {p: sorted(names) for p, names in feature_paths.items() if len(names) > 2}
                break
        except (OSError, ValueError, KeyError):
            continue

    drift = []
    if len(cfg.upstreams) > 1:
        secondaries = [k for k in cfg.lineage_keys if k != primary and k in latest_refs]
        if primary in latest_refs and secondaries:
            primary_tree = tree_blobs(latest_refs[primary])
            other_tree = tree_blobs(latest_refs[secondaries[0]])
            merge_trees = [tree_blobs(m["commit"]) for m in merges]
            drift = drift_paths(changed, primary_tree, other_tree, tree_blobs(head), merge_trees, config=cfg)
    elif primary in latest_refs:
        primary_tree = tree_blobs(latest_refs[primary])
        base_tree = tree_blobs(base)
        merge_trees = [tree_blobs(m["commit"]) for m in merges]
        drift = drift_paths(
            changed, primary_tree, base_tree, tree_blobs(head), merge_trees, single_upstream=True, config=cfg
        )

    code_added = strings_added = 0
    for path, (added, _deleted) in diff_numstat(delta_base, head, attr_source=history if history_ref else None).items():
        if is_string_path(path, config=cfg):
            strings_added += added
        else:
            code_added += added
    conflicts = Counter()
    for merge in merges:
        message = git("show", "-s", "--format=%B", merge["commit"]).decode(errors="replace")
        section = re.search(r"Conflicts at merge time:\s*(.*?)(?:\n\n|\Z)", message, re.S)
        paths = conflict_paths(section.group(1)) if section else set()
        if not paths:
            continue
        conflicts.update(paths)
        followups = git("rev-list", "--first-parent", f"{merge['commit']}..{history}").decode().splitlines()
        for commit in followups:
            message = git("show", "-s", "--format=%s%n%b", commit).decode(errors="replace")
            if not re.search(r"(fix|resolve|conflict)", message, re.I):
                continue
            conflicts.update(set(paths_between(f"{commit}^", commit)) & paths)
    untrailered = untrailered_upstream_merges(
        head,
        merges=merges if history == head else None,
        config=cfg,
    )
    return {
        "base": base,
        "delta_base": delta_base,
        "head": head,
        "upgrade_conflict_recurrence": [{"path": p, "count": n} for p, n in conflicts.most_common()],
        "upgrade_hunk_scatter": hunk_scatter,
        "upgrade_merges": upgrade_rows,
        "untrailered_upstream_merges": untrailered,
        "feature_collisions": [{"path": p, "layers": labels} for p, labels in sorted(feature_collisions.items())],
        "drift_intersection": drift,
        "added_code_to_localized_string_ratio": {
            "code": code_added,
            "localized_strings": strings_added,
            "ratio": round(code_added / strings_added, 3) if strings_added else None,
        },
    }


def markdown(report):
    ratio = report["added_code_to_localized_string_ratio"]
    ratios = f"{ratio['code']} code / {ratio['localized_strings']} localized string lines" + (
        f" (ratio {ratio['ratio']})" if ratio["ratio"] is not None else " (no localized string lines)"
    )
    lines = [
        "## Fork entanglement",
        "",
        f"Base: `{report['base']}`",
        f"Head: `{report['head']}`",
        "",
        f"Added-line mix: {ratios}.",
        "",
        "### Upgrade hunk scatter",
        "",
        "| Upgrade | Changed files | Hunks | Shared parent paths |",
        "|---|---:|---:|---:|",
    ]
    for row in report["upgrade_hunk_scatter"]:
        shared = next((m["shared_files"] for m in report["upgrade_merges"] if m["commit"] == row["commit"]), 0)
        lines.append(f"| `{row['commit'][:12]}` | {row['files']} | {row['hunks']} | {shared} |")
    lines += ["", "### Repeated integration paths", ""]
    repeated = [r for r in report["upgrade_conflict_recurrence"] if r["count"] > 1]
    lines += [f"- {inline_code(r['path'])} ({r['count']} recorded conflicts or follow-up fixes)" for r in repeated[:30]] or ["- None found."]
    lines += ["", "### Feature collisions", ""]
    lines += [f"- {inline_code(row['path'])}: {', '.join(row['layers'])}" for row in report["feature_collisions"][:30]] or ["- None found."]
    if report["drift_intersection"]:
        lines += ["", f"### Changed upstream paths overlapping prior fork edits: {len(report['drift_intersection'])}", ""]
        lines += [f"- {inline_code(p)}" for p in report["drift_intersection"][:50]]
    if report.get("untrailered_upstream_merges"):
        lines += ["", "### Untrailered upstream merges (warning)", ""]
        lines += [
            f"- {inline_code(item['commit'][:12])} (after {inline_code(item['after_merge'][:12])}, "
            f"lineage `{'/'.join(item.get('lineages', [item['kind']]))}` — missing upstream trailer)"
            for item in report["untrailered_upstream_merges"][:12]
        ]
    return "\n".join(lines) + "\n"


def pr_markdown(report, config=None, waiting_upstreams=None):
    cfg = get_config(config)
    primary = cfg.hotspot.primary_lineage
    primary_name = cfg.primary_upstream.display_name
    base, head = report["base"], report["head"]
    refs = baseline_upstreams(base, config=cfg)
    trees = {kind: set(tree_blobs(ref)) for kind, ref in refs.items()}
    upstream_owned = {
        path for tree in trees.values() for path in tree if is_upstream_owned(path, tree, config=cfg)
    }
    delta_base = report.get("delta_base") or base
    touched = sorted(upstream_owned & set(paths_between(delta_base, head)))
    import check_upstream_hotspots as busy

    busy.REPO_DIR = REPO
    edits = {path: busy.file_edit(base, delta_base, head, path, config=cfg) for path in touched}
    totals = busy.Edit(*(sum(column) for column in zip(*edits.values()))) if edits else busy.Edit(0, 0, 0, 0, 0)
    repeated = {r["path"] for r in report["upgrade_conflict_recurrence"] if r["count"] > 1}
    hotspots = sorted(repeated & set(touched))
    domains = Counter(domain(p, config=cfg)[0] for p in touched if runtime_path(p, config=cfg))
    string_edits = [p for p in touched if is_string_path(p, config=cfg)]
    reference = [
        f"Base: {inline_code(base)} · Head: {inline_code(head)}",
        "",
        f"- Upstream files touched: **{len(touched)}**. Estimated changes: **{totals.summary()}**.",
        f"- Historical repeat-conflict hotspots hit: **{len(hotspots)}**.",
        f"- Inline edits to upstream localized strings: **{len(string_edits)}**.",
        "- Affected security domains: " + (", ".join(f"{k} ({v})" for k, v in sorted(domains.items())) or "none identified") + ".",
    ]
    if report["drift_intersection"]:
        reference.append(f"- Prior upstream divergence overlaps: **{len(report['drift_intersection'])}**.")
    if hotspots:
        reference.append("- Repeated hotspots: " + ", ".join(inline_code(p) for p in hotspots[:12]) + ".")
    if string_edits:
        reference.append("- Localized strings: " + ", ".join(inline_code(p) for p in string_edits[:12]) + ".")
    suspicious = suspicious_upstream_trailers(head, base=delta_base, config=cfg)
    if suspicious:
        short_ids = ", ".join(inline_code(item["commit"][:12]) for item in suspicious[:8])
        reference.append(f"- Single-parent commits carrying an upstream trailer (not a merge): **{len(suspicious)}** ({short_ids}).")
    untrailered = report.get("untrailered_upstream_merges")
    if untrailered is None:
        untrailered = untrailered_upstream_merges(head, config=cfg)
    if untrailered:
        short_ids = ", ".join(inline_code(item["commit"][:12]) for item in untrailered[:8])
        reference.append(
            f"- Two-parent merges missing an upstream trailer (baseline may be stale): "
            f"**{len(untrailered)}** ({short_ids})."
        )
    divergence = {}
    if primary in refs and not busy.range_has_upstream_merge(base, head, config=cfg):
        for path in touched:
            if path in trees[primary] and is_upstream_owned(path, trees[primary], config=cfg):
                divergence[path] = tuple(
                    busy.file_edit(base, refs[primary], rev, path, config=cfg)
                    for rev in (delta_base, head)
                )
    import rebase_grade

    lines = rebase_grade.report_lines(
        sys.modules[__name__], base, head, config=cfg, waiting_upstreams=waiting_upstreams
    ) + busy_upstream_lines(
        base, head, edits, divergence, reference, config=cfg, primary_name=primary_name
    )
    return "\n".join(lines).rstrip() + "\n"


def divergence_summary(pairs):
    """Count a replaced line once, with the same baseline on both sides."""
    def counts(edits):
        return (
            sum(e.hunks for e in edits),
            sum(e.replaced for e in edits),
            sum(e.inserted for e in edits),
            sum(e.deleted for e in edits),
        )

    before, after = (counts(side) for side in zip(*pairs))
    return ", ".join(
        f"{label} {a} → {b}"
        for label, a, b in zip(("hunks", "replaced", "inserted", "deleted"), before, after)
    )


def target_policy_matches(base, config=None):
    """Compare the trusted publisher with the target checker and config without executing target code."""
    cfg = get_config(config)
    here = Path(__file__).resolve().parent
    files = [
        here / "check_upstream_hotspots.py",
        here / "fork_grader_config.py",
    ]
    if cfg.path.resolve() == here / "fork_grader.toml":
        files.append(cfg.path)
    return all(
        path.is_file() and ref_text(base, "tooling/ci/" + path.name) == path.read_text(encoding="utf-8")
        for path in files
    )


def busy_upstream_lines(base, head, edits, divergence=None, reference=(), config=None, primary_name=None):
    """Lead with code review tasks. Only the required check sees the live PR description."""
    import check_upstream_hotspots as busy

    cfg = get_config(config)
    primary_name = primary_name or cfg.primary_upstream.display_name
    tasks_text = busy.investigations(cfg)
    busy.REPO_DIR = REPO
    divergence = divergence or {}
    rows = []
    release = None
    try:
        if busy.range_has_upstream_merge(base, head, config=cfg):
            decision = "Upstream merge is exempt from edit limits"
        else:
            release, rows = busy.busy_file_edits(base, head, edits=edits, config=cfg)
            decision = "Within upstream edit limits" if rows else "No files subject to upstream edit limits"
            if release is None:
                decision = f"Upstream review skipped — no {primary_name} baseline found"
    except (OSError, subprocess.CalledProcessError):
        decision = f"Upstream review unavailable — check the {cfg.policy_check_name} log"

    over = sorted(
        (row for row in rows if row.over_budget()),
        key=lambda r: (-r.edit.replaced, -r.edit.decisions, -r.edit.hunks, r.path),
    )
    if over:
        decision = (
            f"Implementation review required — {len(over)} of {len(rows)} checked files over budget"
            if len(rows) > 1
            else "Implementation review required — 1 file over budget"
        )
    matches = target_policy_matches(base, config=cfg)
    if not matches:
        decision = "Advisory only — target branch uses a different upstream check"
    lines = [f"## {decision}", ""]
    if not matches:
        lines += [
            f"These measurements use the publisher's policy. Run `tooling/ci/check_upstream_hotspots.py` on the target "
            f"branch (or check **{cfg.policy_check_name}**) for the actual limits, rerun instructions and accepted PR description format.",
            "",
        ]
    if over:
        lines += [
            busy.REVIEW_INSTRUCTION,
            "",
            f"| File | Edits / limit | Replaced lines / limit | Edits vs {primary_name} before → after | Investigate |",
            "| --- | ---: | ---: | ---: | --- |",
        ]
        used = set()
        for row in over:
            pair = divergence.get(row.path)
            delta = f"{pair[0].hunks} → {pair[1].hunks}" if pair else "—"
            tasks = list(row.investigations(existing=bool(pair and pair[0].hunks)))
            used.update(tasks)
            path = inline_code(row.path).replace("|", r"\|")
            hunks = f"{row.edit.hunks} / {row.limit}"
            replaced = f"{row.edit.replaced} / {cfg.hotspot.max_replaced}"
            if row.edit.hunks > row.limit:
                hunks = f"**{hunks}**"
            if row.edit.replaced > cfg.hotspot.max_replaced:
                replaced = f"**{replaced}**"
            lines.append(f"| {path} | {hunks} | {replaced} | {delta} | {', '.join(tasks)} |")
        lines += ["", "### Investigate", ""]
        lines += [f"- **{task}** — {prompt}" for task, prompt in tasks_text.items() if task in used]
        if matches:
            lines += [
                "",
                "### Verify the revision",
                "",
                "Run the affected tests, commit the revision, then compare the new edit counts with the table.",
                "",
                "```sh",
                f"python3 tooling/ci/check_upstream_hotspots.py --base {base} --head HEAD",
                "```",
                "",
                f"The local check reads comparisons from `{cfg.reasons_env}` if set.",
                "",
            ]

    lines += ["<details><summary>Measurements, history and method</summary>", "", *reference, ""]
    if release:
        if release.startswith("fork-base@"):
            lines += [
                f"Files changed in {cfg.hotspot.min_commits}+ {primary_name} commits in the {cfg.hotspot.days} days "
                f"before {inline_code(release)} allow {cfg.hotspot.max_busy_hunks} edits. "
                f"Other upstream source files allow {cfg.hotspot.max_other_hunks}. Both allow {cfg.hotspot.max_replaced} replaced lines.",
                "",
            ]
        else:
            lines += [
                f"Files that conflicted in {inline_code(release)} or changed in {cfg.hotspot.min_commits}+ {primary_name} "
                f"commits in the preceding {cfg.hotspot.days} days allow {cfg.hotspot.max_busy_hunks} edits. "
                f"Other upstream source files allow {cfg.hotspot.max_other_hunks}. Both allow {cfg.hotspot.max_replaced} replaced lines.",
                "",
            ]
    lines += [
        "Each edit is a zero-context Git hunk. Replacements pair removed and added lines within it. "
        "Decision lines flag possible source branches and loops. Only PR edits count toward limits.",
        "",
    ]
    if divergence:
        lines += [
            f"**Cumulative difference from {primary_name}** across touched {primary_name} files "
            f"(merge base → head): {divergence_summary(divergence.values())}.",
            "",
        ]
    details = {row.path: row for row in rows}
    changes = {**edits, **{row.path: row.edit for row in rows}}
    for path in sorted(changes, key=lambda p: (-changes[p].replaced, -changes[p].decisions, -changes[p].hunks, p)):
        summary = details[path].summary() if path in details else changes[path].summary()
        lines.append(f"- {inline_code(path)} — {summary}")
        if path in divergence:
            lines.append(f"  - Against {primary_name}: {divergence_summary([divergence[path]])}")
    lines += ["", "</details>"]
    if over and matches:
        lines += [
            "",
            "### Only for files still over budget",
            "",
            "After evaluating the alternatives, add one block per remaining file to the PR description. "
            f"Use distinct answers of at least {busy.MIN_FIELD_CHARS} characters each.",
            "",
            "```",
            "Hotspot: path/to/file",
            *[f"{label}: <{prompt}>" for label, prompt in busy.COMPARISON.items()],
            "```",
        ]
    return lines


def inline_code(value, limit=240):
    """Render untrusted text as one bounded Markdown code span."""
    text = "".join(" " if ord(char) < 32 or ord(char) == 127 else char for char in display_text(value))
    if len(text) > limit:
        text = text[:limit - 1] + "…"
    delimiter = "`" * (max((len(match.group(0)) for match in re.finditer(r"`+", text)), default=0) + 1)
    padding = " " if text.startswith(("`", " ")) or text.endswith(("`", " ")) else ""
    return f"{delimiter}{padding}{text}{padding}{delimiter}"


def bounded_comment(body, config=None):
    """Keep a comment below GitHub's body limit, including its sticky marker."""
    cfg = get_config(config)
    marker = f"{cfg.comment_marker}\n"
    suffix = "\n_Report shortened to fit the GitHub comment size limit._\n"
    if body.startswith(marker):
        body = body[len(marker):]
    if len((marker + body).encode("utf-8")) <= MAX_COMMENT_BYTES:
        return marker + body
    start, details, rest = body.partition("\n<details><summary>Measurements, history and method</summary>\n")
    if details:
        measurements, end, template = rest.partition("\n</details>")
        revision = measurements.strip().split("\n", 1)[0]
        notice = f"See the Actions summary for the full report when available, or {cfg.policy_check_name} for checked files."
        body = start + details + "\n" + revision + "\n\n" + notice + "\n" + end + template
        if len((marker + body).encode("utf-8")) <= MAX_COMMENT_BYTES:
            return marker + body
        table, heading, tail = body.partition("\n### Investigate\n")
        if heading:
            body = table
            suffix = "\n\n" + notice + "\n" + heading + tail
    available = MAX_COMMENT_BYTES - len((marker + suffix).encode("utf-8"))
    kept, size = [], 0
    for line in body.splitlines(keepends=True):
        encoded_size = len(line.encode("utf-8"))
        if size + encoded_size > available:
            break
        kept.append(line)
        size += encoded_size
    return marker + "".join(kept).rstrip() + suffix


class GitHubApiRedirectHandler(HTTPRedirectHandler):
    """Allow API redirects only while they remain on the GitHub API origin."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        parsed = urlsplit(newurl)
        if (
            parsed.scheme.lower() != "https"
            or parsed.hostname is None
            or parsed.hostname.lower() != "api.github.com"
            or parsed.port is not None
            or parsed.username is not None
            or parsed.password is not None
        ):
            return None
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def urlopen(req, timeout=20):
    """Open a GitHub API URL without following redirects off the API origin."""
    return build_opener(GitHubApiRedirectHandler()).open(req, timeout=timeout)


def validate_workflow_run(event, meta, repository, token, config=None):
    """Resolve a workflow_run to exactly one live PR using trusted event fields."""
    cfg = get_config(config)
    if not isinstance(event, dict) or not isinstance(meta, dict):
        return None
    run = event.get("workflow_run", event)
    if not isinstance(run, dict):
        return None
    head_repo = (run.get("head_repository") or {}).get("full_name")
    head_branch, run_head = run.get("head_branch"), run.get("head_sha")
    if (
        run.get("event") != "pull_request"
        or not isinstance(head_repo, str)
        or not re.fullmatch(r"[A-Za-z0-9-]+/[A-Za-z0-9_.-]+", head_repo)
        or not isinstance(head_branch, str)
        or not head_branch
        or not isinstance(run_head, str)
        or not re.fullmatch(r"[0-9a-f]{40,64}", run_head)
        or not re.fullmatch(r"[A-Za-z0-9-]+/[A-Za-z0-9_.-]+", repository)
    ):
        return None
    for key in ("base_sha", "head_sha", "merge_sha"):
        if not isinstance(meta.get(key), str) or not re.fullmatch(r"[0-9a-f]{40,64}", meta[key]):
            return None
    run_id = meta.get("run_id")
    event_run_id = run.get("id")
    if (
        type(run_id) is not int
        or run_id < 1
        or type(event_run_id) is not int
        or run_id != event_run_id
        or meta.get("run_head_sha") != run_head
        or meta.get("head_sha") != run_head
    ):
        return None
    owner = head_repo.split("/", 1)[0]
    query = urlencode({"state": "open", "per_page": 100, "head": f"{owner}:{head_branch}"})
    url = f"https://api.github.com/repos/{repository}/pulls?{query}"
    headers = {
        "Authorization": f"Bearer {token}",
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": cfg.user_agent,
    }
    with urlopen(Request(url, headers=headers), timeout=20) as response:
        prs = json.load(response)
    matches = [
        pr for pr in prs
        if pr.get("head", {}).get("sha") == run_head
        and (pr.get("head", {}).get("repo") or {}).get("full_name") == head_repo
        and (pr.get("base", {}).get("repo") or {}).get("full_name") == repository
    ]
    if len(matches) != 1:
        return None
    pr = matches[0]
    number = pr.get("number")
    pr_number = meta.get("pr_number")
    if (
        type(number) is not int
        or number < 1
        or type(pr_number) is not int
        or pr_number < 1
        or pr_number != number
    ):
        return None
    if pr.get("base", {}).get("sha") != meta["base_sha"]:
        return None
    history = ["--unshallow"] if git("rev-parse", "--is-shallow-repository").strip() == b"true" else []
    subprocess.run(
        [
            "git", "-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false",
            "fetch", "--no-tags", "--no-recurse-submodules", *history,
            "origin", f"refs/pull/{number}/merge",
        ],
        cwd=REPO,
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    merge_sha = subprocess.check_output(["git", "rev-parse", "FETCH_HEAD"], cwd=REPO, text=True).strip()
    merge_parents = subprocess.check_output(["git", "show", "-s", "--format=%P", merge_sha], cwd=REPO, text=True).split()
    if merge_sha != meta["merge_sha"] or merge_parents != [meta["base_sha"], meta["head_sha"]]:
        return None
    pr_url = f"https://api.github.com/repos/{repository}/pulls/{number}"
    with urlopen(Request(pr_url, headers=headers), timeout=20) as response:
        live_pr = json.load(response)
    if (
        live_pr.get("state") != "open"
        or live_pr.get("number") != number
        or (live_pr.get("head", {}).get("repo") or {}).get("full_name") != head_repo
        or (live_pr.get("base", {}).get("repo") or {}).get("full_name") != repository
        or live_pr.get("base", {}).get("sha") != meta["base_sha"]
        or live_pr.get("head", {}).get("sha") != meta["head_sha"]
    ):
        return None
    return {"pr_number": number, "base_sha": meta["base_sha"], "head_sha": meta["head_sha"]}


def live_pr_revisions_match(repository, number, base, head, token, config=None):
    """Check that a PR still has the revisions used to generate its report."""
    cfg = get_config(config)
    url = f"https://api.github.com/repos/{repository}/pulls/{number}"
    headers = {
        "Authorization": f"Bearer {token}",
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": cfg.user_agent,
    }
    with urlopen(Request(url, headers=headers), timeout=20) as response:
        pr = json.load(response)
    return pr.get("base", {}).get("sha") == base and pr.get("head", {}).get("sha") == head


def sticky_comment(body, expected_base, expected_head, config=None):
    cfg = get_config(config)
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    repo = os.environ.get("GITHUB_REPOSITORY")
    number = os.environ.get("PR_NUMBER") or os.environ.get("GITHUB_PR_NUMBER")
    if not (token and repo and number):
        raise ValueError("posting requires GITHUB_TOKEN, GITHUB_REPOSITORY and PR_NUMBER")
    if not re.fullmatch(r"[A-Za-z0-9-]+/[A-Za-z0-9_.-]+", repo):
        raise ValueError("GITHUB_REPOSITORY must be an owner/repository name")
    if not re.fullmatch(r"[1-9][0-9]*", number):
        raise ValueError("PR_NUMBER must be a positive decimal number")
    content = bounded_comment(body, config=cfg)
    api = f"https://api.github.com/repos/{repo}"
    base = f"{api}/issues/{number}/comments"
    headers = {
        "Authorization": f"Bearer {token}",
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": cfg.user_agent,
    }
    pr_url = f"{api}/pulls/{number}"

    def revisions_match():
        with urlopen(Request(pr_url, headers=headers), timeout=20) as response:
            current = json.load(response)
        return (
            (not expected_head or current.get("head", {}).get("sha") == expected_head)
            and (not expected_base or current.get("base", {}).get("sha") == expected_base)
        )

    if not revisions_match():
        print("Comment skipped: the pull request head or base moved after this report was generated.", file=sys.stderr)
        return None
    comments, page = [], base + "?per_page=100"
    while page:
        parsed = urlsplit(page)
        if parsed.scheme != "https" or parsed.netloc != "api.github.com":
            raise ValueError("GitHub comment pagination URL left api.github.com")
        req = Request(page, headers=headers)
        with urlopen(req, timeout=20) as response:
            comments.extend(json.load(response))
            link = response.headers.get("Link", "")
        next_link = re.search(r'<([^>]+)>;\s*rel="next"', link)
        page = next_link.group(1) if next_link else ""
    existing = next(
        (
            c for c in comments
            if cfg.comment_marker in (c.get("body") or "")
            and (c.get("user") or {}).get("type") == "Bot"
            and (c.get("user") or {}).get("login") == "github-actions[bot]"
        ),
        None,
    )
    url = f"https://api.github.com/repos/{repo}/issues/comments/{existing['id']}" if existing else base
    if not revisions_match():
        print("Comment skipped: the pull request head or base moved before the comment write.", file=sys.stderr)
        return None
    req = Request(
        url,
        data=json.dumps({"body": content}).encode(),
        headers={**headers, "Content-Type": "application/json"},
        method="PATCH" if existing else "POST",
    )
    with urlopen(req, timeout=20) as response:
        return json.load(response)


def post_report(repository, number, base, head, report_b64, config=None):
    """Validate a bounded trusted report before posting it to its live PR."""
    cfg = get_config(config)
    actual_repository = os.environ.get("EXPECTED_REPOSITORY", os.environ.get("GITHUB_REPOSITORY", ""))
    actual_number = os.environ.get("EXPECTED_PR_NUMBER", os.environ.get("PR_NUMBER", ""))
    actual_base = os.environ.get("EXPECTED_BASE_SHA", base)
    actual_head = os.environ.get("EXPECTED_HEAD_SHA", head)
    if (
        not re.fullmatch(r"[A-Za-z0-9-]+/[A-Za-z0-9_.-]+", repository)
        or repository != actual_repository
        or not re.fullmatch(r"[1-9][0-9]*", number)
        or number != actual_number
    ):
        raise ValueError("report repository, pull request number, or head SHA is invalid")
    if (
        not re.fullmatch(r"[0-9a-f]{40,64}", base)
        or base != actual_base
        or not re.fullmatch(r"[0-9a-f]{40,64}", head)
        or head != actual_head
    ):
        raise ValueError("report base or head SHA is invalid")
    if not isinstance(report_b64, str) or len(report_b64) > (MAX_COMMENT_BYTES * 4 // 3 + 8):
        raise ValueError("encoded report exceeds the comment size limit")
    try:
        raw = base64.b64decode(report_b64, validate=True)
        report = raw.decode("utf-8")
    except (ValueError, UnicodeDecodeError) as exc:
        raise ValueError("report is not valid base64-encoded UTF-8") from exc
    if len(raw) > MAX_COMMENT_BYTES or not report.startswith(f"{cfg.comment_marker}\n"):
        raise ValueError("report is oversized or missing its marker")
    if f"Base: `{base}`" not in report or f"Head: `{head}`" not in report:
        raise ValueError("report base or head SHA does not match the validated pull request")
    os.environ["GITHUB_REPOSITORY"] = repository
    os.environ["PR_NUMBER"] = number
    return sticky_comment(report, base, head, config=cfg)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("dossiers", help="write bounded upstream provenance dossiers")
    p.add_argument("--head", default="HEAD")
    p.add_argument("--since")
    p.add_argument("--max-kb", type=int, default=150)
    p.add_argument("--out", type=Path, required=True)
    p = sub.add_parser("entanglement", help="summarize fork integration entanglement")
    p.add_argument("--base", help="base revision (defaults to the latest discovered upstream baseline)")
    p.add_argument("--head", default="HEAD")
    p.add_argument("--markdown", action="store_true")
    p.add_argument("--json", action="store_true")
    p = sub.add_parser("pr-report", help="write a PR report and optionally post a sticky comment")
    p.add_argument("--base", required=True)
    p.add_argument("--head", required=True)
    p.add_argument("--post-comment", action="store_true")
    p.add_argument("--markdown", action="store_true")
    p.add_argument("--json", action="store_true")
    p.add_argument(
        "--waiting-upstream",
        action="append",
        default=[],
        metavar="LINEAGE=REF@SHA",
        help="Optional waiting upstream commit for live conflict replay (also $FORK_GRADER_WAITING_UPSTREAM)",
    )
    p = sub.add_parser("post-report", help="validate and post a bounded report from the trusted validation job")
    p.add_argument("--repository", required=True)
    p.add_argument("--pr", required=True)
    p.add_argument("--base", required=True)
    p.add_argument("--head", required=True)
    p = sub.add_parser("validate-run", help="validate a workflow_run artifact against its live pull request")
    p.add_argument("--event", type=Path, required=True)
    p.add_argument("--meta", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        cfg = get_config()
        if args.command == "post-report":
            post_report(args.repository, args.pr, args.base, args.head, os.environ.get("REPORT_B64", ""), config=cfg)
        elif args.command == "validate-run":
            with args.event.open(encoding="utf-8") as f:
                event = json.load(f)
            with args.meta.open(encoding="utf-8") as f:
                meta = json.load(f)
            result = validate_workflow_run(
                event, meta, os.environ.get("GITHUB_REPOSITORY", ""), os.environ.get("GITHUB_TOKEN", ""), config=cfg
            )
            if result is None:
                with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as f:
                    f.write("should_comment=false\n")
                print("Comment skipped: workflow run did not map to one current validated pull request.")
            else:
                import rebase_grade

                waiting = rebase_grade.parse_waiting_upstreams(
                    env_value=os.environ.get(rebase_grade.WAITING_UPSTREAM_ENV)
                )
                full_report = pr_markdown(
                    entanglement(result["base_sha"], result["head_sha"], history_ref=result["base_sha"], config=cfg),
                    config=cfg,
                    waiting_upstreams=waiting,
                )
                report = bounded_comment(full_report, config=cfg)
                raw_report = report.encode("utf-8")
                if len(raw_report) > MAX_COMMENT_BYTES or not report.startswith(f"{cfg.comment_marker}\n"):
                    raise ValueError("generated report is oversized or missing its marker")
                repository = os.environ.get("GITHUB_REPOSITORY", "")
                if not live_pr_revisions_match(
                    repository,
                    result["pr_number"],
                    result["base_sha"],
                    result["head_sha"],
                    os.environ.get("GITHUB_TOKEN", ""),
                    config=cfg,
                ):
                    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as f:
                        f.write("should_comment=false\n")
                    print("Comment skipped: the pull request head or base moved while the report was generated.")
                    return 0
                with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as f:
                    f.write("should_comment=true\n")
                    f.write(f"repository={repository}\n")
                    for key, value in result.items():
                        f.write(f"{key}={value}\n")
                    f.write(f"report_b64={base64.b64encode(raw_report).decode('ascii')}\n")
                summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
                if summary_path:
                    with open(summary_path, "a", encoding="utf-8") as summary:
                        summary.write(full_report)
        elif args.command == "dossiers":
            if args.max_kb < 1:
                raise ValueError("--max-kb must be positive")
            report = dossiers(args.head, args.out, args.since, args.max_kb, config=cfg)
            print(json.dumps({
                "head": report["head"],
                "out": str(args.out),
                "domains": len(report["domains"]),
                "leads": report["security_leads"],
            }, ensure_ascii=True))
        elif args.command == "entanglement":
            report = entanglement(args.base, args.head, config=cfg)
            print(markdown(report) if args.markdown else json.dumps(json_safe(report), indent=2, ensure_ascii=True))
        else:
            import rebase_grade

            waiting = rebase_grade.parse_waiting_upstreams(
                args.waiting_upstream,
                os.environ.get(rebase_grade.WAITING_UPSTREAM_ENV),
            )
            report = entanglement(args.base, args.head, history_ref=args.base, config=cfg)
            body = pr_markdown(report, config=cfg, waiting_upstreams=waiting)
            summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
            if summary_path:
                with open(summary_path, "a", encoding="utf-8") as f:
                    f.write(body)
            if args.post_comment:
                try:
                    posted = sticky_comment(body, report["base"], report["head"], config=cfg)
                    if posted is None:
                        print("Comment skipped because the pull request revision changed.", file=sys.stderr)
                except HTTPError as exc:
                    if exc.code != 403:
                        raise
                    print(f"Comment unavailable; full report is in GITHUB_STEP_SUMMARY: {exc}", file=sys.stderr)
            print(
                json.dumps(json_safe(report), indent=2, ensure_ascii=True) if args.json else body,
                end="" if args.json or body.endswith("\n") else "\n",
            )
        return 0
    except (subprocess.CalledProcessError, OSError, ValueError) as exc:
        print(f"fork_footprint: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
