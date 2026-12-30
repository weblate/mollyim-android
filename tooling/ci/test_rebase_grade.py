"""Grade ceilings and reproducible, side-effect-free Git replay fixtures."""
from contextlib import redirect_stderr, redirect_stdout
import io
import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import fork_footprint as fp
import local_reverse_replay
import rebase_grade as grade
import backtest_rebase_grade as backtest


def row(**changes):
    return {**dict(path="A.kt", restored=False, generated=False, localization=False, hunks=1,
                   lines=2, replaced=0, deleted=0, churn=0, prior_conflicts=0, opaque=False,
                   copied=False, deleted_file=False, restoration=None, text_delta=None), **changes}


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
        import fork_grader_config as fg_config
        cfg = fg_config.load_config()
        self.assertTrue(cfg.is_localization("app/src/main/res/values-sv/strings2.xml"))
        self.assertTrue(cfg.is_localization("app/src/main/res/values/plurals.xml"))
        self.assertFalse(cfg.is_localization("app/src/main/res/values/colors.xml"))

    def test_restoration_is_not_new_debt(self):
        self.assertEqual(grade.grade_rows([row(restored=True, lines=1000, prior_conflicts=4)])["grade"], "S")
        self.assertEqual(grade.grade_rows([row(restored=True), row(prior_conflicts=2)])["grade"], "C")


    def test_localization_spread_is_not_called_a_rewrite(self):
        result = grade.grade_rows([row(localization=True, lines=10)] * 20)
        self.assertEqual((result["grade"], result["reasons"]), ("D", [grade.LOCALIZATION_SPREAD]))
        result = grade.grade_rows([row(localization=True, lines=10)] * 20 + [row()])
        self.assertEqual((result["grade"], result["reasons"]), ("D", [grade.COMBINED_SPREAD]))
        result = grade.grade_rows([row()] * 20)
        self.assertEqual((result["grade"], result["reasons"]), ("D", ["Broad integration surface or rewrite"]))

    def test_union_ignores_history_of_the_restored_lineage(self):
        rows = {"signal": [row(restored=True, prior_conflicts=2, churn=40)], "molly": [row(prior_conflicts=1)]}
        union = grade.combine_lineages(rows)
        self.assertEqual(grade.grade_rows(list(union.values()))["grade"], "B")
        self.assertEqual(grade.grade_rows(rows["molly"])["grade"], "B")
        rows["signal"][0]["restored"] = False
        self.assertEqual(grade.grade_rows(list(grade.combine_lineages(rows).values()))["grade"], "C")

    def test_convergence_needs_a_restoration_and_a_measured_reduction(self):
        for restored, delta, expected in ((True, (9, 4), True), (True, (4, 4), False), (True, (3, 8), False),
                                          (True, None, False), (False, (9, 4), False)):
            with self.subTest(restored=restored, delta=delta):
                rows = {"signal": [row(restored=restored)], "molly": [row(text_delta=delta)]}
                grade.credit_convergence(rows)
                self.assertEqual(rows["molly"][0]["restored"], expected)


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

    def lineage_file(self, signal, molly):
        """Give both upstreams their own version of one file and return the new fork base."""
        for branch, repository, content in (("signal", "signalapp/Signal-Android", signal),
                                            ("molly", "mollyim/mollyim-android", molly)):
            self.git("switch", branch)
            self.write("Seam.kt", content)
            self.commit(f"{branch} seam")
            self.git("switch", "main")
            self.git("merge", "--no-ff", "-X", "theirs", branch, "-m", f"{branch} release\n\nUpstream: {repository} v2")

    def test_restoring_signal_is_credited_only_if_molly_also_gets_closer(self):
        upstream = "".join(f"line {n}\n" for n in range(20))
        molly = upstream.replace("line 3\n", "molly 3\n")
        self.lineage_file(upstream, molly)
        self.write("Seam.kt", "".join(f"fork {n}\n" for n in range(20)))
        rewritten = self.commit("fork rewrite")
        self.write("Seam.kt", upstream)
        restored = self.commit("restore signal")
        result = grade.analyze(fp, rewritten, restored)
        self.assertEqual((result["grade"], result["restored"], result["paths"]), ("S", 1, 0))
        self.assertEqual({kind: rows[0]["restoration"] for kind, rows in result["rows"].items()},
                         {"signal": "exact", "molly": "converging"})
        # Dropping Molly's version for Signal's adds divergence from Molly.
        self.write("Seam.kt", molly)
        inherited = self.commit("molly version")
        self.write("Seam.kt", upstream)
        result = grade.analyze(fp, inherited, self.commit("signal version"))
        self.assertEqual(result["lineages"]["signal"]["grade"], "S")
        self.assertNotEqual(result["lineages"]["molly"]["grade"], "S")
        self.assertNotEqual(result["grade"], "S")

    def test_removing_one_of_several_fork_edits_is_credited_but_a_shorter_rewrite_is_not(self):
        lines = [f"line {n}\n" for n in range(20)]
        self.lineage_file("".join(lines), "".join(lines))
        self.write("Seam.kt", "".join(lines[:5] + ["hook a\n", "hook b\n"] + lines[5:15] + ["hook c\n"] + lines[15:]))
        hooked = self.commit("two hooks")
        self.write("Seam.kt", "".join(lines[:5] + ["hook a\n", "hook b\n"] + lines[5:]))
        result = grade.analyze(fp, hooked, self.commit("remove one hook"))
        self.assertEqual(result["grade"], "S")
        self.assertEqual(result["rows"]["signal"][0]["restoration"], "partial")
        self.write("Seam.kt", "".join(lines[:5] + ["hook ab\n"] + lines[5:]))
        result = grade.analyze(fp, hooked, self.commit("shorter rewrite"))
        self.assertNotEqual(result["grade"], "S")
        self.assertIsNone(result["rows"]["signal"][0]["restoration"])

    def test_mode_or_binary_changes_are_not_credited(self):
        self.write("A.kt", "one\nhook\ntwo\nthree\n")
        hooked = self.commit("hook")
        self.git("update-index", "--chmod=+x", "A.kt")
        self.git("commit", "-m", "mode")
        self.assertEqual(grade.analyze(fp, hooked, "HEAD")["grade"], "D")
        self.write("A.kt", "one\0two\n")
        self.assertEqual(grade.analyze(fp, hooked, self.commit("binary"))["grade"], "D")

    def test_confidence_reasons_are_reported(self):
        self.write("Own.kt", "class Own {}\n")
        head = self.commit("own")
        result = grade.analyze(fp, self.base, head)
        self.assertEqual(result["confidence_notes"], ["1 recorded Signal upgrade, 3 needed", "1 recorded Molly upgrade, 3 needed"])
        self.assertIn("- Confidence: low; 1 recorded Signal upgrade, 3 needed", "\n".join(grade.render(result)))
        self.git("switch", "-c", "ahead", self.base)
        self.write("Other.kt", "class Other {}\n")
        result = grade.analyze(fp, self.commit("target moved"), head)
        self.assertIn("branch is behind its target", result["confidence_notes"])
        with patch.object(grade, "MIN_CONFIDENT_UPGRADES", 1):
            self.assertEqual(grade.analyze(fp, self.base, head)["confidence"], "moderate")

    def test_shallow_history_says_how_to_recover(self):
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["git", "clone", "-q", "--depth=1", self.repo.as_uri(), tmp], check=True)
            with patch.object(fp, "REPO", Path(tmp)):
                result = grade.analyze(fp, "HEAD", "HEAD")
        self.assertEqual(result["grade"], "?")
        self.assertIn("git fetch --unshallow", result["reason"])

    def run_backtest(self, history):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            status = backtest.main(["--history", history])
        return status, [json.loads(line) for line in out.getvalue().splitlines()], err.getvalue()

    def test_backtest_fails_without_samples_or_with_a_failed_replay(self):
        status, results, errors = self.run_backtest(self.base)
        self.assertEqual((status, results), (1, []))
        self.assertIn("not a pass", errors)
        self.git("switch", "-c", "feature")
        self.write("B.kt", "fork\n")
        self.commit("feature")
        self.git("switch", "main")
        self.git("merge", "--no-ff", "feature", "-m", "Merge pull request #7 from fork/feature")
        self.git("switch", "signal")
        self.write("B.kt", "upstream\n")
        self.commit("signal v2")
        self.git("switch", "main")
        self.git("merge", "--no-ff", "-X", "ours", "signal", "-m", "Signal v2\n\nUpstream: signalapp/Signal-Android v2")
        status, results, errors = self.run_backtest("main")
        self.assertEqual(status, 0)
        self.assertEqual([(r["pr"], r["lineage"], r["added"]) for r in results], [(7, "signal", ["B.kt"])])
        self.assertIn('"added_conflicts": 1', errors)
        with patch.object(backtest, "replay", side_effect=ValueError("broken replay")):
            status, results, errors = self.run_backtest("main")
        self.assertEqual((status, results[0]["error"]), (1, "broken replay"))
        self.assertIn('"failed": 1', errors)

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
        bt, _ = backtest.replay(base, future)
        at, _ = backtest.replay(head, future)
        self.assertEqual(backtest.batch_conflict_regions(bt, {"A.kt", "missing"}), {"A.kt": backtest.conflict_regions(bt, "A.kt"), "missing": None})
        magnitude = backtest.conflict_magnitude(bt, at, before, after)["totals"]
        self.assertEqual((magnitude["new_paths"], magnitude["added_bodies"], magnitude["unknown_paths"]), (1, 1, 0))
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

    def test_reverse_replay_scopes_markers_and_keeps_modify_delete_separate(self):
        self.write("A.kt", "latest\ntwo\nthree\n")
        self.write("new.kt", "latest\n")
        self.write("B.kt", "latest\n")
        latest = self.commit("upstream update")
        self.write("A.kt", "fork\ntwo\nthree\n")
        self.write("new.kt", "fork\n")
        self.write("B.kt", "unselected\n")
        base = self.commit("fork edits")
        self.write("A.kt", "latest\ntwo\nthree\n")
        head = self.commit("restore one upstream line")
        result = local_reverse_replay.measure_window(
            self.repo, latest, self.base, base, head, ["A.kt", "new.kt"]
        )
        self.assertEqual(list(local_reverse_replay.report_lines(result["target_paths"])), [
            "A.kt: regions 1->0, body lines 2->0, largest block 2->0 lines",
            "new.kt: unmeasured conflict -> unmeasured conflict",
        ])
        self.assertEqual(self.git("rev-parse", "HEAD"), head)
        self.assertEqual(self.git("status", "--porcelain"), "")

    def test_reverse_replay_follows_selected_file_to_its_prior_name(self):
        context = "".join(f"unchanged line {i}\n" for i in range(10))
        self.write("old name.kt", "prior\n" + context)
        prior = self.commit("prior name")
        self.git("mv", "old name.kt", "new.kt")
        self.write("new.kt", "latest\n" + context)
        latest = self.commit("rename and edit upstream")
        self.write("new.kt", "local\n" + context)
        base = self.commit("fork edit")
        self.write("new.kt", "first\nsecond\n" + context)
        head = self.commit("expand fork edit")
        args = ["--base", base, "--head", head, "--latest", latest, "--prior", prior]
        for selection in ([], ["--paths", "new.kt"], ["--paths", "old name.kt"]):
            with self.subTest(selection=selection), redirect_stdout(io.StringIO()) as output:
                local_reverse_replay.main(args + selection)
                self.assertIn("old name.kt: regions 1->1, body lines 2->3", output.getvalue())

    def test_magnitude_counts_new_and_changed_regions_and_unknowns(self):
        from collections import Counter
        fixtures = {
            ("a", "shared"): Counter({b"old\n=======\nbase\n": 1}),
            ("b", "shared"): Counter({b"new\n=======\nbase\n": 1}),
            ("b", "new"): Counter({b"extra\n=======\nupstream\n": 2}),
            ("a", "opaque"): None, ("b", "opaque"): None,
            ("a", "removed"): Counter({b"old\n=======\nbase\n": 1}),
        }
        with (patch.object(grade, "batch_conflict_regions", side_effect=lambda _repo, tree, paths: {p: fixtures[(tree, p)] for p in paths}),
              patch.object(grade, "tree_entries", side_effect=lambda _fp, tree: {p: ("100644", tree + p) for t, p in fixtures if t == tree})):
            result = backtest.conflict_magnitude("a", "b", {"shared", "opaque", "removed"}, {"shared", "opaque", "new"})
        totals = result["totals"]
        self.assertEqual((totals["new_paths"], totals["removed_paths"], totals["shared_changed_same_count"]), (1, 1, 1))
        self.assertEqual((totals["added_bodies"], totals["removed_bodies"], totals["unknown_paths"]), (3, 2, 1))
        self.assertEqual((totals["added_body_lines"], totals["removed_body_lines"]), (6, 4))
        self.assertIsNone(next(r for r in result["paths"] if r["path"] == "opaque")["added_bodies"])

    def test_inherited_opaque_conflict_is_unchanged_unless_the_change_touches_it(self):
        self.git("switch", "signal")
        self.git("rm", "-q", "B.kt")
        future = self.commit("upstream deletion")
        self.git("switch", "main")
        self.write("B.kt", "fork\n")
        base = self.commit("fork edit of a file upstream later deletes")
        self.write("Own.kt", "class Own {}\n")
        unrelated = self.commit("unrelated change")
        self.write("B.kt", "fork again\n")
        touching = self.commit("change to the conflicted file")
        for head, outcome in ((unrelated, "unchanged"), (touching, "unknown")):
            (bt, before), (at, after) = backtest.replay(base, future), backtest.replay(head, future)
            result = backtest.conflict_magnitude(bt, at, before, after)
            self.assertEqual([(r["path"], r["outcome"]) for r in result["paths"]], [("B.kt", outcome)])
            self.assertEqual(result["totals"]["unknown_paths"], int(outcome == "unknown"))

    def test_inherited_file_directory_conflict_is_not_new(self):
        self.git("switch", "signal")
        self.write("clash/child.txt", "upstream\n")
        future = self.commit("upstream directory")
        self.git("switch", "main")
        self.write("clash", "fork\n")
        base = self.commit("fork file")
        self.write("Own.kt", "class Own {}\n")
        head = self.commit("unrelated change")
        before, after = backtest.replay_conflicts(base, future), backtest.replay_conflicts(head, future)
        self.assertEqual((before, after), ({"clash"}, {"clash"}))

    def test_outcome_table_counts_only_measured_added_work(self):
        def result(pr, upgrade="u1", lineage_grade="B", new=0, unknown=0, added=0, removed=0, overall="B",
                   evidence_status="full"):
            return {"pr": pr, "lineage": "signal", "upgrade": upgrade, "grade": overall, "lineage_grade": lineage_grade,
                    "evidence_status": evidence_status,
                    "magnitude": {"totals": {"new_paths": new, "unknown_paths": unknown},
                                  "paths": [{"added_body_lines": added, "removed_body_lines": removed},
                                            {"added_body_lines": None, "removed_body_lines": None}]}}
        results = [result(1), result(2, "u2", new=1, unknown=1), result(3, unknown=1), result(4, added=5, removed=2),
                   result(5, added=2, removed=5), result(6, lineage_grade="S"),
                   result(7, "u3", new=1, overall="?", evidence_status="recovered")]
        table = backtest.outcome_table(results, "abc")
        self.assertEqual(table["lineages"], {"signal": {"upgrades": 2, "grades": {
            "S": {"measured": 1, "more_work": 0, "unknown": 0},
            "B": {"measured": 4, "more_work": 2, "unknown": 1}}}})
        rows = [{**r, "added": [], "shared_regions_changed": [], "shared_regions_unknown": []} for r in results]
        summary = backtest.summarize(rows)
        self.assertEqual((summary["ungraded"], summary["by_lineage_grade"]["B"]["pairs"]), (1, 5))
        for bad in (results + [result(1)], [{**result(1), "error": "failed"}]):
            with self.assertRaises(ValueError):
                backtest.outcome_table(bad, "abc")

    def test_committed_outcomes_match_the_current_rubric(self):
        table = json.loads(Path(grade.__file__).with_name("rebase_outcomes.json").read_text(encoding="utf-8"))
        self.assertEqual(table["rubric"], grade.RUBRIC, "Replay past pull requests again after changing the rubric")
        self.assertEqual(set(table["lineages"]), {"signal", "molly"})

    def test_marker_parser_rejects_malformed_and_opaque(self):
        for body in (b"<<<<<<< left\nbody\n>>>>>>> right\n",
                     b"<<<<<<< left\nbody\n=======\nbody\n>>>>>>>> right\n", b"a\0b"):
            with patch.object(fp, "git", return_value=body):
                self.assertIsNone(backtest.conflict_regions("tree", "path"))

    def test_upgrade_resolution_receipt_distinguishes_adaptation(self):
        self.git("switch", "signal")
        self.write("A.kt", "upstream\ntwo\nthree\n")
        future = self.commit("upstream edit")
        self.git("switch", "main")
        self.write("A.kt", "fork\ntwo\nthree\n")
        parent = self.commit("fork edit")
        self.git("merge", "--no-ff", "-X", "ours", future, "-m", "signal upgrade")
        merge = self.git("rev-parse", "HEAD")
        # A conflicting merge accepted the fork version. The auto tree has markers.
        result = backtest.integration_resolution({"parent": parent, "upstream_parent": future, "commit": merge})
        self.assertEqual(result["auto_conflicts"], ["A.kt"])
        self.assertEqual(result["resolution_paths"], ["A.kt"])
        self.assertEqual(result["adaptation_paths"], [])

    def test_partial_signal_is_graded_but_not_awarded_exact_s(self):
        with patch.object(fp, "latest_upstreams", return_value={"signal": self.git("rev-parse", "signal")}):
            result = grade.analyze(fp, self.base, self.base)
        self.assertEqual((result["grade"], result["estimated_grade"], result["evidence_status"]),
                         ("?", "A", "recovered"))
        self.assertEqual(result["lineages"]["signal"]["grade"], "S")
        self.assertNotIn("molly", result["lineages"])
        self.assertIn("~A", "\n".join(grade.render(result)))

    def test_recovered_release_must_be_reachable_and_unambiguous(self):
        from dataclasses import replace
        import fork_grader_config as fg_config
        import rebase_baselines as baselines
        signal, molly = self.git("rev-parse", "signal"), self.git("rev-parse", "molly")
        pins = {"signal": (("v1", signal), ("future", molly))}
        self.assertEqual(
            baselines.recover(fp, signal, "signal", pins, fork_bases=(), repository="signalapp/Signal-Android")["upstream_parent"],
            signal,
        )
        self.assertIsNone(
            baselines.recover(fp, self.base, "signal", pins, fork_bases=(), repository="signalapp/Signal-Android")
        )
        # A tagged snapshot is not the same as an explicit integration receipt.
        base_cfg = fg_config.load_config()
        cfg = replace(base_cfg, upstreams={
            "signal": replace(base_cfg.upstreams["signal"], pins=(fg_config.UpstreamPin("v1", signal),), fork_bases=frozenset()),
            "molly": replace(base_cfg.upstreams["molly"], pins=(), fork_bases=frozenset()),
        })
        result = grade.analyze(fp, signal, signal, config=cfg)
        self.assertEqual(result["grade"], "?")
        self.assertEqual(result["baseline_evidence"]["signal"]["source"], "reachable_release")

    def test_vendored_hashes(self):
        import verify_vendored
        config_path = Path(grade.__file__).with_name("fork_grader.toml")
        self.assertEqual(verify_vendored.verify(config_path), [])

    def test_comment_reports_the_track_record_only_when_it_applies(self):
        self.write("A.kt", "one\nhook\ntwo\nthree\n")
        result = grade.analyze(fp, self.base, self.commit("hook"))
        table = {"rubric": grade.RUBRIC, "lineages": {
            "signal": {"upgrades": 5, "grades": {"A+": {"measured": 40, "more_work": 3, "unknown": 1}}},
            "molly": {"upgrades": 1, "grades": {"A+": {"measured": 2, "more_work": 0, "unknown": 0}}}}}
        path = self.repo / "outcomes.json"
        with patch.object(grade, "OUTCOMES_PATH", path):
            path.write_text(json.dumps(table))
            text = "\n".join(grade.render(result, lambda x: x))
            self.assertIn("3 of 40 earlier PRs graded A+ added conflict work at the next upgrade (5 upgrades checked)", text)
            self.assertIn("Molly track record: too few earlier PRs graded A+ to compare (2)", text)
            self.assertIn("- Signal v1: **A+** · Molly v1: **A+**.", text)
            self.assertIn("- A.kt (**A+**): 1 edit, ", text)
            self.assertNotIn("Suggestion", text)
            self.assertNotIn("track record", "\n".join(grade.render({**result, "evidence_status": "partial"})))
            path.write_text(json.dumps({**table, "rubric": "older"}))
            self.assertNotIn("track record", "\n".join(grade.render(result)))
            for broken in ("broken", json.dumps(table).replace("40", "1e309")):
                path.write_text(broken)
                with redirect_stderr(io.StringIO()):
                    text = "\n".join(grade.render(result, lambda x: x))
                self.assertIn("Rebase burden: A+", text)
                self.assertNotIn("track record", text)

    def test_upgrade_comment_prints_a_command_for_exactly_its_own_merges(self):
        for name in ("signal", "molly"):
            self.git("switch", name)
            self.write(f"{name}2.kt", "new\n")
            self.commit(name)
            self.git("switch", "main")
            repository = {"signal": "signalapp/Signal-Android", "molly": "mollyim/mollyim-android"}[name]
            self.git("merge", "--no-ff", name, "-m", f"{name} release\n\nUpstream: {repository} v2")
        reason = grade.analyze(fp, self.base, "HEAD")["reason"]
        command = reason.split("`")[1].split()
        self.assertEqual(command[:2], ["python3", "tooling/ci/backtest_rebase_grade.py"])
        out = io.StringIO()
        with redirect_stdout(out):
            self.assertEqual(backtest.main(command[2:]), 0)
        merges = [json.loads(line)["merge"] for line in out.getvalue().splitlines()]
        self.assertEqual({(m["kind"], m["ref"]) for m in merges}, {("signal", "v2"), ("molly", "v2")})

    def test_missing_lineage_is_unknown(self):
        result = grade.analyze(fp, "signal", "signal")
        self.assertEqual(result["grade"], "?")


if __name__ == "__main__":
    unittest.main()
