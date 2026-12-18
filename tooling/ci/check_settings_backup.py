#!/usr/bin/env python3
"""Verify tooling/settings-backup.toml schema, layer parity, and codebase key coverage."""

from __future__ import annotations

import argparse
from pathlib import Path
import re
import sys
import tomllib

REPO_ROOT = Path(__file__).resolve().parents[2]
MANIFEST_PATH = REPO_ROOT / "tooling/settings-backup.toml"
LAYERS_PATH = REPO_ROOT / "tooling/layers.toml"

VALID_STORAGE = {
    "signal_store",
    "shared_prefs",
    "device_protected_prefs",
    "plaintext_store",
    "database",
    "no_backup_files",
}

VALID_OWNERS = {"account", "installation"}

VALID_CATEGORIES = {
    "appearance",
    "chats_and_ui",
    "text_filters",
    "smart_chat_tabs",
    "group_hubs",
    "group_admission",
    "privacy",
    "voice_notes",
    "backup_schedule",
    "lock_and_hardening",
    "call_safety",
    "network_and_push",
    "retention_and_storage",
    "device_and_app",
    "per_chat_overrides",
}

VALID_KEYING = {
    "global",
    "recipient_stable",
    "group_id",
    "chat_folder_uuid",
}

VALID_RUNTIME_EFFECTS = {
    "none",
    "theme",
    "chat_colors",
    "folder_tabs",
    "group_hubs",
    "group_admission",
    "lock_controller",
    "usb_lock_receiver",
    "call_permissions",
    "proxy",
    "backup_schedule",
    "logging",
    "app_updates",
}

# Source directories scanned for Collie-owned preference keys and SharedPreferences files.
KEY_SCAN_ROOTS = (
    "app/src/main/java",
    "lib/storage/src/main/java",
)

# startsWith("collie.x.") reads keys defined elsewhere, so it is not a key definition.
COLLIE_KEY_LITERAL_RE = re.compile(r'(?<!startsWith\()"(collie\.[a-z0-9_.-]+)"')
COLLIE_PREFS_NAME_RE = re.compile(
    r'getSharedPreferences\(\s*"((?:collie_[a-z0-9_]+|inline_translation))"'
)
PREFS_CONST_RE = re.compile(
    r'const\s+val\s+PREFERENCES\s*=\s*"((?:collie_[a-z0-9_]+|inline_translation))"'
)
# getSharedPreferences(SOME_CONST, ...) where SOME_CONST is declared in the same file,
# e.g. `private const val PREFS = "collie_locked_push"`.
PREFS_NAME_IDENT_RE = re.compile(r'getSharedPreferences\(\s*([A-Za-z_][A-Za-z0-9_]*)\s*[,)]')
COLLIE_STRING_CONST_RE = re.compile(
    r'(?:const\s+val|static\s+final\s+String)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*"((?:collie_[a-z0-9_]+|inline_translation))"'
)


def load_toml(path: Path) -> dict:
    with path.open("rb") as handle:
        return tomllib.load(handle)


def match_pattern(key: str, pattern: str) -> bool:
    if pattern.endswith("*"):
        return key.startswith(pattern[:-1])
    return key == pattern


def validate_manifest(manifest: dict, layers: dict) -> tuple[list[str], list[str]]:
    errors: list[str] = []
    patterns: list[str] = []

    known_layers = set(layers.get("layers", {}).keys())
    settings = manifest.get("settings")
    if not isinstance(settings, dict) or not settings:
        return ["tooling/settings-backup.toml must define a non-empty [settings] table."], []

    for setting_id, entry in settings.items():
        if not isinstance(entry, dict):
            errors.append(f"settings.{setting_id}: entry must be a TOML table")
            continue

        layer = entry.get("layer")
        if not isinstance(layer, str) or layer not in known_layers:
            errors.append(f"settings.{setting_id}: unknown or missing layer {layer!r} (not in tooling/layers.toml)")

        storage = entry.get("storage")
        if storage not in VALID_STORAGE:
            errors.append(f"settings.{setting_id}: invalid storage {storage!r} (expected one of {sorted(VALID_STORAGE)})")

        owner = entry.get("owner")
        if owner not in VALID_OWNERS:
            errors.append(f"settings.{setting_id}: invalid or missing owner {owner!r} (expected one of {sorted(VALID_OWNERS)})")

        v2_backup = entry.get("v2_backup")
        device_export = entry.get("device_export")
        if not isinstance(v2_backup, bool):
            errors.append(f"settings.{setting_id}: v2_backup must be a boolean")
        if not isinstance(device_export, bool):
            errors.append(f"settings.{setting_id}: device_export must be a boolean")

        if isinstance(v2_backup, bool) and isinstance(device_export, bool):
            if v2_backup and not device_export:
                errors.append(
                    f"settings.{setting_id}: v2_backup = true requires device_export = true "
                    "(portable settings are selectable in standalone export with an 'already in V2' note)"
                )
            if not v2_backup or not device_export:
                reason = entry.get("reason")
                if not isinstance(reason, str) or not reason.strip():
                    errors.append(
                        f"settings.{setting_id}: reason is required whenever v2_backup = false or device_export = false"
                    )
            if v2_backup or device_export:
                category = entry.get("category")
                if category not in VALID_CATEGORIES:
                    errors.append(
                        f"settings.{setting_id}: invalid or missing category {category!r}"
                    )
                keying = entry.get("keying")
                if keying not in VALID_KEYING:
                    errors.append(
                        f"settings.{setting_id}: invalid or missing keying {keying!r}"
                    )
                runtime_effect = entry.get("runtime_effect")
                if runtime_effect not in VALID_RUNTIME_EFFECTS:
                    errors.append(
                        f"settings.{setting_id}: invalid or missing runtime_effect {runtime_effect!r}"
                    )

        match_keys = entry.get("match_keys")
        # The table key is the exported name, so it is covered even when the stored keys differ.
        patterns.append(setting_id)
        if match_keys is None:
            continue
        if isinstance(match_keys, list) and match_keys and all(isinstance(k, str) and k for k in match_keys):
            patterns.extend(match_keys)
        else:
            errors.append(f"settings.{setting_id}: match_keys must be a non-empty list of strings")

    return errors, patterns


def discover_codebase_keys(repo_root: Path) -> list[tuple[str, str]]:
    """Return sorted (key, relative_path) pairs for Collie preference keys & prefs files."""
    found: dict[str, str] = {}
    for rel_root in KEY_SCAN_ROOTS:
        root = repo_root / rel_root
        if not root.is_dir():
            continue
        for source_file in sorted(root.rglob("*")):
            if source_file.suffix not in {".kt", ".java"} or not source_file.is_file():
                continue
            try:
                text = source_file.read_text(encoding="utf-8")
            except OSError:
                continue
            rel_path = source_file.relative_to(repo_root).as_posix()
            for pattern in (COLLIE_KEY_LITERAL_RE, COLLIE_PREFS_NAME_RE, PREFS_CONST_RE):
                for match in pattern.finditer(text):
                    key = match.group(1)
                    if key.endswith("."):
                        # Prefix constant like "collie.local_call_permissions." -> check prefix wildcard
                        found.setdefault(key + "*", rel_path)
                    else:
                        found.setdefault(key, rel_path)
            prefs_idents = set(PREFS_NAME_IDENT_RE.findall(text))
            if prefs_idents:
                for ident, value in COLLIE_STRING_CONST_RE.findall(text):
                    if ident in prefs_idents:
                        found.setdefault(value, rel_path)
    return sorted(found.items())


def check_codebase_coverage(repo_root: Path, patterns: list[str]) -> list[str]:
    errors: list[str] = []
    for key, rel_path in discover_codebase_keys(repo_root):
        if key.endswith("*"):
            probe = key[:-1] + "example"
            covered = any(match_pattern(probe, pat) or pat == key for pat in patterns)
        else:
            covered = any(match_pattern(key, pat) for pat in patterns)
        if not covered:
            errors.append(
                f"Unregistered Collie setting key {key!r} in {rel_path}: "
                "add it to tooling/settings-backup.toml with its layer, storage, owner, v2_backup, and device_export classification."
            )
    return errors


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=REPO_ROOT)
    parser.add_argument("--manifest", type=Path, default=None)
    parser.add_argument("--layers", type=Path, default=None)
    args = parser.parse_args(argv)

    repo_root = args.repo_root.resolve()
    manifest_path = (args.manifest or (repo_root / "tooling/settings-backup.toml")).resolve()
    layers_path = (args.layers or (repo_root / "tooling/layers.toml")).resolve()

    try:
        manifest = load_toml(manifest_path)
        layers = load_toml(layers_path)
    except (OSError, tomllib.TOMLDecodeError) as error:
        print(f"Settings backup manifest error: {error}", file=sys.stderr)
        return 1

    errors, patterns = validate_manifest(manifest, layers)
    errors.extend(check_codebase_coverage(repo_root, patterns))

    if errors:
        for error in errors:
            print(f"ERROR: {error}", file=sys.stderr)
        return 1

    count = len(manifest.get("settings", {}))
    print(f"Settings backup manifest OK ({count} entries verified).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
