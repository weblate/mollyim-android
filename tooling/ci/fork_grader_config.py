#!/usr/bin/env python3
# Copyright 2026 Collie contributors
# SPDX-License-Identifier: AGPL-3.0-only
"""Load and validate ``fork_grader.toml`` for the canonical Collie fork grader.

This module uses only the Python 3.12+ standard library so vendored copies run
offline inside downstream repositories with zero external dependencies.
"""
from __future__ import annotations

from dataclasses import dataclass
import os
from pathlib import Path
import posixpath
import re
import tomllib
from typing import Any


CONFIG_ENV = "FORK_GRADER_CONFIG"
CANONICAL_VENDORED_FILES = frozenset({
    "fork_grader_config.py",
    "check_upstream_hotspots.py",
    "rebase_baselines.py",
    "fork_footprint.py",
    "rebase_grade.py",
    "backtest_rebase_grade.py",
    "verify_vendored.py",
})
DEFAULT_CONFIG_PATH = Path(__file__).resolve().with_name("fork_grader.toml")
HEX_OID_RE = re.compile(r"^[0-9a-f]{40,64}$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
REPO_RE = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
LINEAGE_KEY_RE = re.compile(r"^[a-z][a-z0-9_-]*$")
DEFAULT_DECISION_REGEX = r"\b(?:if|when|switch|for|while|catch|match)\s*[({]|\bcase\s|&&|\|\||\?\?|\?:"
DEFAULT_TEST_REGEX = r"(?:^|/)(?:test|tests|__tests__|androidTest|testFixtures)/|[._]test\.|\.stories\."
DEFAULT_SECURITY_REGEX = ""
NEVER_MATCH_RE = re.compile(r"(?!x)x")
NON_CODE_ADVICE = "keep fork text in one block; don't extract code."


class ConfigError(ValueError):
    """Raised when ``fork_grader.toml`` is missing or invalid."""


@dataclass(frozen=True)
class UpstreamPin:
    ref: str
    commit: str


@dataclass(frozen=True)
class UpstreamConfig:
    key: str
    repository: str
    display_name: str
    trailer_patterns: tuple[re.Pattern[str], ...]
    pins: tuple[UpstreamPin, ...]
    fork_bases: frozenset[str]


@dataclass(frozen=True)
class HotspotConfig:
    primary_lineage: str
    source_suffixes: tuple[str, ...]
    generated_path_re: re.Pattern[str]
    fork_owned_prefixes: tuple[str, ...]
    fork_owned_paths: frozenset[str]
    decision_re: re.Pattern[str]
    days: int
    min_commits: int
    max_busy_hunks: int
    max_other_hunks: int
    max_replaced: int


@dataclass(frozen=True)
class DomainHint:
    id: str
    title: str
    keywords: tuple[str, ...]


@dataclass(frozen=True)
class PathsConfig:
    runtime_suffixes: tuple[str, ...]
    runtime_exclude_prefixes: tuple[str, ...]
    localization_re: re.Pattern[str] | None
    test_re: re.Pattern[str]
    non_code_advice_prefixes: tuple[str, ...]
    non_code_advice_paths: frozenset[str]
    lockfile_paths: frozenset[str]
    lockfile_names: frozenset[str]
    domain_hints: tuple[DomainHint, ...]
    security_re: re.Pattern[str] | None
    manifest_filenames: tuple[str, ...]
    catalog_paths: tuple[str, ...]

    def is_lockfile(self, path: str) -> bool:
        if path in self.lockfile_paths:
            return True
        if not path or path.startswith("/") or path.endswith("/"):
            return False
        return posixpath.basename(path) in self.lockfile_names

    def is_non_code_advice(self, path: str) -> bool:
        return path in self.non_code_advice_paths or path.startswith(self.non_code_advice_prefixes)


@dataclass(frozen=True)
class VendorConfig:
    source_repo: str
    commit: str
    files: dict[str, str]


@dataclass(frozen=True)
class ForkGraderConfig:
    path: Path
    repo_label: str
    fork_owned_label: str
    provenance_prefix: str
    comment_marker: str
    user_agent: str
    policy_check_name: str
    reasons_env: str
    docs_ref: str
    localization_advice: str
    upstreams: dict[str, UpstreamConfig]
    hotspot: HotspotConfig
    paths: PathsConfig
    vendor: VendorConfig | None

    @property
    def lineage_keys(self) -> tuple[str, ...]:
        return tuple(self.upstreams.keys())

    @property
    def repo_to_lineage(self) -> dict[str, str]:
        return {u.repository: key for key, u in self.upstreams.items()}

    @property
    def lineage_names(self) -> dict[str, str]:
        return {key: u.display_name for key, u in self.upstreams.items()}

    @property
    def primary_upstream(self) -> UpstreamConfig:
        return self.upstreams[self.hotspot.primary_lineage]

    def is_fork_owned(self, path: str) -> bool:
        return path in self.hotspot.fork_owned_paths or path.startswith(self.hotspot.fork_owned_prefixes)

    def is_generated(self, path: str) -> bool:
        return bool(self.hotspot.generated_path_re.match(path)) or self.paths.is_lockfile(path)

    def is_localization(self, path: str) -> bool:
        return bool(self.paths.localization_re and self.paths.localization_re.search(path))

    def is_test_path(self, path: str) -> bool:
        return bool(self.paths.test_re.search(path))

    def is_runtime_path(self, path: str) -> bool:
        low = path.lower()
        if any(low.startswith(prefix) for prefix in self.paths.runtime_exclude_prefixes):
            return False
        if self.is_test_path(path):
            return False
        if not self.paths.runtime_suffixes:
            return False
        return low.endswith(self.paths.runtime_suffixes)

    def match_upstream_trailer(self, message: str, lineage: str | None = None) -> tuple[str, str, str] | None:
        """Return ``(lineage_key, repository, ref)`` for the first matching trailer."""
        targets = (self.upstreams[lineage],) if lineage else tuple(self.upstreams.values())
        for upstream in targets:
            for pattern in upstream.trailer_patterns:
                match = pattern.search(message)
                if match:
                    ref = match.group(1).strip()
                    if ref:
                        return upstream.key, upstream.repository, ref
        return None


def _require_str(table: dict[str, Any], key: str, *, context: str, allow_empty: bool = False) -> str:
    value = table.get(key)
    if not isinstance(value, str) or (not allow_empty and not value.strip()):
        raise ConfigError(f"{context}.{key} must be a {'string' if allow_empty else 'non-empty string'}")
    return value


def _optional_str(table: dict[str, Any], key: str, default: str, *, context: str) -> str:
    if key not in table:
        return default
    value = table[key]
    if not isinstance(value, str):
        raise ConfigError(f"{context}.{key} must be a string")
    return value


def _require_int(table: dict[str, Any], key: str, default: int, *, minimum: int, context: str) -> int:
    if key not in table:
        return default
    value = table[key]
    if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
        raise ConfigError(f"{context}.{key} must be an integer >= {minimum}")
    return value


def _str_tuple(table: dict[str, Any], key: str, default: tuple[str, ...] = (), *, context: str) -> tuple[str, ...]:
    if key not in table:
        return default
    value = table[key]
    if not isinstance(value, list) or not all(isinstance(item, str) for item in value):
        raise ConfigError(f"{context}.{key} must be a list of strings")
    return tuple(value)


def _compile_regex(pattern: str, *, context: str, flags: int = 0) -> re.Pattern[str]:
    try:
        return re.compile(pattern, flags)
    except re.error as exc:
        raise ConfigError(f"{context} is not a valid regex: {exc}") from exc


def _compile_trailer_pattern(entry: str, *, context: str) -> re.Pattern[str]:
    text = entry.strip()
    if not text:
        raise ConfigError(f"{context} trailer entries must be non-empty strings")
    if text.startswith("^") or "(" in text:
        compiled = _compile_regex(text, context=context, flags=re.M)
        if compiled.groups < 1:
            raise ConfigError(f"{context} regex trailer {entry!r} must capture the ref in group 1")
        return compiled
    return re.compile(rf"^{re.escape(text.rstrip())}[ \t]+(.+)$", re.M)


def _parse_upstreams(raw: Any) -> dict[str, UpstreamConfig]:
    if not isinstance(raw, dict) or not raw:
        raise ConfigError("upstreams must be a non-empty table mapping lineage keys to upstream definitions")
    upstreams: dict[str, UpstreamConfig] = {}
    seen_repos: set[str] = set()
    for key, spec in raw.items():
        if not LINEAGE_KEY_RE.match(key):
            raise ConfigError(f"upstreams.{key!r} is not a valid lineage key")
        if not isinstance(spec, dict):
            raise ConfigError(f"upstreams.{key} must be a table")
        ctx = f"upstreams.{key}"
        repository = _require_str(spec, "repository", context=ctx)
        if not REPO_RE.match(repository):
            raise ConfigError(f"{ctx}.repository must be 'owner/repo', got {repository!r}")
        if repository in seen_repos:
            raise ConfigError(f"duplicate upstream repository {repository!r} in {ctx}")
        seen_repos.add(repository)
        display_name = _optional_str(spec, "display_name", key.capitalize(), context=ctx).strip() or key.capitalize()
        raw_trailers = _str_tuple(spec, "trailers", (), context=ctx)
        if raw_trailers:
            trailer_patterns = tuple(_compile_trailer_pattern(t, context=f"{ctx}.trailers") for t in raw_trailers)
        else:
            trailer_patterns = (re.compile(rf"^Upstream: {re.escape(repository)}[ \t]+(.+)$", re.M),)

        raw_pins = spec.get("pins", [])
        if not isinstance(raw_pins, list):
            raise ConfigError(f"{ctx}.pins must be a list of tables with ref and commit")
        pins: list[UpstreamPin] = []
        for idx, item in enumerate(raw_pins):
            if not isinstance(item, dict):
                raise ConfigError(f"{ctx}.pins[{idx}] must be a table")
            ref = _require_str(item, "ref", context=f"{ctx}.pins[{idx}]")
            commit = _require_str(item, "commit", context=f"{ctx}.pins[{idx}]").lower()
            if not HEX_OID_RE.match(commit):
                raise ConfigError(f"{ctx}.pins[{idx}].commit must be a 40-64 hex commit SHA")
            pins.append(UpstreamPin(ref=ref, commit=commit))

        raw_bases = _str_tuple(spec, "fork_bases", (), context=ctx)
        fork_bases: set[str] = set()
        for oid in raw_bases:
            low = oid.lower()
            if not HEX_OID_RE.match(low):
                raise ConfigError(f"{ctx}.fork_bases entry {oid!r} must be a 40-64 hex commit SHA")
            fork_bases.add(low)

        upstreams[key] = UpstreamConfig(
            key=key,
            repository=repository,
            display_name=display_name,
            trailer_patterns=trailer_patterns,
            pins=tuple(pins),
            fork_bases=frozenset(fork_bases),
        )
    return upstreams


def _parse_domain_hints(raw: Any, *, fallback_title: str) -> tuple[DomainHint, ...]:
    hints: list[DomainHint] = []
    if raw is None:
        return (DomainHint(id="D6", title=fallback_title, keywords=("")),)
    if isinstance(raw, list):
        for idx, item in enumerate(raw):
            if not isinstance(item, dict):
                raise ConfigError(f"paths.domain_hints[{idx}] must be a table")
            ctx = f"paths.domain_hints[{idx}]"
            hints.append(
                DomainHint(
                    id=_require_str(item, "id", context=ctx),
                    title=_require_str(item, "title", context=ctx),
                    keywords=_str_tuple(item, "keywords", (), context=ctx),
                )
            )
    elif isinstance(raw, dict):
        for hid, item in raw.items():
            if not isinstance(item, dict):
                raise ConfigError(f"paths.domain_hints.{hid} must be a table")
            ctx = f"paths.domain_hints.{hid}"
            hints.append(
                DomainHint(
                    id=str(hid),
                    title=_require_str(item, "title", context=ctx),
                    keywords=_str_tuple(item, "keywords", (), context=ctx),
                )
            )
    else:
        raise ConfigError("paths.domain_hints must be a table or array of tables")
    if not hints:
        return (DomainHint(id="D6", title=fallback_title, keywords=("")),)
    return tuple(hints)


def _parse_vendor(raw: Any) -> VendorConfig | None:
    if raw is None:
        return None
    if not isinstance(raw, dict):
        raise ConfigError("vendor must be a table")
    source_repo = _optional_str(raw, "source_repo", "0cwa/collie-release-engineering", context="vendor")
    commit = _require_str(raw, "commit", context="vendor").lower()
    if not HEX_OID_RE.match(commit):
        raise ConfigError("vendor.commit must be a 40-64 hex commit SHA")
    raw_files = raw.get("files", {})
    if not isinstance(raw_files, dict):
        raise ConfigError("vendor.files must be a table mapping filenames to SHA-256 hex digests")
    files: dict[str, str] = {}
    for name, digest in raw_files.items():
        if (
            not isinstance(name, str)
            or not name
            or "/" in name
            or "\\" in name
            or name in (".", "..")
            or any(ord(ch) < 0x20 or ord(ch) == 0x7f for ch in name)
        ):
            raise ConfigError(f"vendor.files key {name!r} must be a plain filename")
        if not isinstance(digest, str) or not SHA256_RE.match(digest.lower()):
            raise ConfigError(f"vendor.files.{name!r} must be a 64-char lowercase SHA-256 hex digest")
        files[name] = digest.lower()
    missing = sorted(CANONICAL_VENDORED_FILES - set(files))
    if missing:
        raise ConfigError(f"vendor.files missing canonical files: {', '.join(missing)}")
    return VendorConfig(source_repo=source_repo, commit=commit, files=files)


def _slugify(value: str) -> str:
    slug = re.sub(r"[^a-z0-9]+", "-", value.lower()).strip("-")
    return slug or "fork"


def parse_config(data: dict[str, Any], *, path: Path) -> ForkGraderConfig:
    if not isinstance(data, dict):
        raise ConfigError("fork_grader.toml root must be a table")
    repo_label = _require_str(data, "repo_label", context="root")
    fork_owned_label = _optional_str(data, "fork_owned_label", f"{repo_label}-owned", context="root")
    provenance_prefix = _optional_str(
        data,
        "provenance_prefix",
        _slugify(fork_owned_label.removesuffix("-owned") if fork_owned_label.endswith("-owned") else repo_label),
        context="root",
    )
    comment_marker = _require_str(data, "comment_marker", context="root")
    user_agent = _require_str(data, "user_agent", context="root")
    policy_check_name = _optional_str(data, "policy_check_name", "Fork footprint (advisory)", context="root")
    reasons_env = _optional_str(data, "reasons_env", "COLLIE_PR_BODY", context="root")
    docs_ref = _optional_str(data, "docs_ref", "docs/SOFT-FORK-ARCHITECTURE.md", context="root")
    localization_advice = _optional_str(
        data,
        "localization_advice",
        f"keep {repo_label} strings in {fork_owned_label} resource files",
        context="root",
    )

    upstreams = _parse_upstreams(data.get("upstreams"))

    raw_hotspot = data.get("hotspot")
    if not isinstance(raw_hotspot, dict):
        raise ConfigError("hotspot must be a table")
    primary_lineage = _optional_str(raw_hotspot, "primary_lineage", next(iter(upstreams)), context="hotspot")
    if primary_lineage not in upstreams:
        raise ConfigError(
            f"hotspot.primary_lineage {primary_lineage!r} must match a key in upstreams ({', '.join(upstreams)})"
        )
    source_suffixes = tuple(s.lower() for s in _str_tuple(raw_hotspot, "source_suffixes", (), context="hotspot"))
    gen_pat = _optional_str(raw_hotspot, "generated_path_regex", "", context="hotspot")
    generated_path_re = _compile_regex(gen_pat, context="hotspot.generated_path_regex") if gen_pat else NEVER_MATCH_RE
    fork_owned_prefixes = _str_tuple(raw_hotspot, "fork_owned_prefixes", (), context="hotspot")
    fork_owned_paths = frozenset(_str_tuple(raw_hotspot, "fork_owned_paths", (), context="hotspot"))
    decision_pat = _optional_str(raw_hotspot, "decision_regex", DEFAULT_DECISION_REGEX, context="hotspot")
    decision_re = _compile_regex(decision_pat or DEFAULT_DECISION_REGEX, context="hotspot.decision_regex")
    hotspot = HotspotConfig(
        primary_lineage=primary_lineage,
        source_suffixes=source_suffixes,
        generated_path_re=generated_path_re,
        fork_owned_prefixes=fork_owned_prefixes,
        fork_owned_paths=fork_owned_paths,
        decision_re=decision_re,
        days=_require_int(raw_hotspot, "days", 180, minimum=1, context="hotspot"),
        min_commits=_require_int(raw_hotspot, "min_commits", 6, minimum=1, context="hotspot"),
        max_busy_hunks=_require_int(raw_hotspot, "max_busy_hunks", 3, minimum=1, context="hotspot"),
        max_other_hunks=_require_int(raw_hotspot, "max_other_hunks", 6, minimum=1, context="hotspot"),
        max_replaced=_require_int(raw_hotspot, "max_replaced", 9, minimum=1, context="hotspot"),
    )

    raw_paths = data.get("paths")
    if not isinstance(raw_paths, dict):
        raise ConfigError("paths must be a table")
    runtime_suffixes = tuple(s.lower() for s in _str_tuple(raw_paths, "runtime_suffixes", (), context="paths"))
    runtime_exclude_prefixes = tuple(
        p.lower() for p in _str_tuple(raw_paths, "runtime_exclude_prefixes", (), context="paths")
    )
    loc_pat = _optional_str(raw_paths, "localization_regex", "", context="paths")
    localization_re = _compile_regex(loc_pat, context="paths.localization_regex") if loc_pat else None
    test_pat = _optional_str(raw_paths, "test_regex", DEFAULT_TEST_REGEX, context="paths")
    test_re = _compile_regex(test_pat, context="paths.test_regex") if test_pat else NEVER_MATCH_RE
    non_code_advice_prefixes = _str_tuple(raw_paths, "non_code_advice_prefixes", (), context="paths")
    non_code_advice_paths = frozenset(_str_tuple(raw_paths, "non_code_advice_paths", (), context="paths"))
    lockfile_paths = frozenset(_str_tuple(raw_paths, "lockfile_paths", (), context="paths"))
    lockfile_names = frozenset(_str_tuple(raw_paths, "lockfile_names", (), context="paths"))
    sec_pat = _optional_str(raw_paths, "security_regex", DEFAULT_SECURITY_REGEX, context="paths")
    security_re = _compile_regex(sec_pat, context="paths.security_regex", flags=re.I) if sec_pat else None
    fallback_title = f"{' and '.join(u.display_name for u in upstreams.values())} merge seams and shared files"
    domain_hints = _parse_domain_hints(raw_paths.get("domain_hints"), fallback_title=fallback_title)
    manifest_filenames = _str_tuple(
        raw_paths,
        "manifest_filenames",
        ("package.json", "pnpm-lock.yaml", "Cargo.toml", "Cargo.lock", "AndroidManifest.xml",
         "build.gradle", "build.gradle.kts", "gradle.properties", "libs.versions.toml"),
        context="paths",
    )
    catalog_paths = _str_tuple(
        raw_paths,
        "catalog_paths",
        ("tooling/layers.toml", "tooling/features.toml"),
        context="paths",
    )
    paths = PathsConfig(
        runtime_suffixes=runtime_suffixes,
        runtime_exclude_prefixes=runtime_exclude_prefixes,
        localization_re=localization_re,
        test_re=test_re,
        non_code_advice_prefixes=non_code_advice_prefixes,
        non_code_advice_paths=non_code_advice_paths,
        lockfile_paths=lockfile_paths,
        lockfile_names=lockfile_names,
        domain_hints=domain_hints,
        security_re=security_re,
        manifest_filenames=manifest_filenames,
        catalog_paths=catalog_paths,
    )

    vendor = _parse_vendor(data.get("vendor"))
    return ForkGraderConfig(
        path=path,
        repo_label=repo_label,
        fork_owned_label=fork_owned_label,
        provenance_prefix=provenance_prefix,
        comment_marker=comment_marker,
        user_agent=user_agent,
        policy_check_name=policy_check_name,
        reasons_env=reasons_env,
        docs_ref=docs_ref,
        localization_advice=localization_advice,
        upstreams=upstreams,
        hotspot=hotspot,
        paths=paths,
        vendor=vendor,
    )


def resolve_config_path(config_path: Path | str | None = None) -> Path:
    if config_path is not None:
        return Path(config_path).resolve()
    env_override = os.environ.get(CONFIG_ENV)
    if env_override:
        return Path(env_override).resolve()
    return DEFAULT_CONFIG_PATH


def load_config(config_path: Path | str | None = None) -> ForkGraderConfig:
    """Load and validate ``fork_grader.toml`` from an explicit path, env var, or sibling file."""
    target = resolve_config_path(config_path)
    if not target.is_file():
        raise ConfigError(f"fork grader config not found: {target}")
    try:
        data = tomllib.loads(target.read_text(encoding="utf-8"))
    except (OSError, tomllib.TOMLDecodeError) as exc:
        raise ConfigError(f"failed to parse {target}: {exc}") from exc
    return parse_config(data, path=target)
