"""The preparation command works on a complete Git source without consuming invalid notes."""
from contextlib import redirect_stderr
import fcntl
from io import StringIO
from pathlib import Path
import os
import runpy
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

STAMP = Path(__file__).with_name("stamp.py").resolve()
VERIFIER = STAMP.parents[1] / "reproducible-builds/verify-release-prep.py"
METADATA = STAMP.parents[1] / "fastlane/check_metadata.py"
VERSION = "8.36.3-1-beta2"
CODE = "178202"


class StampTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        for source, destination in (
            (STAMP, "tooling/collie-log/stamp.py"),
            (VERIFIER, "tooling/reproducible-builds/verify-release-prep.py"),
        ):
            target = self.root / destination
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, target)
        (self.root / "tooling/gradle.properties.docker").write_text("ordinary=builder\n")
        build = self.root / "app/build.gradle.kts"
        build.parent.mkdir(parents=True)
        build.write_text('val basePackageId = "im.collie.app"\nval canonicalVersionCode = 1782\nval canonicalVersionName = "8.36.3"\n')
        build = self.root / "build-logic/plugins/src/main/java/collie-app.gradle.kts"
        build.parent.mkdir(parents=True)
        build.write_text('applicationIdSuffix = ".trailblazer"\n'
                         + 'val betaReleaseVersionCode = providers.gradleProperty("betaReleaseVersionCode")\n'
                         + 'val betaReleaseVersionName = providers.gradleProperty("betaReleaseVersionName")\n'
                         + 'output.versionCode.set(betaReleaseVersionCode.get().toInt())\n'
                         + 'output.versionName.set(betaReleaseVersionName.get())\n')
        (self.root / "gradle.properties").write_text("# Retain this comment.\nordinary=retained\ncollieBuildRevision=old\ncollieBuildTimestamp=1\nreleaseVersionName=8.36.3-2\nreleaseVersionCode=178204\n")
        self.git("init", "-q")
        self.git("config", "user.name", "Preparation fixture")
        self.git("config", "user.email", "fixture@example.invalid")
        self.commit()

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root, text=True, stderr=subprocess.PIPE).strip()

    def commit(self):
        self.git("add", "-A")
        self.git("-c", "commit.gpgsign=false", "commit", "-qm", "fixture source")
        self.source = self.git("rev-parse", "HEAD")

    def pending(self, name, text):
        path = self.root / "tooling/collie-log/unreleased" / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        return path

    def stamp(self, *extra, edition="beta"):
        return subprocess.run([
            sys.executable, str(self.root / "tooling/collie-log/stamp.py"), VERSION,
            "--edition", edition, "--version-code", CODE, "--date", "2026-11-24", *extra,
        ], cwd=self.root, text=True, capture_output=True)

    def snapshot(self):
        return {str(path.relative_to(self.root)): path.read_bytes()
                for path in self.root.rglob("*") if path.is_file() and ".git" not in path.relative_to(self.root).parts}

    def test_version_from_an_older_signal_is_refused_before_anything_is_written(self):
        self.pending("7.txt", "topic: push\npr: 7\nPush setup uses the picker.\n")
        build = self.root / "app/build.gradle.kts"
        build.write_text(build.read_text().replace("8.36.3", "8.36.5").replace("1782", "1784"))
        self.commit()
        before = self.snapshot()
        for edition in ("stable", "beta"):
            with self.subTest(edition=edition):
                result = self.stamp(edition=edition)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("8.36.5-<revision>", result.stderr)
                self.assertEqual(self.snapshot(), before)

    def test_named_and_numbered_changes_feed_one_beta_record_and_changelog(self):
        self.pending("theme-everywhere.txt", "topic: look\nTheme changes appear immediately.\n")
        self.pending("7.txt", "topic: push\npr: #7\nPush setup uses Android’s picker.\n")
        self.commit()
        result = self.stamp("--tag", "trailblazer-v" + VERSION, "--highlights", "setup-and-push")
        self.assertEqual(result.returncode, 0, result.stderr)
        record = self.root / f"app/src/main/assets/collie-log/releases/beta/{VERSION}.txt"
        self.assertEqual(record.read_text(),
                         f"version: {VERSION}\ndate: 2026-11-24\ntag: trailblazer-v{VERSION}\nhighlights: setup-and-push\n\n"
                         "topic: push\npr: 7\nPush setup uses Android’s picker.\n\n"
                         "topic: look\nTheme changes appear immediately.\n")
        draft = self.root / f"fastlane/metadata/trailblazer-beta/en-US/changelogs/{CODE}.txt"
        self.assertEqual(draft.read_text(), "- Push setup uses Android's picker.\n- Theme changes appear immediately.\n")
        self.assertFalse((self.root / "fastlane/metadata/android").exists())
        self.assertEqual(list((self.root / "tooling/collie-log/unreleased").iterdir()), [])
        properties = (self.root / "gradle.properties").read_text()
        self.assertTrue(properties.startswith("# Retain this comment.\nordinary=retained\n"))
        self.assertIn("collieBuildRevision=" + self.source + "\n", properties)
        self.assertIn("collieBuildTimestamp=" + self.git("show", "-s", "--format=%ct", self.source) + "\n", properties)
        self.assertIn("releaseVersionName=8.36.3-2\nreleaseVersionCode=178204\n", properties)
        self.assertIn(f"betaReleaseVersionName={VERSION}\nbetaReleaseVersionCode={CODE}\n", properties)
        self.commit()
        checked = subprocess.run([sys.executable, str(self.root / "tooling/reproducible-builds/verify-release-prep.py"),
                                  "--edition", "beta", "--build-state"], cwd=self.root, text=True, capture_output=True)
        self.assertEqual(checked.returncode, 0, checked.stderr)
        self.assertEqual(checked.stdout, "true\n")

    def release_then_merge(self, edition, number, message, changed="app/src/main/Chips.kt"):
        """Tag an earlier release of the product, then merge one PR on top of it."""
        layers = self.root / "tooling/layers.toml"
        layers.write_text('[layers.chips]\nedition = "beta"\n[layers.push]\nedition = "stable"\n')
        record = self.root / f"app/src/main/assets/collie-log/releases/{edition}/8.36.3-1-beta1.txt"
        record.parent.mkdir(parents=True)
        record.write_text("version: 8.36.3-1-beta1\ndate: 2026-11-20\n")
        self.commit()
        self.git("tag", {"stable": "v", "beta": "trailblazer-v"}[edition] + "8.36.3-1-beta1")
        main = self.git("branch", "--show-current")
        self.git("switch", "-qc", "topic")
        path = self.root / changed
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("changed\n")
        self.git("add", "-A")
        self.git("-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
        self.git("switch", "-q", main)
        self.git("-c", "commit.gpgsign=false", "merge", "-q", "--no-ff", "topic",
                 "-m", f"Merge pull request #{number} from fixture/topic", "-m", "Filter chips")

    def test_promotion_or_beta_change_without_an_entry_is_refused(self):
        for edition, message in (("stable", "Promote chips\n\nLayer: chips\n\nPromote: chips"),
                                 ("beta", "Fix chips\n\nLayer: chips\n\nCo-Authored-By: A <a@example.invalid>")):
            with self.subTest(edition=edition):
                self.setUp()
                self.release_then_merge(edition, 41, message)
                before = self.snapshot()
                result = self.stamp(edition=edition)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("#41 Filter chips (chips)", result.stderr)
                self.assertEqual(self.snapshot(), before)
                result = self.stamp("--no-note", "41=never reached a release", edition=edition)
                self.assertEqual(result.returncode, 0, result.stderr)

    def test_promotion_recorded_on_a_merge_inside_the_pr_is_refused_too(self):
        self.release_then_merge("stable", 41, "Add chips")
        self.git("reset", "-q", "--hard", "HEAD^1")
        main = self.git("branch", "--show-current")
        self.git("switch", "-qc", "side")
        self.git("-c", "commit.gpgsign=false", "commit", "-q", "--allow-empty", "-m", "Other work")
        self.git("switch", "-q", "topic")
        self.git("-c", "commit.gpgsign=false", "merge", "-q", "--no-ff", "side", "-m", "Merge side", "-m", "Promote: chips")
        self.git("switch", "-q", main)
        self.git("-c", "commit.gpgsign=false", "merge", "-q", "--no-ff", "topic",
                 "-m", "Merge pull request #41 from fixture/topic", "-m", "Filter chips")
        result = self.stamp(edition="stable")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("#41 Filter chips (chips)", result.stderr)

    def test_promotion_with_an_entry_is_accepted(self):
        self.release_then_merge("stable", 41, "Promote chips\n\nPromote: chips")
        self.pending("41.txt", "topic: settings\npr: 41\nFilter chips are here.\n")
        self.commit()
        result = self.stamp(edition="stable")
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_other_merges_are_listed_but_do_not_stop_the_stamp(self):
        self.release_then_merge("beta", 42, "Fix push\n\nLayer: push")
        result = self.stamp()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("#42 Filter chips", result.stdout)

    def test_beta_change_that_only_touches_tests_needs_no_entry(self):
        self.release_then_merge("beta", 43, "Fix chips test\n\nLayer: chips", "app/src/testPlayProd/ChipsTest.kt")
        result = self.stamp()
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_missing_release_tags_are_reported(self):
        self.release_then_merge("beta", 42, "Fix push")
        self.git("tag", "-d", "trailblazer-v8.36.3-1-beta1")
        result = self.stamp()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("git fetch --tags", result.stderr)

    def test_empty_maintenance_release_and_draft_are_valid(self):
        result = self.stamp(edition="stable")
        self.assertEqual(result.returncode, 0, result.stderr)
        record = self.root / f"app/src/main/assets/collie-log/releases/stable/{VERSION}.txt"
        self.assertEqual(record.read_text(), f"version: {VERSION}\ndate: 2026-11-24\n")
        changelogs = self.root / "fastlane/metadata/android/en-US/changelogs"
        self.assertEqual((changelogs / f"{CODE}.txt").read_bytes(), b"")
        metadata = runpy.run_path(str(METADATA))
        metadata["check_locale"](changelogs.parent)
        self.assertEqual(metadata["errors"], [])
        self.commit()
        checked = subprocess.run([sys.executable, str(self.root / "tooling/reproducible-builds/verify-release-prep.py"),
                                  "--build-state"], cwd=self.root, text=True, capture_output=True)
        self.assertEqual(checked.returncode, 0, checked.stderr)
        self.assertEqual(checked.stdout, "true\n")

    def test_same_source_and_arguments_produce_identical_preparation(self):
        self.pending("z.txt", "topic: fixes\npr: 9\nNine.\n")
        self.pending("a.txt", "topic: fixes\npr: 12\nTwelve.\n")
        self.pending("m.txt", "topic: setup\nSetup first.\n")
        self.commit()
        self.assertEqual(self.stamp().returncode, 0)
        expected = self.snapshot()
        self.git("reset", "--hard", self.source)
        self.git("clean", "-fd")
        self.assertEqual(self.stamp().returncode, 0)
        self.assertEqual(self.snapshot(), expected)

    def test_inactive_product_wiring_does_not_consume_pending_notes(self):
        build = self.root / "app/build.gradle.kts"
        beta_build = self.root / "build-logic/plugins/src/main/java/collie-app.gradle.kts"
        note = self.pending("keep.txt", "topic: fixes\nKeep this pending note.\n")
        for build, edition in ((build, "stable"), (beta_build, "beta")):
            active = build.read_text()
            for line in active.splitlines():
                for inactive in ("// " + line, "/* outer /* inner */\n" + line + "\n*/"):
                    with self.subTest(edition=edition, line=line, inactive=inactive):
                        build.write_text(active.replace(line, inactive))
                        self.commit()
                        before = self.snapshot()
                        result = self.stamp(edition=edition)
                        self.assertNotEqual(result.returncode, 0)
                        self.assertIn("build configuration", result.stderr)
                        self.assertEqual(self.snapshot(), before)
                        self.assertTrue(note.is_file())

    def test_preparation_waits_for_checkout_lock_before_testing_cleanliness(self):
        lock_path = self.root / ".git/collie-release-prep.lock"
        command = [sys.executable, str(self.root / "tooling/collie-log/stamp.py"), VERSION,
                   "--edition", "beta", "--version-code", CODE, "--date", "2026-11-24"]
        with lock_path.open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            with subprocess.Popen(command, cwd=self.root, stdout=subprocess.PIPE,
                                  stderr=subprocess.PIPE, text=True) as process:
                try:
                    with self.assertRaises(subprocess.TimeoutExpired):
                        process.communicate(timeout=0.2)
                    self.pending("in-progress.txt", "topic: fixes\nOther preparation in progress.\n")
                finally:
                    fcntl.flock(lock, fcntl.LOCK_UN)
                _, error = process.communicate(timeout=10)
                self.assertNotEqual(process.returncode, 0)
                self.assertIn("release checkout is not clean", error)

    def test_invalid_fragment_does_not_write_or_consume_anything(self):
        invalid = ("", "topic: unknown\nA change.\n", "topic: fixes\ntopic: fixes\nA change.\n",
                   "pr: zero\nA change.\n", "x" * 121, "😀" * 61,
                   "version: " + VERSION + "\nA change.\n")
        for text in invalid:
            with self.subTest(text=text):
                path = self.pending("named-fragment.txt", text)
                self.commit()
                before = self.snapshot()
                result = self.stamp()
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(self.snapshot(), before)
                self.assertEqual(path.read_text(), text)

    def test_cr_only_pending_fragment_is_prepared_and_verified(self):
        path = self.root / "tooling/collie-log/unreleased/cr-only.txt"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b"topic: fixes\rCR-only line endings work.\r\rtopic: privacy\rPreserve the second block.\r")
        self.commit()
        result = self.stamp()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.commit()
        checked = subprocess.run([sys.executable, str(self.root / "tooling/reproducible-builds/verify-release-prep.py"),
                                  "--edition", "beta", "--build-state"], cwd=self.root, text=True, capture_output=True)
        self.assertEqual(checked.returncode, 0, checked.stderr)
        record = self.root / f"app/src/main/assets/collie-log/releases/beta/{VERSION}.txt"
        self.assertIn("topic: fixes\nCR-only line endings work.\n", record.read_text())
        self.assertIn("topic: privacy\nPreserve the second block.\n", record.read_text())

    def test_failed_atomic_properties_replace_rolls_back_outputs_and_pending(self):
        pending = self.pending("7.txt", "A change.\n")
        self.commit()
        original_properties = (self.root / "gradle.properties").read_bytes()
        module = runpy.run_path(str(self.root / "tooling/collie-log/stamp.py"))
        original_cwd = Path.cwd()
        try:
            os.chdir(self.root)
            with mock.patch.object(module["os"], "replace", side_effect=OSError("replace failed")):
                with self.assertRaisesRegex(OSError, "replace failed"):
                    module["prepare"](VERSION, int(CODE), "2026-11-24", "beta")
        finally:
            os.chdir(original_cwd)
        self.assertEqual(pending.read_text(), "A change.\n")
        self.assertEqual((self.root / "gradle.properties").read_bytes(), original_properties)
        self.assertFalse((self.root / f"app/src/main/assets/collie-log/releases/beta/{VERSION}.txt").exists())
        self.assertFalse((self.root / f"fastlane/metadata/trailblazer-beta/en-US/changelogs/{CODE}.txt").exists())

    def test_rollback_continues_when_generated_file_cannot_be_removed(self):
        pending = self.pending("7.txt", "A change.\n")
        self.commit()
        original_properties = (self.root / "gradle.properties").read_bytes()
        module = runpy.run_path(str(self.root / "tooling/collie-log/stamp.py"))
        original_unlink = Path.unlink
        blocked = f"{CODE}.txt"

        def unlink_with_denial(path, **kwargs):
            if path.name == blocked:
                raise PermissionError("fixture denied removal")
            return original_unlink(path, **kwargs)

        original_cwd = Path.cwd()
        stderr = StringIO()
        try:
            os.chdir(self.root)
            with mock.patch.object(module["os"], "replace", side_effect=OSError("replace failed")):
                with mock.patch.object(Path, "unlink", unlink_with_denial):
                    with mock.patch.object(sys, "argv", ["stamp.py", VERSION, "--version-code", CODE, "--date", "2026-11-24", "--edition", "beta"]):
                        with redirect_stderr(stderr):
                            self.assertEqual(module["main"](), 1)
        finally:
            os.chdir(original_cwd)
        self.assertIn("Release preparation failed: replace failed", stderr.getvalue())
        self.assertIn("fixture denied removal", stderr.getvalue())
        self.assertEqual(pending.read_text(), "A change.\n")
        self.assertEqual((self.root / "gradle.properties").read_bytes(), original_properties)
        self.assertFalse((self.root / f"app/src/main/assets/collie-log/releases/beta/{VERSION}.txt").exists())
        self.assertFalse(list(self.root.glob(".gradle.properties.*")))

    def test_interrupt_after_atomic_replace_leaves_valid_preparation(self):
        pending = self.pending("7.txt", "A change.\n")
        self.commit()
        module = runpy.run_path(str(self.root / "tooling/collie-log/stamp.py"))
        replace = module["os"].replace

        def replace_then_interrupt(source, target):
            replace(source, target)
            raise KeyboardInterrupt()

        original_cwd = Path.cwd()
        try:
            os.chdir(self.root)
            with mock.patch.object(module["os"], "replace", side_effect=replace_then_interrupt):
                with self.assertRaises(KeyboardInterrupt):
                    module["prepare"](VERSION, int(CODE), "2026-11-24", "beta")
        finally:
            os.chdir(original_cwd)
        self.assertFalse(pending.exists())
        self.commit()
        verified = subprocess.run([sys.executable, str(self.root / "tooling/reproducible-builds/verify-release-prep.py"),
                                  "--edition", "beta", "--build-state"], cwd=self.root, text=True, capture_output=True)
        self.assertEqual(verified.returncode, 0, verified.stderr)

    def test_existing_record_or_changelog_causes_no_partial_preparation(self):
        self.pending("7.txt", "A change.\n")
        for name in (f"app/src/main/assets/collie-log/releases/beta/{VERSION}.txt",
                     f"fastlane/metadata/trailblazer-beta/en-US/changelogs/{CODE}.txt"):
            with self.subTest(name=name):
                target = self.root / name
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text("keep this\n")
                self.commit()
                before = self.snapshot()
                result = self.stamp()
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("already exists", result.stderr)
                self.assertEqual(self.snapshot(), before)
                target.unlink()

    def test_tag_must_match_the_selected_product_and_version(self):
        before = self.snapshot()
        for tag in ("v" + VERSION, "trailblazer-v8.36.3-1-beta1", "https://example.com", "../other"):
            with self.subTest(tag=tag):
                self.assertNotEqual(self.stamp("--tag", tag).returncode, 0)
                self.assertEqual(self.snapshot(), before)

    def test_existing_current_version_under_another_filename_stops_before_mutation(self):
        alias = self.root / "app/src/main/assets/collie-log/releases/beta/old-alias.txt"
        alias.parent.mkdir(parents=True)
        alias.write_text(f"version: {VERSION}\ndate: 2026-11-23\n")
        self.pending("7.txt", "A change.\n")
        self.commit()
        before = self.snapshot()
        result = self.stamp()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("already has a record", result.stderr)
        self.assertEqual(self.snapshot(), before)

    def test_same_version_in_the_other_product_does_not_block_preparation(self):
        stable = self.root / f"app/src/main/assets/collie-log/releases/stable/{VERSION}.txt"
        stable.parent.mkdir(parents=True)
        original = f"version: {VERSION}\ndate: 2026-11-23\ntag: v{VERSION}\n"
        stable.write_text(original)
        self.commit()
        result = self.stamp("--tag", "trailblazer-v" + VERSION)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(stable.read_text(), original)
        self.commit()
        checked = subprocess.run([sys.executable, str(self.root / "tooling/reproducible-builds/verify-release-prep.py"),
                                  "--edition", "beta", "--build-state"], cwd=self.root, text=True, capture_output=True)
        self.assertEqual(checked.returncode, 0, checked.stderr)
        self.assertEqual(checked.stdout, "true\n")

    def test_invalid_date_is_rejected_before_changes(self):
        before = self.snapshot()
        self.assertNotEqual(self.stamp("--date", "2026-02-30").returncode, 0)
        self.assertEqual(self.snapshot(), before)

    def test_legacy_pending_assets_cannot_be_hidden_by_migration(self):
        old = self.root / "app/src/main/assets/collie-log/unreleased/7.txt"
        old.parent.mkdir(parents=True)
        old.write_text("A change from an older PR.\n")
        self.commit()
        before = self.snapshot()
        result = self.stamp()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("legacy pending assets", result.stderr)
        self.assertEqual(self.snapshot(), before)

    def test_dirty_source_is_not_pinned(self):
        (self.root / "gradle.properties").write_text("ordinary=edited\n")
        before = self.snapshot()
        result = self.stamp()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("not clean", result.stderr)
        self.assertEqual(self.snapshot(), before)

    def test_symlinked_output_parent_is_rejected_before_writing(self):
        outside = tempfile.TemporaryDirectory()
        self.addCleanup(outside.cleanup)
        parent = self.root / "app/src/main/assets/collie-log/releases"
        parent.mkdir(parents=True)
        (parent / "beta").symlink_to(outside.name, target_is_directory=True)
        self.commit()
        before = self.snapshot()
        result = self.stamp()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("symlinked", result.stderr)
        self.assertEqual(self.snapshot(), before)
        self.assertEqual(list(Path(outside.name).iterdir()), [])

    def test_beta_alias_trailer_resolves_to_canonical_layer(self):
        resolve_layer = runpy.run_path(str(STAMP))["resolve_layer"]
        layers = {
            "image-preview-isolation": {"kind": "feature", "edition": "beta"},
            "isolated-image-thumbnails": {"alias_of": "image-preview-isolation"},
        }
        self.assertEqual(resolve_layer(layers, "isolated-image-thumbnails"), "image-preview-isolation")
        self.assertEqual(resolve_layer(layers, "image-preview-isolation"), "image-preview-isolation")
        self.assertEqual(resolve_layer(layers, "unknown"), "unknown")
        cycle = {"a": {"alias_of": "b"}, "b": {"alias_of": "a"}}
        self.assertIn(resolve_layer(cycle, "a"), {"a", "b"})


if __name__ == "__main__":
    unittest.main()
