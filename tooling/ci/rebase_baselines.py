# Copyright 2026 Collie contributors
# SPDX-License-Identifier: AGPL-3.0-only
"""Reviewed historical upstream release pins and fork bases; no network access.

Pins and verified fork bases come from ``fork_grader.toml``. Reachability proves
an ancestor, not an exact imported source snapshot. A commit listed in
``fork_bases`` is treated as an exact pre-merge baseline (``source="fork_base"``);
any other pin is treated as an unverified reachable snapshot
(``source="reachable_release"``). Once recorded ``Upstream:`` merge commits
exist, recorded merge parents take precedence and pins are not consulted.
"""
from __future__ import annotations

import subprocess

import fork_grader_config as fg_config


def is_ancestor(fp, left: str, right: str) -> bool:
    try:
        fp.git("merge-base", "--is-ancestor", left, right)
        return True
    except subprocess.CalledProcessError as e:
        if e.returncode == 1:
            return False
        # A reviewed pin may legitimately not exist in another repository.
        # Distinguish missing objects from an ordinary non-ancestor.
        try:
            fp.git("cat-file", "-e", left + "^{commit}")
        except subprocess.CalledProcessError:
            return False
        raise


def recover(fp, origin: str, kind: str, pins=None, *, fork_bases=None, repository=None, config=None):
    """Select the uniquely maximal reachable release; incomparable pins are ambiguous."""
    if pins is None or fork_bases is None or repository is None:
        cfg = config if config is not None else fg_config.load_config()
        upstream = cfg.upstreams.get(kind)
        if pins is None:
            pin_entries = tuple((p.ref, p.commit) for p in upstream.pins) if upstream else ()
            if upstream:
                # Include fork bases that are not explicitly duplicated in pins.
                known_oids = {oid for _, oid in pin_entries}
                pin_entries += tuple(
                    (f"fork-base@{oid[:12]}", oid)
                    for oid in sorted(upstream.fork_bases)
                    if oid not in known_oids
                )
        else:
            pin_entries = tuple(pins.get(kind, ()))
        if fork_bases is None:
            base_oids = upstream.fork_bases if upstream else frozenset()
        else:
            base_oids = frozenset(fork_bases.get(kind, ())) if isinstance(fork_bases, dict) else frozenset(fork_bases)
        repo_name = repository if repository is not None else (upstream.repository if upstream else "")
    else:
        pin_entries = tuple(pins.get(kind, ()))
        base_oids = frozenset(fork_bases.get(kind, ())) if isinstance(fork_bases, dict) else frozenset(fork_bases)
        repo_name = repository

    candidates = [(tag, oid) for tag, oid in pin_entries if is_ancestor(fp, oid, origin)]
    maxima = [
        (tag, oid)
        for tag, oid in candidates
        if not any(other != oid and is_ancestor(fp, oid, other) for _, other in candidates)
    ]
    if not maxima or len({oid for _, oid in maxima}) != 1:
        return None
    tag, oid = maxima[-1]
    source = "fork_base" if oid.lower() in {b.lower() for b in base_oids} else "reachable_release"
    return {
        "kind": kind,
        "repository": repo_name,
        "ref": tag,
        "upstream_parent": oid,
        "source": source,
    }
