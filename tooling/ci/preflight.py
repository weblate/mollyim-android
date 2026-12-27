#!/usr/bin/env python3
"""Run fast local checks before pushing a feature branch."""

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess
import sys


def run_check(label, command):
    result = subprocess.run(command, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if result.stdout:
        print(result.stdout, end="" if result.stdout.endswith("\n") else "\n")
    passed = result.returncode == 0
    print(f"{'PASS' if passed else 'FAIL'}: {label}")
    return passed


PAIRING_CONTRACT_ROOT = Path(__file__).resolve().parents[2] / "app/src/test/resources/colliesocket-pairing-v1"
PAIRING_MANIFEST_SHA256 = "353fd3876887eef4e88421a1bfd71d634b3a37ddb212623e1674b11edc060089"
PAIRING_ARTIFACTS = {
    "README.md",
    "offer.schema.json",
    "request.schema.json",
    "response.schema.json",
    "fixtures/sealed-vectors.json",
}
V4_CONTRACT_ROOT = Path(__file__).resolve().parents[2] / "app/src/test/resources/colliesocket-encrypted-push-v4"
V4_MANIFEST_SHA256 = "5d493f3db2fcb0f54e07ab2ca88a57977883ed0ce532df1fafb6334c2223bd78"
BACKUP_OFFER_CONTRACT_ROOT = Path(__file__).resolve().parents[2] / "app/src/test/resources/colliesocket-backup-offer-v1"
BACKUP_OFFER_MANIFEST_SHA256 = "70cf3ab2bd2f6dc56e6a51a79d8272bb7b31afcc576062c1e20889c6fd1f5e81"


def _unique_json_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"duplicate manifest key: {key}")
        result[key] = value
    return result


def check_pairing_manifest():
    root = PAIRING_CONTRACT_ROOT.resolve()
    manifest_path = root / "copy-manifest.json"
    try:
        if manifest_path.is_symlink() or not manifest_path.is_file():
            raise ValueError("copy-manifest.json must be a regular file")
        raw = manifest_path.read_bytes()
        if hashlib.sha256(raw).hexdigest() != PAIRING_MANIFEST_SHA256:
            raise ValueError("copy-manifest.json does not match the pinned manifest")
        manifest = json.loads(raw, object_pairs_hook=_unique_json_object)
        if not isinstance(manifest, dict) or (
            manifest.get("manifest_version") != 1
            or manifest.get("contract_version") != "pairing/v1"
            or manifest.get("source_repository") != "0cwa/colliesocket"
            or manifest.get("source_revision") != "9e69698761aaa3a17d668790c9493fe7ce49a212"
        ):
            raise ValueError("unexpected pairing contract pin")
        entries = manifest.get("files")
        if not isinstance(entries, list):
            raise ValueError("manifest files must be a list")
        seen = set()
        for entry in entries:
            if not isinstance(entry, dict) or set(entry) != {"path", "sha256"}:
                raise ValueError("malformed manifest file entry")
            path, digest = entry["path"], entry["sha256"]
            if not isinstance(path, str) or "\\" in path:
                raise ValueError(f"unsafe manifest path: {path!r}")
            parts = Path(path).parts
            if Path(path).is_absolute() or ".." in parts or path in seen:
                raise ValueError(f"unsafe or duplicate manifest path: {path}")
            if path not in PAIRING_ARTIFACTS:
                raise ValueError(f"unexpected manifest path: {path}")
            if not isinstance(digest, str) or len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
                raise ValueError(f"invalid SHA-256 for {path}")
            candidate = root.joinpath(*parts)
            current = root
            for part in parts:
                current = current / part
                if current.is_symlink():
                    raise ValueError(f"manifest path traverses a symlink: {path}")
            resolved = candidate.resolve(strict=True)
            if not resolved.is_relative_to(root) or not resolved.is_file():
                raise ValueError(f"unsafe manifest path: {path}")
            if hashlib.sha256(resolved.read_bytes()).hexdigest() != digest:
                raise ValueError(f"hash mismatch: {path}")
            seen.add(path)
        if seen != PAIRING_ARTIFACTS:
            raise ValueError("manifest file list does not match the pinned artifact set")
    except (OSError, TypeError, ValueError, json.JSONDecodeError) as error:
        print(f"Pairing v1 manifest: {error}")
        print("FAIL: CollieSocket pairing v1 manifest")
        return False
    print("PASS: CollieSocket pairing v1 manifest")
    return True


def _check_copied_contract(label, contract_root, manifest_sha256, contract_version, source_revision):
    root = contract_root.resolve()
    manifest_path = root / "copy-manifest.json"
    try:
        if manifest_path.is_symlink() or not manifest_path.is_file():
            raise ValueError("copy-manifest.json must be a regular file")
        raw = manifest_path.read_bytes()
        if hashlib.sha256(raw).hexdigest() != manifest_sha256:
            raise ValueError("copy-manifest.json does not match the pinned manifest")
        manifest = json.loads(raw, object_pairs_hook=_unique_json_object)
        if not isinstance(manifest, dict) or (
            manifest.get("manifest_version") != 1
            or manifest.get("contract_version") != contract_version
            or manifest.get("source_repository") != "0cwa/colliesocket"
            or manifest.get("source_revision") != source_revision
        ):
            raise ValueError(f"unexpected {contract_version} contract pin")
        entries = manifest.get("files")
        if not isinstance(entries, list):
            raise ValueError("manifest files must be a list")
        seen = set()
        for entry in entries:
            if not isinstance(entry, dict) or set(entry) != {"path", "sha256"}:
                raise ValueError("malformed manifest file entry")
            path, digest = entry["path"], entry["sha256"]
            if not isinstance(path, str) or "\\" in path:
                raise ValueError(f"unsafe manifest path: {path!r}")
            parts = Path(path).parts
            if Path(path).is_absolute() or ".." in parts or path in seen:
                raise ValueError(f"unsafe or duplicate manifest path: {path}")
            if not isinstance(digest, str) or len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
                raise ValueError(f"invalid SHA-256 for {path}")
            candidate = root.joinpath(*parts)
            current = root
            for part in parts:
                current = current / part
                if current.is_symlink():
                    raise ValueError(f"manifest path traverses a symlink: {path}")
            resolved = candidate.resolve(strict=True)
            if not resolved.is_relative_to(root) or not resolved.is_file():
                raise ValueError(f"unsafe manifest path: {path}")
            if hashlib.sha256(resolved.read_bytes()).hexdigest() != digest:
                raise ValueError(f"hash mismatch: {path}")
            seen.add(path)
        actual = {p.relative_to(root).as_posix() for p in root.rglob("*") if p.is_file() and p.name != "copy-manifest.json"}
        if seen != actual:
            raise ValueError("manifest file list does not match the copied contract tree")
    except (OSError, TypeError, ValueError, json.JSONDecodeError) as error:
        print(f"{label} manifest: {error}")
        print(f"FAIL: CollieSocket {label} manifest")
        return False
    print(f"PASS: CollieSocket {label} manifest")
    return True


def check_v4_contract_manifest():
    return _check_copied_contract(
        "encrypted push v4", V4_CONTRACT_ROOT, V4_MANIFEST_SHA256, "encrypted-push/v4", "f8db2525d9ea25661efd4903037cc3f2ecdbe918",
    )


def check_backup_offer_manifest():
    return _check_copied_contract(
        "backup offer v1", BACKUP_OFFER_CONTRACT_ROOT, BACKUP_OFFER_MANIFEST_SHA256, "backup-offer/v1", "dc29be4ee6e872a8863a518b0b69e66231ab2c1b",
    )

CANONICAL_REMOTE = re.compile(
    r"(?:(?:https?|ssh|git)://(?:[^/@]+@)?github\.com/|git@github\.com:)"
    r"0cwa/collieim-android(?:\.git)?/?",
    re.IGNORECASE,
)

SIGNAL_DATABASE_MIGRATIONS_PATH = (
    "app/src/main/java/org/thoughtcrime/securesms/database/helpers/SignalDatabaseMigrations.kt"
)
DATABASE_VERSION_ALIGN_TRAILER = "allow-database-version-align"


def _load_layer_trailers_module():
    module_path = Path(__file__).resolve().parents[1] / "git-hooks/collie_check_layer_trailers.py"
    spec = importlib.util.spec_from_file_location("collie_check_layer_trailers", module_path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def report_soft_fork_advisories(base):
    """Print review hints; these do not participate in preflight's pass count."""
    result = subprocess.run(
        ["git", "diff", "--no-ext-diff", "--unified=0", f"{base}...HEAD"],
        text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    )
    if result.returncode:
        print(f"Soft-fork advisory unavailable: {result.stderr.strip()}")
        report_rebase_grade(base)
        return
    changed_path = ""
    inline_strings = []
    for line in result.stdout.splitlines():
        if line.startswith("diff --git "):
            changed_path = ""
        elif line.startswith("+++ b/"):
            changed_path = line[6:]
        elif (line.startswith("+") and not line.startswith("+++")
              and re.fullmatch(r"app/src/main/res/values[^/]*/strings\.xml", changed_path)):
            inline_strings.append(changed_path)
    for path in sorted(set(inline_strings)):
        print(f"WARN: inline addition in upstream strings file {path}; consider isolated Collie strings.")
    report_busy_upstream_files(base)
    report_rebase_grade(base)


def report_rebase_grade(base):
    # Grading is advisory and does not participate in the pass count.
    result = subprocess.run([sys.executable, "tooling/ci/local_rebase_grade.py", "--base", base, "--head", "HEAD"],
                            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    print(result.stdout.strip() if result.returncode == 0 else "Rebase burden: ? (advisory unavailable)")
    if result.stderr:
        print(result.stderr.strip(), file=sys.stderr)
    if result.returncode or "Rebase burden: ?" in result.stdout:
        print("Check the PR’s Fork footprint report after pushing.")


def report_busy_upstream_files(base):
    """Preview CI's busy-upstream-file budget. The pull request description can carry the
    reasons CI accepts, so locally this only warns."""
    result = subprocess.run(
        [sys.executable, "tooling/ci/check_upstream_hotspots.py", "--base", base, "--head", "HEAD"],
        text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    )
    for line in (result.stdout or "").splitlines():
        if line.startswith("PASS: "):
            continue
        if line.startswith("FAIL: "):
            line = ("WARN: " + line[len("FAIL: "):] + " over budget; CI fails unless the pull request "
                    "description compares implementations in a Hotspot block for each flagged file.")
        print(line)
    if result.returncode not in (0, 1):
        print(f"Busy upstream file advisory unavailable: {(result.stderr or '').strip()}")


def _git_stdout(*args, input_text=None):
    return subprocess.run(
        ["git", *args],
        input=input_text,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )


def _extract_trailer_values(message, name):
    parsed = _git_stdout("interpret-trailers", "--parse", input_text=message)
    if parsed.returncode != 0:
        return []
    values = []
    for line in parsed.stdout.splitlines():
        key, separator, value = line.partition(":")
        if separator and key.strip().lower() == name.lower():
            values.append(value.strip())
    return values


def _strip_kotlin_comments(text):
    without_block = re.sub(r"/\*.*?\*/", "", text, flags=re.DOTALL)
    return re.sub(r"//.*", "", without_block)


def _extract_balanced_parens(text, open_index):
    depth = 0
    for index in range(open_index, len(text)):
        char = text[index]
        if char == "(":
            depth += 1
        elif char == ")":
            depth -= 1
            if depth == 0:
                return text[open_index + 1:index]
    return None


def _parse_signal_database_migrations(text):
    cleaned = _strip_kotlin_comments(text)
    version_match = re.search(r"\bconst\s+val\s+DATABASE_VERSION\s*=\s*(\d+)\b", cleaned)
    database_version = int(version_match.group(1)) if version_match else None

    list_match = re.search(r"\bprivate\s+val\s+signalMigrations\b[^=]*=\s*listOf\s*\(", cleaned)
    if not list_match:
        return database_version, None
    body = _extract_balanced_parens(cleaned, list_match.end() - 1)
    if body is None:
        return database_version, None
    entries = tuple(
        (int(num), target)
        for num, target in re.findall(r"(\d+)\s+to\s+([A-Za-z0-9_]+)", body)
    )
    return database_version, entries


def _git_blob_text(ref, path):
    result = _git_stdout("show", f"{ref}:{path}")
    return result.stdout if result.returncode == 0 else None


def check_signal_database_migrations(base, *, upstream=None):
    """Fail if SignalDatabaseMigrations.DATABASE_VERSION or signalMigrations changes outside verified upstream merges."""
    revs = _git_stdout("rev-list", f"{base}..HEAD", "--", SIGNAL_DATABASE_MIGRATIONS_PATH)
    if revs.returncode != 0:
        print(f"SignalDatabaseMigrations check failed: {revs.stderr.strip()}")
        print("FAIL: SignalDatabaseMigrations alignment")
        return False

    commits = [line.strip() for line in revs.stdout.splitlines() if line.strip()]
    if not commits:
        print("PASS: SignalDatabaseMigrations alignment")
        return True

    layer_trailers = _load_layer_trailers_module()
    head = layer_trailers.resolve_commit("HEAD")
    resolved_base = layer_trailers.resolve_commit(base)
    catalog = layer_trailers.catalog_at(head)
    base_catalog = layer_trailers.catalog_at(resolved_base)

    def kind(layer):
        if base_catalog and base_catalog.kind(layer):
            return base_catalog.kind(layer)
        return catalog.kind(layer) if catalog else None

    check_upstream = upstream or layer_trailers.Upstream(offline=os.environ.get(layer_trailers.OFFLINE) == "1")
    upstream_merges = set()
    upstream_commits = set()
    merges = _git_stdout("rev-list", "--merges", "--topo-order", f"{resolved_base}..{head}")
    if merges.returncode != 0:
        print(f"SignalDatabaseMigrations check failed: {merges.stderr.strip()}")
        print("FAIL: SignalDatabaseMigrations alignment")
        return False

    for merge in [line.strip() for line in merges.stdout.splitlines() if line.strip()]:
        if merge in upstream_commits:
            continue
        joined = layer_trailers.upstream_parent(merge, catalog, kind, check_upstream)
        if joined:
            parent, _declared = joined
            upstream_merges.add(merge)
            upstream_only = _git_stdout("rev-list", parent, f"^{resolved_base}")
            if upstream_only.returncode == 0:
                upstream_commits.update(
                    line.strip() for line in upstream_only.stdout.splitlines() if line.strip()
                )

    violations = []
    for commit in commits:
        if commit in upstream_commits or commit in upstream_merges:
            continue
        message = _git_stdout("show", "-s", "--format=%B", commit)
        if message.returncode != 0:
            violations.append(f"{commit[:10]}: unable to read commit message")
            continue
        layers = _extract_trailer_values(message.stdout, "layer")

        parent_text = _git_blob_text(f"{commit}^1", SIGNAL_DATABASE_MIGRATIONS_PATH)
        current_text = _git_blob_text(commit, SIGNAL_DATABASE_MIGRATIONS_PATH)
        if parent_text is None or current_text is None:
            violations.append(
                f"{commit[:10]}: modified {SIGNAL_DATABASE_MIGRATIONS_PATH} outside a verified upstream merge"
            )
            continue

        old_version, old_entries = _parse_signal_database_migrations(parent_text)
        new_version, new_entries = _parse_signal_database_migrations(current_text)
        if old_version is None or new_version is None or old_entries is None or new_entries is None:
            violations.append(
                f"{commit[:10]}: altered SignalDatabaseMigrations structure outside a verified upstream merge"
            )
            continue

        if new_version == old_version and new_entries == old_entries:
            continue

        new_entry_set = set(new_entries)
        entries_strictly_reduced = (
            new_entry_set.issubset(set(old_entries))
            and new_entries == tuple(entry for entry in old_entries if entry in new_entry_set)
        )
        if new_version <= old_version and entries_strictly_reduced:
            align_reasons = _extract_trailer_values(message.stdout, DATABASE_VERSION_ALIGN_TRAILER)
            if len(align_reasons) == 1 and align_reasons[0]:
                print(
                    f"WARN: {commit[:10]} aligned SignalDatabaseMigrations ({old_version} -> {new_version}): "
                    f"{align_reasons[0]}"
                )
                continue
            violations.append(
                f"{commit[:10]} (Layer: {layers[0] if layers else 'none'}) lowered DATABASE_VERSION or "
                f"removed signalMigrations entries ({old_version} -> {new_version}) without a single "
                "'Allow-Database-Version-Align: <reason>' trailer."
            )
            continue

        violations.append(
            f"{commit[:10]} (Layer: {layers[0] if layers else 'none'}) modified "
            "SignalDatabaseMigrations.DATABASE_VERSION or signalMigrations; "
            "use CollieDatabaseMigrations for Collie-only schema changes or a verified upstream merge for upstream ports."
        )

    if violations:
        for violation in violations:
            print(f"SignalDatabaseMigrations violation: {violation}")
        print("FAIL: SignalDatabaseMigrations alignment")
        return False

    print("PASS: SignalDatabaseMigrations alignment")
    return True


def default_base():
    remotes = subprocess.check_output(["git", "remote", "-v"], text=True)
    remote_refs = set(subprocess.check_output(
        ["git", "for-each-ref", "--format=%(refname:strip=2)", "refs/remotes/"],
        text=True,
    ).splitlines())
    for line in remotes.splitlines():
        remote, _, direction = line.rpartition(" ")
        name, _, url = remote.partition("\t")
        ref = f"{name}/main"
        if direction == "(fetch)" and ref in remote_refs and CANONICAL_REMOTE.fullmatch(url):
            return ref
    return "upstream/main" if "upstream/main" in remote_refs else "origin/main"


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", help="base commit or ref (default: fetched Collie main, upstream/main, or origin/main)")
    parser.add_argument("--allow-unsigned", action="store_true", help="do not fail for unsigned commits")
    args = parser.parse_args(argv)
    try:
        base = args.base if args.base is not None else default_base()
    except subprocess.CalledProcessError:
        print("Cannot detect the preflight base. Run preflight from the repository root.", file=sys.stderr)
        return 1

    report_soft_fork_advisories(base)

    checks = [
        run_check("Translation AIDL parity", [sys.executable, "tooling/ci/check_translation_aidl.py"]),
        run_check("Modules producer pin", [sys.executable, "tooling/ci/check_modules_producer_pin.py",
                                            "--require-git-pin"]),
        check_pairing_manifest(),
        check_v4_contract_manifest(),
        check_backup_offer_manifest(),
        check_signal_database_migrations(base),
        run_check("Layer trailers", [sys.executable, "tooling/git-hooks/collie_check_layer_trailers.py",
                                      "range", base, "HEAD"]),
        run_check("Beta gating", [sys.executable, "tooling/ci/check_beta_gating.py",
                                    "--base", base, "--head", "HEAD"]),
        run_check("Settings backup manifest", [sys.executable, "tooling/ci/check_settings_backup.py"]),
        run_check("Fastlane metadata", [sys.executable, "tooling/fastlane/check_metadata.py"]),
    ]

    log = subprocess.run(
        ["git", "log", "--no-merges", "--format=%H %G?", f"{base}..HEAD"],
        text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    )
    signatures_ok = log.returncode == 0
    if not signatures_ok:
        print(f"Commit signatures: git log failed: {log.stderr.strip()}")
    else:
        unsigned = [line for line in log.stdout.splitlines()
                    if len(line.split()) == 2 and line.split()[1] in {"N", "B"}]
        if unsigned and not args.allow_unsigned:
            print("Unsigned or bad-signature commits:")
            for line in unsigned:
                print(f"  {line}")
            signatures_ok = False
        else:
            signatures_ok = True
    checks.append(signatures_ok)
    print(f"{'PASS' if signatures_ok else 'FAIL'}: commit signatures"
          f"{' (unsigned commits allowed)' if args.allow_unsigned else ''}")

    passed = all(checks)
    print(f"Preflight {'PASSED' if passed else 'FAILED'} ({sum(checks)}/{len(checks)} checks)")
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
