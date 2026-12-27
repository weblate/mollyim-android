#!/usr/bin/env python3
# Copyright 2026 Collie contributors
# SPDX-License-Identifier: AGPL-3.0-only
"""Verify vendored canonical fork-grader files against ``fork_grader.toml``.

Standalone, zero-dependency verifier intended to be vendored right alongside the
grader scripts in downstream ``tooling/ci/`` directories.
"""
from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path
import re
import sys
import tomllib


CONFIG_ENV = "FORK_GRADER_CONFIG"
CANONICAL_FILES = frozenset({
    "fork_grader_config.py",
    "check_upstream_hotspots.py",
    "rebase_baselines.py",
    "fork_footprint.py",
    "rebase_grade.py",
    "backtest_rebase_grade.py",
    "verify_vendored.py",
})
HEX_OID_RE = re.compile(r"\A[0-9a-f]{40,64}\Z")
SHA256_RE = re.compile(r"\A[0-9a-f]{64}\Z")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _valid_plain_filename(name: object) -> bool:
    return (
        isinstance(name, str)
        and bool(name)
        and "/" not in name
        and "\\" not in name
        and name not in (".", "..")
        and not any(ord(ch) < 0x20 or ord(ch) == 0x7f for ch in name)
    )


def verify(
    config_path: Path,
    *,
    target_dir: Path | None = None,
    canonical_dir: Path | None = None,
) -> list[str]:
    problems: list[str] = []
    if not config_path.is_file():
        return [f"config not found: {config_path}"]
    try:
        data = tomllib.loads(config_path.read_text(encoding="utf-8"))
    except (OSError, tomllib.TOMLDecodeError) as exc:
        return [f"failed to parse {config_path}: {exc}"]

    vendor = data.get("vendor")
    if not isinstance(vendor, dict):
        return [f"missing [vendor] table in {config_path}"]
    commit = vendor.get("commit")
    if not isinstance(commit, str) or not HEX_OID_RE.fullmatch(commit):
        problems.append(f"invalid vendor.commit in {config_path}: {commit!r}")
    files = vendor.get("files")
    if not isinstance(files, dict) or not files:
        problems.append(f"missing or empty [vendor.files] table in {config_path}")
        return problems

    for name in sorted(CANONICAL_FILES - set(files.keys())):
        problems.append(f"missing canonical file in [vendor.files]: {name}")

    base_dir = (target_dir if target_dir is not None else config_path.parent).resolve()
    canon_dir = canonical_dir.resolve() if canonical_dir is not None else None

    for name, expected in sorted(files.items()):
        if not _valid_plain_filename(name):
            problems.append(f"invalid filename in [vendor.files]: {name!r}")
            continue
        if not isinstance(expected, str) or not SHA256_RE.fullmatch(expected.lower()):
            problems.append(f"invalid sha256 for {name!r}: {expected!r}")
            continue
        expected_hex = expected.lower()
        file_path = base_dir / name
        if file_path.is_symlink():
            problems.append(f"{name}: refusing symlink in vendored directory")
            continue
        if not file_path.is_file():
            problems.append(f"{name}: missing vendored file at {file_path}")
            continue
        actual_hex = sha256_file(file_path)
        if actual_hex != expected_hex:
            problems.append(f"{name}: sha256 mismatch (recorded {expected_hex}, actual {actual_hex})")
        if canon_dir is not None:
            canon_path = canon_dir / name
            if canon_path.is_symlink() or not canon_path.is_file():
                problems.append(f"{name}: missing canonical file at {canon_path}")
                continue
            canon_hex = sha256_file(canon_path)
            if canon_hex != actual_hex:
                problems.append(f"{name}: differs from canonical {canon_path} (canonical {canon_hex}, actual {actual_hex})")
    return problems


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--config",
        type=Path,
        default=None,
        help=f"Path to fork_grader.toml (defaults to ${CONFIG_ENV} or sibling fork_grader.toml)",
    )
    parser.add_argument(
        "--dir",
        type=Path,
        default=None,
        help="Directory holding vendored scripts (defaults to the directory containing --config)",
    )
    parser.add_argument(
        "--canonical-dir",
        type=Path,
        default=None,
        help="Optional path to canonical tools/fork-grader/ directory to compare byte-for-byte",
    )
    args = parser.parse_args(argv)
    if args.config is not None:
        config_path = args.config.resolve()
    elif os.environ.get(CONFIG_ENV):
        config_path = Path(os.environ[CONFIG_ENV]).resolve()
    else:
        config_path = Path(__file__).resolve().with_name("fork_grader.toml")

    problems = verify(config_path, target_dir=args.dir, canonical_dir=args.canonical_dir)
    for problem in problems:
        print(f"ERROR: {problem}", file=sys.stderr)
    if problems:
        return 1
    print(f"OK: verified vendored fork-grader files against {config_path.name}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
