"""Compare the Android settings allowlist with the settings classification manifest."""
import os
from pathlib import Path
import re
import tomllib
import unittest

ROOT = Path(__file__).resolve().parents[2]
MANIFEST = Path(os.environ.get("COLLIE_SETTINGS_MANIFEST", ROOT / "tooling/settings-backup.toml"))
SOURCE = ROOT / "app/src/main/java/org/thoughtcrime/securesms/backup/settings/CollieSettingsSnapshot.kt"


class SettingsRegistryTest(unittest.TestCase):
    def test_only_classified_keys_can_be_exported(self):
        entries = tomllib.loads(MANIFEST.read_text())["settings"]
        expected = {
            key: (entry["category"], entry["v2_backup"], entry["owner"])
            for key, entry in entries.items() if entry["device_export"]
        }
        rows = re.findall(r'"([^"]+)" to SettingScope\("([^"]+)", (true|false), "[^"]+", SettingOwner\.(\w+)\)', SOURCE.read_text())
        self.assertEqual(len(expected), len(rows))
        self.assertEqual(expected, {key: (category, portable == "true", owner.lower()) for key, category, portable, owner in rows})
