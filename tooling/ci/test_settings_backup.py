"""Unit tests for tooling/ci/check_settings_backup.py."""

import importlib.util
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

SCRIPT = Path(__file__).with_name("check_settings_backup.py")
SPEC = importlib.util.spec_from_file_location("check_settings_backup", SCRIPT)
checker = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(checker)


class CheckSettingsBackupTests(unittest.TestCase):
    def test_repo_manifest_passes(self):
        self.assertEqual(checker.main([]), 0)

    def test_unregistered_collie_key_fails(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "tooling").mkdir(parents=True)
            (root / "app/src/main/java/org/thoughtcrime/securesms/keyvalue").mkdir(parents=True)
            (root / "tooling/layers.toml").write_text('[layers.settings]\nkind = "feature"\n', encoding="utf-8")
            (root / "tooling/settings-backup.toml").write_text(
                '[settings."collie.known"]\n'
                'layer = "settings"\n'
                'storage = "signal_store"\n'
                'owner = "account"\n'
                'v2_backup = true\n'
                'device_export = true\n'
                'category = "chats_and_ui"\n'
                'keying = "global"\n'
                'runtime_effect = "none"\n',
                encoding="utf-8",
            )
            (root / "app/src/main/java/org/thoughtcrime/securesms/keyvalue/Sample.kt").write_text(
                'const val NEW_KEY = "collie.brand_new_setting"\n',
                encoding="utf-8",
            )
            self.assertEqual(checker.main(["--repo-root", str(root)]), 1)

    def test_prefs_file_named_by_any_constant_is_discovered(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            source_dir = root / "app/src/main/java/im/molly/unifiedpush/receiver"
            source_dir.mkdir(parents=True)
            (source_dir / "Sample.kt").write_text(
                'private const val PREFS = "collie_sample_state"\n'
                'private const val TAG_ID = "collie_not_a_prefs_file"\n'
                'fun read(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)\n',
                encoding="utf-8",
            )
            keys = [key for key, _ in checker.discover_codebase_keys(root)]
            self.assertIn("collie_sample_state", keys)
            self.assertNotIn("collie_not_a_prefs_file", keys)

    def test_missing_reason_when_excluded_fails(self):
        manifest = {
            "settings": {
                "collie.local_only": {
                    "layer": "settings",
                    "storage": "signal_store",
                    "owner": "account",
                    "v2_backup": False,
                    "device_export": True,
                    "category": "lock_and_hardening",
                    "keying": "global",
                    "runtime_effect": "none",
                }
            }
        }
        layers = {"layers": {"settings": {"kind": "feature"}}}
        errors, _ = checker.validate_manifest(manifest, layers)
        self.assertTrue(any("reason is required" in e for e in errors))

    def test_missing_or_unknown_owner_fails(self):
        entry = {
            "layer": "settings",
            "storage": "signal_store",
            "v2_backup": False,
            "device_export": False,
            "reason": "test",
        }
        layers = {"layers": {"settings": {"kind": "feature"}}}
        for owner in (None, "device"):
            errors, _ = checker.validate_manifest({"settings": {"collie.foo": entry | {"owner": owner}}}, layers)
            self.assertTrue(any("invalid or missing owner" in e for e in errors))
        errors, _ = checker.validate_manifest({"settings": {"collie.foo": entry | {"owner": "installation"}}}, layers)
        self.assertEqual(errors, [])

    def test_table_key_stays_covered_next_to_match_keys(self):
        entry = {
            "layer": "settings",
            "storage": "signal_store",
            "owner": "account",
            "v2_backup": False,
            "device_export": False,
            "reason": "test",
            "match_keys": ["collie.foo.enabled"],
        }
        _, patterns = checker.validate_manifest({"settings": {"collie.foo": entry}}, {"layers": {"settings": {}}})
        self.assertEqual(patterns, ["collie.foo", "collie.foo.enabled"])

    def test_prefix_checks_are_not_key_definitions(self):
        with TemporaryDirectory() as tmp:
            source_dir = Path(tmp) / "app/src/main/java"
            source_dir.mkdir(parents=True)
            (source_dir / "Sample.kt").write_text(
                'val locked = key.startsWith("collie.read.")\n'
                'const val PREFIX = "collie.defined."\n',
                encoding="utf-8",
            )
            self.assertEqual([key for key, _ in checker.discover_codebase_keys(Path(tmp))], ["collie.defined.*"])

    def test_unknown_layer_fails(self):
        manifest = {
            "settings": {
                "collie.foo": {
                    "layer": "nonexistent-layer",
                    "storage": "signal_store",
                    "owner": "account",
                    "v2_backup": True,
                    "device_export": True,
                    "category": "chats_and_ui",
                    "keying": "global",
                    "runtime_effect": "none",
                }
            }
        }
        layers = {"layers": {"settings": {"kind": "feature"}}}
        errors, _ = checker.validate_manifest(manifest, layers)
        self.assertTrue(any("unknown or missing layer" in e for e in errors))

    def test_v2_without_device_export_fails(self):
        manifest = {
            "settings": {
                "collie.foo": {
                    "layer": "settings",
                    "storage": "signal_store",
                    "owner": "account",
                    "v2_backup": True,
                    "device_export": False,
                    "category": "chats_and_ui",
                    "keying": "global",
                    "runtime_effect": "none",
                    "reason": "test",
                }
            }
        }
        layers = {"layers": {"settings": {"kind": "feature"}}}
        errors, _ = checker.validate_manifest(manifest, layers)
        self.assertTrue(any("v2_backup = true requires device_export = true" in e for e in errors))


if __name__ == "__main__":
    unittest.main()
