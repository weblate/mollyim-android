"""Exercise the busy-upstream-file budget against small real Git histories."""

import importlib.util
import io
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).with_name("check_upstream_hotspots.py")
SPEC = importlib.util.spec_from_file_location("check_upstream_hotspots", SCRIPT)
hotspots = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(hotspots)

BUSY = "app/src/main/java/Busy.kt"
QUIET = "app/src/main/java/Quiet.kt"
GENERATED = "gradle/verification-metadata.xml"


def comparison(path):
    return (f"Hotspot: {path}\n"
            "Choice: Apply the filter in the query before pagination.\n"
            "Alternative: A wrapper is simpler but loses rows after pagination.\n"
            "Compatibility: A wrapper changes page semantics while SQL keeps them.\n"
            "Evidence: The mixed-account test fails with a wrapper.")


class BusyUpstreamFileTests(unittest.TestCase):
    def setUp(self):
        self.tmp = TemporaryDirectory()
        self.repo = Path(self.tmp.name)
        self.env = dict(os.environ, GIT_AUTHOR_NAME="t", GIT_AUTHOR_EMAIL="t@example.invalid",
                        GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.invalid",
                        GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")
        self.git("init", "-q", "-b", "main")
        lines = "\n".join(f"line {i}" for i in range(40)) + "\n"
        for path in (BUSY, QUIET, GENERATED):
            self.write(path, lines)
        self.commit("Signal base", "2025-01-01T00:00:00+00:00")
        # Signal edits Busy.kt and the generated file in three commits inside the window.
        for day in (10, 11, 12):
            self.write(BUSY, self.read(BUSY) + f"signal {day}\n")
            self.write(GENERATED, self.read(GENERATED) + f"signal {day}\n")
            self.commit(f"Signal change {day}", f"2026-06-{day}T00:00:00+00:00")
        self.signal = self.git("rev-parse", "HEAD").strip()
        self.git("checkout", "-q", "--orphan", "fork")
        self.git("rm", "-rq", "--cached", ".")
        self.git("clean", "-qfdx")
        self.write("README.md", "fork\n")
        self.commit("Fork root", "2026-06-13T00:00:00+00:00")
        self.git("merge", "-q", "--allow-unrelated-histories", "--no-ff", self.signal,
                 "-m", "Merge Signal v1.0\n\nLayer: upgrade\nUpstream: signalapp/Signal-Android v1.0",
                 env_date="2026-06-14T00:00:00+00:00")
        self.base = self.git("rev-parse", "HEAD").strip()

    def tearDown(self):
        self.tmp.cleanup()

    def git(self, *args, env_date=None):
        env = dict(self.env)
        if env_date:
            env.update(GIT_AUTHOR_DATE=env_date, GIT_COMMITTER_DATE=env_date)
        return subprocess.run(["git", *args], cwd=self.repo, env=env, check=True,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True).stdout

    def write(self, path, text):
        target = self.repo / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text)

    def read(self, path):
        return (self.repo / path).read_text()

    def commit(self, message, date):
        self.git("add", "-A")
        self.git("commit", "-qm", message, env_date=date)

    def edit_lines(self, path, line_numbers):
        lines = self.read(path).splitlines(keepends=True)
        for number in line_numbers:
            lines[number] = f"collie {number}\n"
        self.write(path, "".join(lines))

    def run_check(self, reasons="", max_hunks=2, min_commits=3):
        out = io.StringIO()
        cwd = os.getcwd()
        os.chdir(self.repo)
        try:
            with patch.dict(os.environ, {"GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1"}):
                ok = hotspots.check(self.base, "HEAD", reasons, days=180, min_commits=min_commits,
                                    max_hunks=max_hunks, out=out)
        finally:
            os.chdir(cwd)
        return ok, out.getvalue()

    def test_scattered_edits_to_busy_file_fail_and_name_the_file(self):
        self.edit_lines(BUSY, [2, 10, 20])
        self.commit("Scatter edits", "2026-06-15T00:00:00+00:00")
        ok, output = self.run_check()
        self.assertFalse(ok, output)
        self.assertTrue(output.startswith("Implementation review required for 1 file."))
        self.assertIn(f"{BUSY}: 3 hunks, 3 replaced", output)
        self.assertLess(output.index("one shared hook"), output.index("--head HEAD"))
        self.assertLess(output.index("--head HEAD"), output.index("Hotspot: "))
        self.assertIn(f"Hotspot: {BUSY}", output)
        self.assertIn("FAIL: Busy upstream files", output)

    def test_one_large_replacement_requires_a_real_reason(self):
        self.edit_lines(BUSY, range(9))
        self.commit("At limit", "2026-06-15T00:00:00+00:00")
        self.assertTrue(self.run_check()[0])
        self.edit_lines(BUSY, [9])
        self.commit("Over limit", "2026-06-16T00:00:00+00:00")
        ok, output = self.run_check()
        self.assertFalse(ok, output)
        self.assertIn("1 hunk, 10 replaced", output)
        self.assertFalse(self.run_check(output)[0])
        self.assertTrue(self.run_check(comparison(BUSY))[0])

    def test_separate_insertions_and_deletions_are_not_replacements(self):
        self.write(BUSY, "".join(self.read(BUSY).splitlines(True)[12:]) +
                   "if (ready && allowed) run()\n// if (comment)\n" + "call()\n" * 12)
        self.commit("Move behavior", "2026-06-15T00:00:00+00:00")
        ok, output = self.run_check()
        self.assertTrue(ok, output)
        self.assertIn("2 hunks, 0 replaced, +14 inserted, -12 deleted, 1 decision", output)

    def test_last_signal_conflict_counts_even_when_churn_is_low(self):
        self.git("commit", "--amend", "-qm", "Merge Signal v1.0\n\nConflicts at merge time:\n"
                 f"- {QUIET} (both modified)\n\nLayer: upgrade\nUpstream: signalapp/Signal-Android v1.0")
        self.base = self.git("rev-parse", "HEAD").strip()
        self.edit_lines(QUIET, range(10))
        self.commit("Rewrite quiet file", "2026-06-15T00:00:00+00:00")
        ok, output = self.run_check()
        self.assertFalse(ok, output)
        self.assertIn("conflicted in last Signal merge", output)
        self.assertIn(f"Hotspot: {QUIET}", output)

    def test_edits_within_budget_quiet_files_and_generated_files_pass(self):
        self.edit_lines(BUSY, [2, 10])
        self.edit_lines(QUIET, [1, 8, 16, 24, 32])
        self.edit_lines(GENERATED, [1, 8, 16, 24, 32])
        self.commit("Small hook", "2026-06-15T00:00:00+00:00")
        ok, output = self.run_check()
        self.assertTrue(ok, output)
        self.assertIn(f"{QUIET}: 5 hunks", output)
        self.assertNotIn(GENERATED, output)

    def test_reason_in_description_accepts_full_path_or_file_name(self):
        self.edit_lines(BUSY, [2, 10, 20])
        self.commit("Scatter edits", "2026-06-15T00:00:00+00:00")
        for reasons in (comparison(BUSY), comparison("`Busy.kt`")):
            ok, output = self.run_check(reasons)
            self.assertTrue(ok, output)
            self.assertIn("over budget, comparison provided", output)

    def test_one_basename_cannot_excuse_two_files(self):
        rows = [hotspots.BusyFile(path, hotspots.Edit(1, 10, 0, 0, 0), 6, False)
                for path in ("a/Busy.kt", "b/Busy.kt")]
        with patch.object(hotspots, "busy_file_edits", return_value=("v1", rows)):
            ok, output = self.run_check(comparison("Busy.kt"))
        self.assertFalse(ok, output)
        for row in rows:
            self.assertIn(f"Hotspot: {row.path}", output)

    def test_short_reason_is_not_accepted(self):
        self.edit_lines(BUSY, [2, 10, 20])
        self.commit("Scatter edits", "2026-06-15T00:00:00+00:00")
        ok, output = self.run_check(f"Hotspot reason: {BUSY}: needed")
        self.assertFalse(ok, output)

    def test_window_is_anchored_to_the_signal_release_not_the_clock(self):
        self.edit_lines(BUSY, [2, 10, 20])
        self.commit("Scatter edits", "2026-06-15T00:00:00+00:00")
        out = io.StringIO()
        cwd = os.getcwd()
        os.chdir(self.repo)
        try:
            ok = hotspots.check(self.base, "HEAD", "", days=1, min_commits=3, max_hunks=2, out=out)
        finally:
            os.chdir(cwd)
        # A one-day window before the release holds only two of the three Signal changes.
        self.assertTrue(ok, out.getvalue())

    def test_range_that_merges_an_upstream_release_is_skipped(self):
        self.git("checkout", "-q", "-b", "next-signal", self.signal)
        self.edit_lines(BUSY, [2, 10, 20, 30])
        self.commit("Signal change 13", "2026-06-16T00:00:00+00:00")
        upstream = self.git("rev-parse", "HEAD").strip()
        self.git("checkout", "-q", "fork")
        self.git("merge", "-q", "--no-ff", upstream, "-m",
                 "Merge Signal v1.1\n\nLayer: upgrade\nUpstream: signalapp/Signal-Android v1.1",
                 env_date="2026-06-17T00:00:00+00:00")
        ok, output = self.run_check()
        self.assertTrue(ok, output)
        self.assertIn("SKIP: this range merges an upstream release", output)

    def test_comparison_requires_distinct_fields_and_evidence(self):
        block = comparison(BUSY)
        for incomplete in ("Hotspot reason: Busy.kt: this needs every call site changed",
                           block.split("Evidence:")[0], block.split("Evidence:")[0] + "Evidence: <cite a real test here>",
                           block.replace("A wrapper is simpler but loses rows after pagination.",
                                         "Apply the filter in the query before pagination.")):
            self.assertFalse(hotspots.compared_paths(incomplete))
        self.assertEqual(hotspots.compared_paths(block + "\n" + comparison(QUIET)), {BUSY, QUIET})

    def test_other_upstream_sources_allow_six_hunks_but_not_seven(self):
        self.edit_lines(QUIET, range(0, 12, 2))
        self.write("app/src/main/java/Collie.kt", "new code\n" * 50)
        self.commit("At quiet limit", "2026-06-15T00:00:00+00:00")
        ok, output = self.run_check()
        self.assertTrue(ok, output)
        self.assertNotIn("Collie.kt", output)
        self.edit_lines(QUIET, [12])
        self.commit("Above quiet limit", "2026-06-16T00:00:00+00:00")
        ok, output = self.run_check()
        self.assertFalse(ok, output)
        self.assertIn("best overall option", output)
        self.assertIn("Hotspot: " + QUIET, output)

    def test_other_upstream_sources_share_the_replacement_limit(self):
        self.edit_lines(QUIET, range(10))
        self.commit("Rewrite quiet file", "2026-06-15T00:00:00+00:00")
        self.assertFalse(self.run_check()[0])


if __name__ == "__main__":
    unittest.main()
