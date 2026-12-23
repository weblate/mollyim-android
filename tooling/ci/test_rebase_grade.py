"""Grade ceilings and reproducible, side-effect-free Git replay fixtures."""
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import fork_footprint as fp
import rebase_grade as grade
import backtest_rebase_grade as backtest


def row(**changes):
    return {**dict(path="A.kt", restored=False, generated=False, localization=False, hunks=1,
                   lines=2, replaced=0, deleted=0, churn=0, prior_conflicts=0, opaque=False,
                   copied=False, deleted_file=False), **changes}


class GradeCeilings(unittest.TestCase):
    def test_strict_ceiling_not_average(self):
        self.assertEqual(grade.grade_rows([])["grade"], "S")
        self.assertEqual(grade.grade_rows([row()])["grade"], "A+")
        self.assertEqual(grade.grade_rows([row(churn=6)])["grade"], "B")
        self.assertEqual(grade.grade_rows([row(prior_conflicts=2)])["grade"], "C")
        self.assertEqual(grade.grade_rows([row(opaque=True)])["grade"], "D")
        self.assertEqual(grade.grade_rows([row(lines=600)])["grade"], "F")
        self.assertEqual(grade.grade_rows([row(lines=600)] + [row(restored=True)] * 100)["grade"], "F")

    def test_breadth_and_generated(self):
        self.assertEqual(grade.grade_rows([row()] * 10)["grade"], "C")
        self.assertEqual(grade.grade_rows([row(generated=True)], generated=1)["grade"], "A+")
        self.assertEqual(grade.grade_rows([row(localization=True, lines=700)])["grade"], "C")
        self.assertEqual(grade.grade_rows([row(localization=True, hunks=50, lines=700)])["grade"], "D")
        self.assertEqual(grade.grade_rows([], owned_runtime=1)["grade"], "A+")
        self.assertEqual(grade.grade_rows([row(copied=True)])["grade"], "C")
        self.assertEqual(grade.grade_rows([row(deleted_file=True)])["grade"], "D")

    def test_numbered_upstream_string_files_are_localization(self):
        self.assertTrue(grade.LOCALIZATION_PATH.search("app/src/main/res/values-sv/strings2.xml"))
        self.assertTrue(grade.LOCALIZATION_PATH.search("app/src/main/res/values/plurals.xml"))
        self.assertFalse(grade.LOCALIZATION_PATH.search("app/src/main/res/values/colors.xml"))

    def test_restoration_is_not_new_debt(self):
        self.assertEqual(grade.grade_rows([row(restored=True, lines=1000, prior_conflicts=4)])["grade"], "S")
        self.assertEqual(grade.grade_rows([row(restored=True), row(prior_conflicts=2)])["grade"], "C")


class GitFixture(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.repo = Path(self.tmp.name)
        self.addCleanup(patch.stopall)
        patch.object(fp, "REPO", self.repo).start()
        patch.object(grade.hot, "REPO_DIR", self.repo).start()
        self.git("init", "-b", "main")
        self.git("config", "user.name", "Fixture")
        self.git("config", "user.email", "fixture@example.invalid")
        self.write("A.kt", "one\ntwo\nthree\n")
        self.write("B.kt", "original\n")
        self.commit("common")
        root = self.git("rev-parse", "HEAD")
        self.git("switch", "-c", "signal")
        self.write("Signal.kt", "class Signal {}\n")
        self.commit("signal")
        self.git("switch", "main")
        self.git("merge", "--no-ff", "signal", "-m", "Signal release\n\nUpstream: signalapp/Signal-Android v1")
        self.git("switch", "-c", "molly", root)
        self.write("Molly.kt", "class Molly {}\n")
        self.commit("molly")
        self.git("switch", "main")
        self.git("merge", "--no-ff", "molly", "-m", "Molly release\n\nUpstream: mollyim/mollyim-android v1")
        self.base = self.git("rev-parse", "HEAD")

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.repo, stderr=subprocess.PIPE).decode().strip()

    def write(self, path, content):
        p = self.repo / path
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content)

    def commit(self, message):
        self.git("add", ".")
        self.git("commit", "-m", message)
        return self.git("rev-parse", "HEAD")

    def test_real_lineages_and_exact_restore(self):
        self.write("A.kt", "one\nnew\ntwo\nthree\n")
        modified = self.commit("hook")
        result = grade.analyze(fp, self.base, modified)
        self.assertEqual(result["grade"], "A+")
        self.assertEqual(result["lineages"]["signal"]["grade"], "A+")
        self.assertEqual(result["lineages"]["molly"]["grade"], "A+")
        self.write("A.kt", "one\ntwo\nthree\n")
        restored = self.commit("restore")
        result = grade.analyze(fp, modified, restored)
        self.assertEqual(result["grade"], "S")
        self.assertEqual(result["debt"]["signal"], {"before": 1, "after": 0, "before_text_lines": 1, "after_text_lines": 0})

    def test_lineages_are_distinct_and_exact_copy_not_s(self):
        self.write("Molly.kt", "class Molly {\n  fun hook() {}\n}\n")
        result = grade.analyze(fp, self.base, self.commit("molly-only hook"))
        self.assertEqual(result["lineages"]["signal"]["grade"], "S")
        self.assertNotEqual(result["lineages"]["molly"]["grade"], "S")
        self.write("NewSignal.kt", "class Signal {}\n")
        result = grade.analyze(fp, self.base, self.commit("copy"))
        self.assertIn(result["grade"], ("C", "D", "F"))

    def test_replay_distinguishes_inherited_from_added_conflict(self):
        self.git("switch", "-c", "future", "signal")
        self.write("A.kt", "future\ntwo\nthree\n")
        self.write("B.kt", "future\n")
        future = self.commit("upstream further edits")
        self.git("switch", "main")
        self.write("A.kt", "existing\ntwo\nthree\n")
        base = self.commit("existing fork divergence")
        self.write("B.kt", "new fork change\n")
        head = self.commit("new fork divergence")
        before = backtest.replay_conflicts(base, future)
        after = backtest.replay_conflicts(head, future)
        self.assertEqual(backtest.compare(before, after), {"added": ["B.kt"], "removed": [], "shared_unresolved": ["A.kt"]})
        self.assertEqual(backtest.compare(after, before)["removed"], ["B.kt"])
        self.assertEqual(backtest.replay_conflicts(self.base, future), set())
        self.write("A.kt", "another existing change\ntwo\nthree\n")
        changed = self.commit("worsened existing region")
        before_tree, _ = backtest.replay(base, future)
        after_tree, _ = backtest.replay(changed, future)
        self.assertEqual(backtest.shared_region_outcomes(before_tree, after_tree, ["A.kt"]),
                         {"shared_regions_changed": ["A.kt"], "shared_regions_more": [], "shared_regions_unknown": []})
        self.assertEqual(self.git("rev-parse", "HEAD"), changed)
        self.assertEqual(self.git("status", "--porcelain"), "")

    def test_missing_lineage_is_unknown(self):
        result = grade.analyze(fp, "signal", "signal")
        self.assertEqual(result["grade"], "?")


if __name__ == "__main__":
    unittest.main()
