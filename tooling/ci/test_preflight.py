"""Exercise the local pre-push preflight summary and failure paths."""

from contextlib import redirect_stderr, redirect_stdout
import importlib.util
import io
import os
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).with_name("preflight.py")
SPEC = importlib.util.spec_from_file_location("preflight", SCRIPT)
preflight = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(preflight)


class PreflightTests(unittest.TestCase):
    def invoke(self, outcomes, argv=None, expected_base="origin/main"):
        def run(command, **kwargs):
            if command[:3] == ["git", "diff", "--no-ext-diff"]:
                return subprocess.CompletedProcess(command, outcomes.get("diff_status", 0), outcomes.get("diff", ""), "")
            if command[:3] == ["git", "remote", "-v"]:
                return subprocess.CompletedProcess(command, 0, outcomes.get("remotes", ""), "")
            if command[:2] == ["git", "for-each-ref"]:
                return subprocess.CompletedProcess(command, 0, outcomes.get("refs", ""), "")
            if command[:2] == ["git", "rev-list"]:
                return subprocess.CompletedProcess(command, 0, outcomes.get("migration_commits", ""), "")
            if command[:2] == ["git", "log"]:
                self.assertEqual(command[-1], f"{expected_base}..HEAD")
                return subprocess.CompletedProcess(command, 0, outcomes.get("signatures", "abc123 G\n"), "")
            if "collie_check_layer_trailers.py" in command[1]:
                check = "trailers"
                self.assertEqual(command[2:], ["range", expected_base, "HEAD"])
            elif "check_modules_producer_pin.py" in command[1]:
                check = "modules_producer_pin"
            elif "check_beta_gating.py" in command[1]:
                check = "beta_gating"
                self.assertEqual(command[2:], ["--base", expected_base, "--head", "HEAD"])
            elif "check_settings_backup.py" in command[1]:
                check = "settings_backup"
            elif "check_translation_aidl.py" in command[1]:
                check = "aidl"
            elif "check_upstream_hotspots.py" in command[1]:
                check = "hotspots"
                self.assertEqual(command[2:], ["--base", expected_base, "--head", "HEAD"])
            elif "local_rebase_grade.py" in command[1]:
                check = "rebase_grade"
                self.assertEqual(command[2:], ["--base", expected_base, "--head", "HEAD"])
            else:
                check = "metadata"
            return subprocess.CompletedProcess(command, outcomes.get(check, 0), outcomes.get(f"{check}_output", ""),
                                               outcomes.get(f"{check}_stderr", ""))

        output = io.StringIO()
        with patch.object(preflight.subprocess, "run", side_effect=run), redirect_stdout(output):
            result = preflight.main(argv or [])
        return result, output.getvalue()

    def test_all_checks_pass(self):
        result, output = self.invoke({})
        self.assertEqual(result, 0)
        registered = sum(line.startswith(("PASS: ", "FAIL: ")) for line in output.splitlines())
        self.assertGreater(registered, 0)
        self.assertIn(f"Preflight PASSED ({registered}/{registered} checks)", output)

    def test_soft_fork_advisories_warn_without_changing_check_count_or_exit(self):
        diff = (
            "diff --git a/app/src/main/res/values/strings.xml b/app/src/main/res/values/strings.xml\n"
            "+++ b/app/src/main/res/values/strings.xml\n@@ -10,0 +11 @@\n+  <string name=\"example\">Inline</string>\n"
        )
        hotspot_output = (
            "  app/src/main/java/ApplicationContext.java: 5 hunks, 20 Signal commits (over budget)\n"
            "FAIL: Busy upstream files\n"
        )
        result, output = self.invoke({"diff": diff, "hotspots": 1, "hotspots_output": hotspot_output})
        self.assertEqual(result, 0)
        self.assertIn("WARN: inline addition in upstream strings file", output)
        self.assertIn("ApplicationContext.java: 5 hunks, 20 Signal commits (over budget)", output)
        self.assertIn("WARN: Busy upstream files over budget", output)
        registered = sum(line.startswith(("PASS: ", "FAIL: ")) for line in output.splitlines())
        self.assertIn(f"Preflight PASSED ({registered}/{registered} checks)", output)

    def test_grader_failure_is_visible_without_failing_preflight(self):
        errors = io.StringIO()
        with redirect_stderr(errors):
            result, output = self.invoke({"rebase_grade": 1, "rebase_grade_stderr": "ImportError: broken grader"})
        self.assertEqual(result, 0)
        self.assertIn("Rebase burden: ? (advisory unavailable)", output)
        self.assertIn("ImportError: broken grader", errors.getvalue())
        self.assertIn("Fork footprint report", output)

    def test_shallow_diff_failure_still_reports_grade(self):
        result, output = self.invoke({"diff_status": 1, "rebase_grade_output": "## Rebase burden: A (advisory)"})
        self.assertEqual(result, 0)
        self.assertIn("Rebase burden: A", output)

    def test_canonical_remote_wins_over_upstream_and_fork_origin(self):
        for url in (
            "https://github.com/0cwa/collieim-android.git",
            "git@github.com:0cwa/collieim-android.git",
            "ssh://git@github.com/0cwa/collieim-android",
        ):
            with self.subTest(url=url):
                result, _ = self.invoke({
                    "remotes": (
                        "origin\thttps://github.com/contributor/collieim-android.git (fetch)\n"
                        f"origin\t{url} (push)\n"
                        f"collie\t{url} (fetch)\n"
                    ),
                    "refs": "origin/main\nupstream/main\ncollie/main\n",
                }, expected_base="collie/main")
                self.assertEqual(result, 0)

    def test_unfetched_canonical_main_falls_back_to_upstream(self):
        result, _ = self.invoke({
            "remotes": "collie\thttps://github.com/0cwa/collieim-android (fetch)\n",
            "refs": "origin/main\nupstream/main\n",
        }, expected_base="upstream/main")
        self.assertEqual(result, 0)

    def test_similar_url_falls_back_to_origin(self):
        result, _ = self.invoke({
            "remotes": "collie\thttps://github.com/0cwa/collieim-android-fork (fetch)\n",
            "refs": "collie/main\norigin/main\n",
        })
        self.assertEqual(result, 0)

    def test_explicit_base_skips_remote_detection(self):
        with patch.object(preflight, "default_base") as detect:
            result, _ = self.invoke({}, ["--base", "release/stable/8.35"], expected_base="release/stable/8.35")
        detect.assert_not_called()
        self.assertEqual(result, 0)

    def test_pinned_pairing_manifest_passes(self):
        output = io.StringIO()
        with redirect_stdout(output):
            self.assertTrue(preflight.check_pairing_manifest())
        self.assertIn("PASS: CollieSocket pairing v1 manifest", output.getvalue())

    def test_pinned_v4_contract_manifest_passes(self):
        output = io.StringIO()
        with redirect_stdout(output):
            self.assertTrue(preflight.check_v4_contract_manifest())
        self.assertIn("PASS: CollieSocket encrypted push v4 manifest", output.getvalue())

    def test_pinned_backup_offer_contract_manifest_passes(self):
        output = io.StringIO()
        with redirect_stdout(output):
            self.assertTrue(preflight.check_backup_offer_manifest())
        self.assertIn("PASS: CollieSocket backup offer v1 manifest", output.getvalue())

    def test_tampered_v4_contract_artifact_fails_preflight(self):
        with TemporaryDirectory() as temporary:
            root = Path(temporary) / preflight.V4_CONTRACT_ROOT.name
            shutil.copytree(preflight.V4_CONTRACT_ROOT, root)
            schema = root / "event.schema.json"
            schema.write_bytes(schema.read_bytes() + b"\n")
            with patch.object(preflight, "V4_CONTRACT_ROOT", root):
                result, output = self.invoke({})
        self.assertEqual(result, 1)
        self.assertIn("hash mismatch: event.schema.json", output)
        self.assertIn("FAIL: CollieSocket encrypted push v4 manifest", output)

    def test_tampered_pairing_artifact_fails_preflight(self):
        with TemporaryDirectory() as temporary:
            root = Path(temporary) / preflight.PAIRING_CONTRACT_ROOT.name
            shutil.copytree(preflight.PAIRING_CONTRACT_ROOT, root)
            offer = root / "offer.schema.json"
            offer.write_bytes(offer.read_bytes() + b"\n")
            with patch.object(preflight, "PAIRING_CONTRACT_ROOT", root):
                result, output = self.invoke({})
        self.assertEqual(result, 1)
        self.assertIn("hash mismatch: offer.schema.json", output)
        self.assertIn("FAIL: CollieSocket pairing v1 manifest", output)

    def test_layer_trailer_failure_is_reported(self):
        result, output = self.invoke({"trailers": 1, "trailers_output": "bad layer\n"})
        self.assertEqual(result, 1)
        self.assertIn("FAIL: Layer trailers", output)
        self.assertIn("Preflight FAILED", output)

    def test_metadata_failure_is_reported(self):
        result, output = self.invoke({"metadata": 1, "metadata_output": "invalid metadata\n"})
        self.assertEqual(result, 1)
        self.assertIn("FAIL: Fastlane metadata", output)

    def test_modules_producer_pin_failure_is_reported(self):
        result, output = self.invoke({
            "modules_producer_pin": 1,
            "modules_producer_pin_output": "FAIL: pin mismatch\n",
        })
        self.assertEqual(result, 1)
        self.assertIn("FAIL: Modules producer pin", output)

    def test_beta_gating_failure_is_reported(self):
        result, output = self.invoke({"beta_gating": 1, "beta_gating_output": "ungated feature\n"})
        self.assertEqual(result, 1)
        self.assertIn("FAIL: Beta gating", output)
        self.assertIn("Preflight FAILED", output)

    def test_unsigned_and_bad_signature_commits_fail(self):
        for status in ("N", "B"):
            with self.subTest(status=status):
                result, output = self.invoke({"signatures": f"deadbeef {status}\n"})
                self.assertEqual(result, 1)
                self.assertIn("deadbeef", output)
                self.assertIn("FAIL: commit signatures", output)

    def test_allow_unsigned_keeps_other_checks_and_passes(self):
        result, output = self.invoke({"signatures": "deadbeef N\n"}, ["--allow-unsigned"])
        self.assertEqual(result, 0)
        self.assertIn("PASS: commit signatures (unsigned commits allowed)", output)

    def test_signature_log_failure_fails(self):
        def run(command, **kwargs):
            if command[0] == "git":
                return subprocess.CompletedProcess(command, 128, "", "unknown ref")
            return subprocess.CompletedProcess(command, 0, "", "")

        output = io.StringIO()
        with patch.object(preflight.subprocess, "run", side_effect=run), redirect_stdout(output):
            result = preflight.main(["--base", "origin/main"])
        self.assertEqual(result, 1)
        self.assertIn("git log failed: unknown ref", output.getvalue())


class SignalDatabaseMigrationAlignmentTests(unittest.TestCase):
    BASE_CONTENT = """object SignalDatabaseMigrations {
  private val signalMigrations: List<Pair<Int, SignalDatabaseMigration>> = listOf(
    332 to V332_WidenAttachmentMediaNameIndex,
    333 to V333_AddMediaOverviewIndexes
  )

  const val DATABASE_VERSION = 333

  private val extraMigrations: List<Pair<Int, SignalDatabaseMigration>> = listOf(
    190 to V190_UpdatePendingSelfDataMigration
  )
}
"""

    def setUp(self):
        self.temp = TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.repo = Path(self.temp.name) / "repo"
        self.repo.mkdir()
        self.env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_")}
        self.env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull)
        self.git("-c", "init.templateDir=", "init", "--initial-branch=main")
        self.git("config", "user.name", "Test Author")
        self.git("config", "user.email", "test@example.com")
        self.git("config", "commit.gpgsign", "false")
        self.write_migrations(self.BASE_CONTENT)
        self.commit("Initial commit")
        self.base = self.git("rev-parse", "HEAD").stdout.strip()

    def git(self, *args, input_text=None):
        result = subprocess.run(
            ["git", *args],
            cwd=self.repo,
            env=self.env,
            input=input_text,
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        return result

    def write_migrations(self, text):
        target = self.repo / preflight.SIGNAL_DATABASE_MIGRATIONS_PATH
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text, encoding="utf-8")
        self.git("add", preflight.SIGNAL_DATABASE_MIGRATIONS_PATH)

    def commit(self, message):
        return self.git("commit", "--file=-", input_text=message + "\n")

    def run_alignment_check(self, extra_env=None):
        output = io.StringIO()
        original_cwd = os.getcwd()
        env = dict(self.env)
        if extra_env:
            env.update(extra_env)
        try:
            os.chdir(self.repo)
            with patch.dict(os.environ, env, clear=True), redirect_stdout(output):
                passed = preflight.check_signal_database_migrations(self.base)
        finally:
            os.chdir(original_cwd)
        return passed, output.getvalue()

    def test_non_upgrade_commit_bumping_database_version_fails(self):
        self.write_migrations(self.BASE_CONTENT.replace("DATABASE_VERSION = 333", "DATABASE_VERSION = 334"))
        self.commit("Bump version\n\nLayer: database")
        passed, output = self.run_alignment_check()
        self.assertFalse(passed)
        self.assertIn("FAIL: SignalDatabaseMigrations alignment", output)

    def test_non_upgrade_commit_adding_signal_migration_fails(self):
        updated = self.BASE_CONTENT.replace(
            "333 to V333_AddMediaOverviewIndexes",
            "333 to V333_AddMediaOverviewIndexes,\n    334 to V334_CollieFeature",
        )
        self.write_migrations(updated)
        self.commit("Add migration\n\nLayer: event-retention")
        passed, output = self.run_alignment_check()
        self.assertFalse(passed)
        self.assertIn("FAIL: SignalDatabaseMigrations alignment", output)

    def test_non_merge_layer_upgrade_commit_bumping_version_fails(self):
        updated = self.BASE_CONTENT.replace(
            "333 to V333_AddMediaOverviewIndexes",
            "333 to V333_AddMediaOverviewIndexes,\n    334 to V334_FakeUpgrade",
        ).replace("DATABASE_VERSION = 333", "DATABASE_VERSION = 334")
        self.write_migrations(updated)
        self.commit("Fake upgrade commit\n\nLayer: upgrade")
        passed, output = self.run_alignment_check()
        self.assertFalse(passed)
        self.assertIn("FAIL: SignalDatabaseMigrations alignment", output)

    def test_merge_with_layer_upgrade_without_upstream_trailer_fails(self):
        self.git("checkout", "-b", "feature-bump")
        updated = self.BASE_CONTENT.replace(
            "333 to V333_AddMediaOverviewIndexes",
            "333 to V333_AddMediaOverviewIndexes,\n    334 to V334_FakeMerge",
        ).replace("DATABASE_VERSION = 333", "DATABASE_VERSION = 334")
        self.write_migrations(updated)
        self.commit("Fake branch\n\nLayer: upgrade")
        self.git("checkout", "main")
        self.git("merge", "--no-ff", "feature-bump", "-m", "Fake merge\n\nLayer: upgrade\n")
        passed, output = self.run_alignment_check({"COLLIE_UPSTREAM_OFFLINE": "1"})
        self.assertFalse(passed)
        self.assertIn("FAIL: SignalDatabaseMigrations alignment", output)

    def test_upstream_merge_commits_are_exempt_even_without_trailers_on_parents(self):
        self.git("checkout", "-b", "upstream-signal")
        updated = self.BASE_CONTENT.replace(
            "333 to V333_AddMediaOverviewIndexes",
            "333 to V333_AddMediaOverviewIndexes,\n    334 to V334_UpstreamSignal",
        ).replace("DATABASE_VERSION = 333", "DATABASE_VERSION = 334")
        self.write_migrations(updated)
        self.commit("Upstream Signal V334")
        self.git("checkout", "main")
        self.git(
            "merge",
            "--no-ff",
            "upstream-signal",
            "-m",
            "Merge Signal v8.38.0\n\nLayer: upgrade\nUpstream: signalapp/Signal-Android v8.38.0\n",
        )
        passed, output = self.run_alignment_check({"COLLIE_UPSTREAM_OFFLINE": "1"})
        self.assertTrue(passed)
        self.assertIn("PASS: SignalDatabaseMigrations alignment", output)

    def test_non_upgrade_commit_touching_extra_migrations_only_passes(self):
        updated = self.BASE_CONTENT.replace(
            "190 to V190_UpdatePendingSelfDataMigration",
            "190 to V190_UpdatePendingSelfDataMigration,\n    238 to V238_FixAttachment",
        )
        self.write_migrations(updated)
        self.commit("Add Molly extra migration\n\nLayer: database")
        passed, output = self.run_alignment_check()
        self.assertTrue(passed)
        self.assertIn("PASS: SignalDatabaseMigrations alignment", output)

    def test_unapproved_version_reduction_or_entry_removal_fails(self):
        self.write_migrations(self.BASE_CONTENT.replace("DATABASE_VERSION = 333", "DATABASE_VERSION = 330"))
        self.commit("Accidental downgrade\n\nLayer: database")
        passed, output = self.run_alignment_check()
        self.assertFalse(passed)
        self.assertIn("Allow-Database-Version-Align", output)
        self.assertIn("FAIL: SignalDatabaseMigrations alignment", output)

    def test_approved_version_alignment_reverting_extra_entries_passes(self):
        bloated = self.BASE_CONTENT.replace(
            "333 to V333_AddMediaOverviewIndexes",
            "333 to V333_AddMediaOverviewIndexes,\n    334 to V334_Old,\n    335 to V335_Old",
        ).replace("DATABASE_VERSION = 333", "DATABASE_VERSION = 335")
        self.write_migrations(bloated)
        self.commit("Existing state")
        self.base = self.git("rev-parse", "HEAD").stdout.strip()

        self.write_migrations(self.BASE_CONTENT)
        self.commit(
            "Restore alignment\n\n"
            "Allow-Database-Version-Align: Realign with upstream Signal v8.37.3\n"
            "Layer: database"
        )
        passed, output = self.run_alignment_check()
        self.assertTrue(passed)
        self.assertIn("WARN:", output)
        self.assertIn("PASS: SignalDatabaseMigrations alignment", output)

    def test_align_trailer_does_not_allow_version_increase(self):
        self.write_migrations(self.BASE_CONTENT.replace("DATABASE_VERSION = 333", "DATABASE_VERSION = 334"))
        self.commit(
            "Bump with align trailer\n\n"
            "Allow-Database-Version-Align: misuse\n"
            "Layer: database"
        )
        passed, output = self.run_alignment_check()
        self.assertFalse(passed)
        self.assertIn("FAIL: SignalDatabaseMigrations alignment", output)


if __name__ == "__main__":
    unittest.main()
