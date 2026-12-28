"""Focused unit tests for dispatch_fork_footprint.py."""

import contextlib
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError


CI_DIR = Path(__file__).resolve().parent
if str(CI_DIR) not in sys.path:
    sys.path.insert(0, str(CI_DIR))

SCRIPT = CI_DIR / "dispatch_fork_footprint.py"
spec = importlib.util.spec_from_file_location("dispatch_fork_footprint", SCRIPT)
df = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = df
spec.loader.exec_module(df)


BASE_SHA = "b" * 40
HEAD_SHA = "a" * 40
OTHER_BASE_SHA = "c" * 40
OTHER_HEAD_SHA = "d" * 40


class MockResponse(io.BytesIO):
    def __init__(self, payload, headers=None, status=200):
        super().__init__(json.dumps(payload).encode("utf-8"))
        self.headers = headers or {}
        self.status = status

    def getcode(self):
        return self.status

    def __enter__(self):
        return self

    def __exit__(self, *args):
        self.close()


def make_pr(number=42, state="open", repo="owner/repo", base_sha=BASE_SHA, head_sha=HEAD_SHA):
    return {
        "number": number,
        "state": state,
        "base": {"sha": base_sha, "repo": {"full_name": repo}},
        "head": {"sha": head_sha, "repo": {"full_name": "fork/repo"}},
    }


def make_report(cfg, base_sha=BASE_SHA, head_sha=HEAD_SHA, grade="A+"):
    return f"{cfg.comment_marker}\n## Rebase burden: {grade} (advisory)\nBase: `{base_sha}` · Head: `{head_sha}`\n"


class DispatchForkFootprintTests(unittest.TestCase):
    def setUp(self):
        self.cfg = df.fp.get_config()

    def test_pr_number_validation(self):
        self.assertIsNone(df.parse_pr_number(""))
        self.assertEqual(df.parse_pr_number("1"), 1)
        self.assertEqual(df.parse_pr_number("671"), 671)
        for bad in ("0", "01", "-1", "12/comments", " 12", "12 ", "12\n", "abc", "1.5"):
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    df.parse_pr_number(bad)

    def test_bool_flag_and_repository_validation(self):
        self.assertFalse(df.parse_bool_flag(""))
        self.assertFalse(df.parse_bool_flag("false"))
        self.assertFalse(df.parse_bool_flag("FALSE"))
        self.assertTrue(df.parse_bool_flag("true"))
        self.assertTrue(df.parse_bool_flag("True"))
        for bad in ("1", "0", "yes", "no", " true", "true\n"):
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    df.parse_bool_flag(bad)

        self.assertEqual(df.validate_repository("0cwa/collieim-android"), "0cwa/collieim-android")
        for bad in ("", "owner", "owner/repo/extra", "owner/repo?x=1", "owner/repo\n", "bad_owner/repo"):
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    df.validate_repository(bad)

    def test_single_pr_mode_open_closed_and_mismatched_base_repo(self):
        with patch.object(df.fp, "urlopen", return_value=MockResponse(make_pr(number=42))):
            pr = df.fetch_single_pr("owner/repo", 42, "tok", self.cfg)
        self.assertEqual(pr, {"number": 42, "base_sha": BASE_SHA, "head_sha": HEAD_SHA})

        with patch.object(df.fp, "urlopen", return_value=MockResponse(make_pr(number=42, state="closed"))):
            with self.assertRaisesRegex(ValueError, "not open"):
                df.fetch_single_pr("owner/repo", 42, "tok", self.cfg)

        with patch.object(df.fp, "urlopen", return_value=MockResponse(make_pr(number=42, repo="other/repo"))):
            with self.assertRaisesRegex(ValueError, "base repository"):
                df.fetch_single_pr("owner/repo", 42, "tok", self.cfg)

        with patch.object(df.fp, "urlopen", return_value=MockResponse(make_pr(number=43))):
            with self.assertRaisesRegex(ValueError, "mismatch"):
                df.fetch_single_pr("owner/repo", 42, "tok", self.cfg)

    def test_fetch_open_prs_uses_created_asc_order_and_checks_origin_and_caps(self):
        responses = [
            MockResponse(
                [make_pr(number=1), make_pr(number=2)],
                headers={"Link": '<https://api.github.com/repos/owner/repo/pulls?page=2>; rel="next"'},
            ),
            MockResponse([make_pr(number=2), make_pr(number=3)]),
        ]
        with patch.object(df.fp, "urlopen", side_effect=responses) as mocked:
            prs = df.fetch_open_prs("owner/repo", "tok", self.cfg)
        self.assertEqual([pr["number"] for pr in prs], [1, 2, 3])
        self.assertEqual(mocked.call_count, 2)
        first_url = mocked.call_args_list[0].args[0].full_url
        self.assertIn("sort=created&direction=asc", first_url)

        bad_link = [
            MockResponse(
                [make_pr(number=1)],
                headers={"Link": '<https://attacker.invalid/pulls?page=2>; rel="next"'},
            )
        ]
        with patch.object(df.fp, "urlopen", side_effect=bad_link):
            with self.assertRaisesRegex(ValueError, "left api.github.com"):
                df.fetch_open_prs("owner/repo", "tok", self.cfg)

        capped_pages = [
            MockResponse(
                [make_pr(number=1)],
                headers={"Link": '<https://api.github.com/repos/owner/repo/pulls?page=2>; rel="next"'},
            )
        ]
        with patch.object(df.fp, "urlopen", side_effect=capped_pages):
            with self.assertRaisesRegex(ValueError, "pagination capped"):
                df.fetch_open_prs("owner/repo", "tok", self.cfg, max_pages=1)

        capped_prs = [
            MockResponse(
                [make_pr(number=1), make_pr(number=2)],
                headers={"Link": '<https://api.github.com/repos/owner/repo/pulls?page=2>; rel="next"'},
            )
        ]
        with patch.object(df.fp, "urlopen", side_effect=capped_prs):
            with self.assertRaisesRegex(ValueError, "capped at 2"):
                df.fetch_open_prs("owner/repo", "tok", self.cfg, max_prs=2)

        # Graceful truncation records reason and returns the capped PRs instead of blocking the whole run.
        truncation = {}
        capped_prs_graceful = [
            MockResponse(
                [make_pr(number=1), make_pr(number=2)],
                headers={"Link": '<https://api.github.com/repos/owner/repo/pulls?page=2>; rel="next"'},
            )
        ]
        with patch.object(df.fp, "urlopen", side_effect=capped_prs_graceful):
            prs = df.fetch_open_prs("owner/repo", "tok", self.cfg, max_prs=2, truncation=truncation)
        self.assertEqual([pr["number"] for pr in prs], [1, 2])
        self.assertIn("capped at 2", truncation.get("reason", ""))

    def test_only_missing_or_stale_comment_matching(self):
        marker = self.cfg.comment_marker
        fresh_body = f"{marker}\nBase: `{BASE_SHA}` · Head: `{HEAD_SHA}`\n"
        bot_user = {"type": "Bot", "login": "github-actions[bot]"}

        with patch.object(
            df.fp,
            "urlopen",
            return_value=MockResponse([{"body": fresh_body, "user": bot_user}]),
        ):
            self.assertTrue(df.has_fresh_comment("owner/repo", 10, BASE_SHA, HEAD_SHA, "tok", self.cfg))

        for label, comments in (
            ("missing", []),
            ("stale_base", [{"body": f"{marker}\nBase: `{OTHER_BASE_SHA}` · Head: `{HEAD_SHA}`", "user": bot_user}]),
            ("stale_head", [{"body": f"{marker}\nBase: `{BASE_SHA}` · Head: `{OTHER_HEAD_SHA}`", "user": bot_user}]),
            ("other_bot", [{"body": fresh_body, "user": {"type": "Bot", "login": "other[bot]"}}]),
            ("human_user", [{"body": fresh_body, "user": {"type": "User", "login": "github-actions[bot]"}}]),
        ):
            with self.subTest(label=label):
                with patch.object(df.fp, "urlopen", return_value=MockResponse(comments)):
                    self.assertFalse(
                        df.has_fresh_comment("owner/repo", 10, BASE_SHA, HEAD_SHA, "tok", self.cfg)
                    )

        # First matching bot comment wins even if a second fresh comment exists later.
        two_comments = [
            {"body": f"{marker}\nBase: `{OTHER_BASE_SHA}` · Head: `{HEAD_SHA}`", "user": bot_user},
            {"body": fresh_body, "user": bot_user},
        ]
        with patch.object(df.fp, "urlopen", return_value=MockResponse(two_comments)):
            self.assertFalse(df.has_fresh_comment("owner/repo", 10, BASE_SHA, HEAD_SHA, "tok", self.cfg))

        # Rejects pagination leaving api.github.com and enforces comment page cap.
        with patch.object(
            df.fp,
            "urlopen",
            return_value=MockResponse(
                [], headers={"Link": '<https://evil.example/comments?page=2>; rel="next"'}
            ),
        ):
            with self.assertRaisesRegex(ValueError, "left api.github.com"):
                df.has_fresh_comment("owner/repo", 10, BASE_SHA, HEAD_SHA, "tok", self.cfg)

        with patch.object(
            df.fp,
            "urlopen",
            return_value=MockResponse(
                [],
                headers={"Link": '<https://api.github.com/repos/owner/repo/issues/10/comments?page=2>; rel="next"'},
            ),
        ):
            with self.assertRaisesRegex(ValueError, "pagination"):
                df.has_fresh_comment("owner/repo", 10, BASE_SHA, HEAD_SHA, "tok", self.cfg, max_pages=1)

    def test_fetch_pr_commits_strips_tokens_uses_safe_flags_and_detects_moved_head(self):
        calls = []

        def fake_run(cmd, **kwargs):
            calls.append((cmd, kwargs))
            if cmd[5:7] == ["cat-file", "-e"]:
                return subprocess.CompletedProcess(cmd, 0, "", "")
            if cmd[5:7] == ["rev-parse", "--verify"]:
                return subprocess.CompletedProcess(cmd, 0, HEAD_SHA + "\n", "")
            return subprocess.CompletedProcess(cmd, 0, "", "")

        with patch.dict(
            "os.environ",
            {"GITHUB_TOKEN": "secret-tok", "GH_TOKEN": "secret-gh"},
            clear=False,
        ), patch.object(df.subprocess, "run", side_effect=fake_run):
            ready, reason = df.fetch_pr_commits(671, BASE_SHA, HEAD_SHA)
        self.assertTrue(ready)
        self.assertEqual(reason, "")
        for _, kwargs in calls:
            self.assertNotIn("GITHUB_TOKEN", kwargs["env"])
            self.assertNotIn("GH_TOKEN", kwargs["env"])
        fetch_calls = [c for c, _ in calls if "fetch" in c]
        self.assertEqual(len(fetch_calls), 1)
        self.assertEqual(
            fetch_calls[0][:9],
            [
                "git",
                "-c",
                "core.hooksPath=/dev/null",
                "-c",
                "core.fsmonitor=false",
                "fetch",
                "--no-tags",
                "--no-recurse-submodules",
                "origin",
            ],
        )
        self.assertEqual(fetch_calls[0][9], "refs/pull/671/head")

        # Missing base commit (stacked PR case) triggers explicit base fetch.
        calls.clear()
        base_checks = 0

        def fake_run_stacked(cmd, **kwargs):
            nonlocal base_checks
            calls.append((cmd, kwargs))
            if cmd[5:7] == ["cat-file", "-e"] and cmd[7] == f"{BASE_SHA}^{{commit}}":
                base_checks += 1
                return subprocess.CompletedProcess(cmd, 1 if base_checks == 1 else 0, "", "")
            if cmd[5:7] == ["cat-file", "-e"]:
                return subprocess.CompletedProcess(cmd, 0, "", "")
            if cmd[5:7] == ["rev-parse", "--verify"]:
                return subprocess.CompletedProcess(cmd, 0, HEAD_SHA + "\n", "")
            return subprocess.CompletedProcess(cmd, 0, "", "")

        with patch.object(df.subprocess, "run", side_effect=fake_run_stacked):
            ready, reason = df.fetch_pr_commits(671, BASE_SHA, HEAD_SHA)
        self.assertTrue(ready)
        fetch_calls = [c for c, _ in calls if "fetch" in c]
        self.assertEqual([c[9] for c in fetch_calls], [BASE_SHA, "refs/pull/671/head"])

        # Concurrent PR move detected when FETCH_HEAD != head_sha.
        def fake_run_moved(cmd, **kwargs):
            if cmd[5:7] == ["cat-file", "-e"]:
                return subprocess.CompletedProcess(cmd, 0, "", "")
            if cmd[5:7] == ["rev-parse", "--verify"]:
                return subprocess.CompletedProcess(cmd, 0, OTHER_HEAD_SHA + "\n", "")
            return subprocess.CompletedProcess(cmd, 0, "", "")

        with patch.object(df.subprocess, "run", side_effect=fake_run_moved):
            ready, reason = df.fetch_pr_commits(671, BASE_SHA, HEAD_SHA)
        self.assertFalse(ready)
        self.assertEqual(reason, "skipped (PR moved during fetch)")

    def test_run_pr_report_strips_tokens_and_omits_post_comment(self):
        captured = []
        report = make_report(self.cfg)

        def fake_run(cmd, **kwargs):
            captured.append((cmd, kwargs))
            return subprocess.CompletedProcess(cmd, 0, report, "")

        with patch.dict(
            "os.environ",
            {
                "GITHUB_TOKEN": "secret-tok",
                "GH_TOKEN": "secret-gh",
                "GITHUB_STEP_SUMMARY": "/tmp/should-not-pass",
                "PR_NUMBER": "999",
                "GITHUB_PR_NUMBER": "999",
            },
            clear=False,
        ), patch.object(df.subprocess, "run", side_effect=fake_run):
            out = df.run_pr_report(BASE_SHA, HEAD_SHA, self.cfg)

        self.assertEqual(out["status"], "ready")
        self.assertEqual(out["grade"], "A+")
        self.assertEqual(out["report_bytes"], report.encode("utf-8"))
        cmd, kwargs = captured[0]
        self.assertEqual(
            cmd[1:],
            [str(df.FORK_FOOTPRINT_SCRIPT), "pr-report", "--base", BASE_SHA, "--head", HEAD_SHA],
        )
        self.assertNotIn("--post-comment", cmd)
        self.assertFalse(kwargs["shell"])
        for forbidden in ("GITHUB_TOKEN", "GH_TOKEN", "GITHUB_STEP_SUMMARY", "PR_NUMBER", "GITHUB_PR_NUMBER"):
            self.assertNotIn(forbidden, kwargs["env"])

        with patch.object(
            df.subprocess,
            "run",
            return_value=subprocess.CompletedProcess([], 2, "", "boom"),
        ):
            out = df.run_pr_report(BASE_SHA, HEAD_SHA, self.cfg)
        self.assertEqual(out["status"], "error")
        self.assertIn("boom", out["note"])

    def test_process_pr_bulk_refreshes_live_pr_before_skip_and_handles_closed(self):
        stale_pr = {"number": 55, "base_sha": BASE_SHA, "head_sha": HEAD_SHA}
        moved_live = {"number": 55, "base_sha": OTHER_BASE_SHA, "head_sha": OTHER_HEAD_SHA, "state": "open"}
        closed_live = {"number": 55, "base_sha": BASE_SHA, "head_sha": HEAD_SHA, "state": "closed"}

        with tempfile.TemporaryDirectory() as tmp:
            report_dir = Path(tmp) / "reports"
            # Live refresh detects moved base/head BEFORE only_missing_or_stale check.
            with patch.object(df, "fetch_single_pr", return_value=moved_live) as refetch, \
                    patch.object(df, "has_fresh_comment", return_value=False) as fresh_check, \
                    patch.object(df, "fetch_pr_commits", return_value=(True, "")) as fetch_commits, \
                    patch.object(
                        df,
                        "run_pr_report",
                        return_value={
                            "status": "ready",
                            "grade": "A",
                            "note": "",
                            "report_bytes": make_report(self.cfg, OTHER_BASE_SHA, OTHER_HEAD_SHA, "A").encode("utf-8"),
                        },
                    ):
                row = df.process_pr(
                    stale_pr,
                    "owner/repo",
                    "tok",
                    self.cfg,
                    only_missing_or_stale=True,
                    report_dir=report_dir,
                    refresh_live=True,
                )
            refetch.assert_called_once()
            fresh_check.assert_called_once_with(
                "owner/repo",
                55,
                OTHER_BASE_SHA,
                OTHER_HEAD_SHA,
                "tok",
                self.cfg,
                deadline=None,
                rate_limit=None,
            )
            fetch_commits.assert_called_once_with(55, OTHER_BASE_SHA, OTHER_HEAD_SHA, deadline=None)
            self.assertEqual(row["status"], "ready")
            self.assertEqual(row["base_sha"], OTHER_BASE_SHA)
            self.assertEqual(row["head_sha"], OTHER_HEAD_SHA)
            self.assertTrue((report_dir / "pr-55.md").is_file())

            # Closed PR during bulk refresh is skipped cleanly (not an error).
            with patch.object(df, "fetch_single_pr", return_value=closed_live):
                closed_row = df.process_pr(
                    stale_pr,
                    "owner/repo",
                    "tok",
                    self.cfg,
                    only_missing_or_stale=True,
                    report_dir=report_dir,
                    refresh_live=True,
                )
            self.assertEqual(closed_row["status"], "skipped (PR closed)")

    def test_sanitize_note_neutralizes_workflow_commands_and_legacy_commands(self):
        note = df.sanitize_note("::error::forged ##[error]legacy\nsecond\tline" + "x" * 300)
        self.assertNotIn("\n", note)
        self.assertNotIn("\t", note)
        self.assertNotIn("::error::", note)
        self.assertNotIn("##[", note)
        self.assertLessEqual(len(note), df.MAX_DETAIL_CHARS)

    def test_grade_outputs_matrix_preserves_partial_success_and_writes_summary(self):
        prs = [
            {"number": 1, "base_sha": BASE_SHA, "head_sha": HEAD_SHA},
            {"number": 2, "base_sha": BASE_SHA, "head_sha": HEAD_SHA},
        ]
        report2 = make_report(self.cfg, grade="B").encode("utf-8")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report_dir = root / "reports"
            summary_path = root / "summary.md"
            output_path = root / "github_output"
            env = {
                "GITHUB_TOKEN": "tok",
                "GITHUB_REPOSITORY": "owner/repo",
                "GITHUB_STEP_SUMMARY": str(summary_path),
                "GITHUB_OUTPUT": str(output_path),
                "INPUT_PR_NUMBER": "",
                "INPUT_ONLY_MISSING_OR_STALE": "false",
            }
            stdout = io.StringIO()
            with patch.dict("os.environ", env, clear=False), \
                    patch.object(df, "fetch_open_prs", return_value=prs), \
                    patch.object(df, "fetch_single_pr", side_effect=[
                        {**prs[0], "state": "open"},
                        {**prs[1], "state": "open"},
                    ]), \
                    patch.object(
                        df,
                        "fetch_pr_commits",
                        side_effect=[
                            subprocess.CalledProcessError(128, "git", stderr="::error::bad ##[warning]ref\nfatal"),
                            (True, ""),
                        ],
                    ), \
                    patch.object(
                        df,
                        "run_pr_report",
                        return_value={"status": "ready", "grade": "B", "note": "", "report_bytes": report2},
                    ), \
                    contextlib.redirect_stdout(stdout):
                code = df.main(["grade", "--report-dir", str(report_dir)])

            # Exit 0 when GITHUB_OUTPUT is set so workflow publishes valid reports before dispatch-status fails.
            self.assertEqual(code, 0)
            outputs = dict(line.split("=", 1) for line in output_path.read_text(encoding="utf-8").splitlines())
            self.assertEqual(outputs["has_reports"], "true")
            self.assertEqual(outputs["had_errors"], "true")
            self.assertEqual(
                json.loads(outputs["reports_matrix"]),
                [{"pr_number": "2", "base_sha": BASE_SHA, "head_sha": HEAD_SHA}],
            )
            self.assertFalse((report_dir / "pr-1.md").exists())
            self.assertEqual((report_dir / "pr-2.md").read_bytes(), report2)
            summary = summary_path.read_text(encoding="utf-8")
            self.assertIn("Total: 2 · Ready: 1 · Skipped: 0 · Errors: 1", summary)
            self.assertIn("| #1 |", summary)
            self.assertIn("| #2 |", summary)
            self.assertIn("| B | ready |", summary)
            self.assertNotIn("::error::", summary + stdout.getvalue())
            self.assertNotIn("##[", summary + stdout.getvalue())
            self.assertNotIn("tok", summary + stdout.getvalue())

    def test_grade_batch_deadline_marks_remaining_prs_and_emits_outputs(self):
        prs = [
            {"number": 1, "base_sha": BASE_SHA, "head_sha": HEAD_SHA},
            {"number": 2, "base_sha": BASE_SHA, "head_sha": HEAD_SHA},
            {"number": 3, "base_sha": BASE_SHA, "head_sha": HEAD_SHA},
        ]
        report1 = make_report(self.cfg, grade="A").encode("utf-8")
        # Return 100 for deadline setup and PR #1 checks, then 120 to exceed a 10s deadline before PR #2.
        clock = iter([100.0, 100.0, 101.0, 120.0])
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report_dir = root / "reports"
            summary_path = root / "summary.md"
            output_path = root / "github_output"
            env = {
                "GITHUB_TOKEN": "tok",
                "GITHUB_REPOSITORY": "owner/repo",
                "GITHUB_STEP_SUMMARY": str(summary_path),
                "GITHUB_OUTPUT": str(output_path),
            }
            with patch.dict("os.environ", env, clear=False), \
                    patch.object(df.time, "monotonic", side_effect=lambda: next(clock, 120.0)), \
                    patch.object(df, "fetch_open_prs", return_value=prs), \
                    patch.object(df, "fetch_single_pr", return_value={**prs[0], "state": "open"}), \
                    patch.object(df, "fetch_pr_commits", return_value=(True, "")), \
                    patch.object(
                        df,
                        "run_pr_report",
                        return_value={"status": "ready", "grade": "A", "note": "", "report_bytes": report1},
                    ):
                code = df.main(["grade", "--report-dir", str(report_dir), "--deadline-seconds", "10"])

            self.assertEqual(code, 0)
            outputs = dict(line.split("=", 1) for line in output_path.read_text(encoding="utf-8").splitlines())
            self.assertEqual(outputs["has_reports"], "true")
            self.assertEqual(outputs["had_errors"], "true")
            self.assertEqual(
                json.loads(outputs["reports_matrix"]),
                [{"pr_number": "1", "base_sha": BASE_SHA, "head_sha": HEAD_SHA}],
            )
            summary = summary_path.read_text(encoding="utf-8")
            self.assertIn("Total: 3 · Ready: 1 · Skipped: 0 · Errors: 2", summary)
            self.assertEqual(summary.count("batch time budget exceeded"), 2)

    def test_grade_local_cli_exits_1_on_errors_without_github_output(self):
        prs = [{"number": 9, "base_sha": BASE_SHA, "head_sha": HEAD_SHA}]
        with tempfile.TemporaryDirectory() as tmp:
            env = {"GITHUB_TOKEN": "tok", "GITHUB_REPOSITORY": "owner/repo"}
            with patch.dict("os.environ", env, clear=False), \
                    patch.dict("os.environ", {"GITHUB_OUTPUT": ""}, clear=False), \
                    patch.object(df, "fetch_open_prs", return_value=prs), \
                    patch.object(df, "fetch_single_pr", return_value={**prs[0], "state": "open"}), \
                    patch.object(df, "fetch_pr_commits", side_effect=subprocess.TimeoutExpired(["git"], 120)):
                code = df.main(["grade", "--report-dir", str(Path(tmp) / "reports")])
        self.assertEqual(code, 1)

    def test_post_requires_open_state_on_both_pre_list_and_pre_write_checks(self):
        report = make_report(self.cfg)
        with tempfile.TemporaryDirectory() as tmp:
            report_dir = Path(tmp) / "reports"
            report_dir.mkdir()
            (report_dir / "pr-42.md").write_text(report, encoding="utf-8")

            # Case 1: PR closes before the pre-list check.
            requests = []

            def closed_first(req, timeout):
                requests.append(req)
                return MockResponse(make_pr(number=42, state="closed"))

            with patch.object(df.fp, "urlopen", side_effect=closed_first):
                status, _ = df.post_report_for_pr(
                    report_dir, "owner/repo", 42, BASE_SHA, HEAD_SHA, "tok", self.cfg, only_missing_or_stale=False
                )
            self.assertEqual(status, "skipped (PR closed)")
            self.assertEqual([r.get_method() for r in requests], ["GET"])

            # Case 2: PR closes between comment lookup and write.
            requests.clear()
            pr_reads = 0

            def closed_before_write(req, timeout):
                nonlocal pr_reads
                requests.append(req)
                if "/pulls/" in req.full_url:
                    pr_reads += 1
                    state = "open" if pr_reads == 1 else "closed"
                    return MockResponse(make_pr(number=42, state=state))
                return MockResponse([])

            with patch.object(df.fp, "urlopen", side_effect=closed_before_write):
                status, _ = df.post_report_for_pr(
                    report_dir, "owner/repo", 42, BASE_SHA, HEAD_SHA, "tok", self.cfg, only_missing_or_stale=False
                )
            self.assertEqual(status, "skipped (PR closed)")
            self.assertEqual([r.get_method() for r in requests], ["GET", "GET", "GET"])

    def test_post_rejects_symlink_oversized_wrong_sha_and_missing_marker_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report_dir = root / "reports"
            report_dir.mkdir()
            outside = root / "outside.md"
            outside.write_text(make_report(self.cfg), encoding="utf-8")

            # Symlink report file.
            link = report_dir / "pr-42.md"
            link.symlink_to(outside)
            with self.assertRaisesRegex(ValueError, "symlink"):
                df.read_report_file(report_dir, 42, BASE_SHA, HEAD_SHA, self.cfg)
            link.unlink()

            # Symlink report directory.
            dir_link = root / "dir-link"
            dir_link.symlink_to(report_dir)
            with self.assertRaisesRegex(ValueError, "symlink"):
                df.read_report_file(dir_link, 42, BASE_SHA, HEAD_SHA, self.cfg)

            # Oversized report file.
            (report_dir / "pr-42.md").write_bytes(b"x" * (df.fp.MAX_COMMENT_BYTES + 1))
            with self.assertRaisesRegex(ValueError, "size limit"):
                df.read_report_file(report_dir, 42, BASE_SHA, HEAD_SHA, self.cfg)

            # Wrong SHA.
            (report_dir / "pr-42.md").write_text(make_report(self.cfg, base_sha=OTHER_BASE_SHA), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "SHA"):
                df.read_report_file(report_dir, 42, BASE_SHA, HEAD_SHA, self.cfg)

            # Missing marker.
            (report_dir / "pr-42.md").write_text(f"Base: `{BASE_SHA}` · Head: `{HEAD_SHA}`\n", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "marker"):
                df.read_report_file(report_dir, 42, BASE_SHA, HEAD_SHA, self.cfg)

    def test_post_patch_post_idempotent_skip_and_403_fails(self):
        report = make_report(self.cfg)
        bot_user = {"type": "Bot", "login": "github-actions[bot]"}
        with tempfile.TemporaryDirectory() as tmp:
            report_dir = Path(tmp) / "reports"
            report_dir.mkdir()
            (report_dir / "pr-42.md").write_text(report, encoding="utf-8")

            # PATCH existing bot comment.
            requests = []

            def read_patch_flow(req, timeout):
                requests.append(req)
                if "/pulls/" in req.full_url:
                    return MockResponse(make_pr(number=42))
                return MockResponse([{"id": 99, "body": f"{self.cfg.comment_marker}\nold", "user": bot_user}])

            def write_patch_flow(req, timeout):
                requests.append(req)
                return MockResponse({"id": 99}, status=200)

            with patch.object(df.fp, "urlopen", side_effect=read_patch_flow), \
                    patch.object(df, "write_urlopen", side_effect=write_patch_flow):
                status, _ = df.post_report_for_pr(
                    report_dir, "owner/repo", 42, BASE_SHA, HEAD_SHA, "tok", self.cfg, only_missing_or_stale=False
                )
            self.assertEqual(status, "updated")
            self.assertEqual([r.get_method() for r in requests], ["GET", "GET", "GET", "PATCH"])
            self.assertTrue(requests[-1].full_url.endswith("/issues/comments/99"))

            # Idempotent skip when only_missing_or_stale=True, existing comment matches SHAs, and live PR still matches.
            requests.clear()

            def fresh_flow(req, timeout):
                requests.append(req)
                if "/pulls/" in req.full_url:
                    return MockResponse(make_pr(number=42))
                return MockResponse([{"id": 99, "body": report, "user": bot_user}])

            with patch.object(df.fp, "urlopen", side_effect=fresh_flow):
                status, _ = df.post_report_for_pr(
                    report_dir, "owner/repo", 42, BASE_SHA, HEAD_SHA, "tok", self.cfg, only_missing_or_stale=True
                )
            self.assertEqual(status, "skipped (up to date)")
            self.assertEqual([r.get_method() for r in requests], ["GET", "GET", "GET"])

            # POST new comment when none exists.
            requests.clear()

            def read_create_flow(req, timeout):
                requests.append(req)
                if "/pulls/" in req.full_url:
                    return MockResponse(make_pr(number=42))
                return MockResponse([])

            def write_create_flow(req, timeout):
                requests.append(req)
                return MockResponse({"id": 100}, status=201)

            with patch.object(df.fp, "urlopen", side_effect=read_create_flow), \
                    patch.object(df, "write_urlopen", side_effect=write_create_flow):
                status, _ = df.post_report_for_pr(
                    report_dir, "owner/repo", 42, BASE_SHA, HEAD_SHA, "tok", self.cfg, only_missing_or_stale=False
                )
            self.assertEqual(status, "created")
            self.assertEqual([r.get_method() for r in requests], ["GET", "GET", "GET", "POST"])
            self.assertTrue(requests[-1].full_url.endswith("/issues/42/comments"))

            # HTTP 403 must NOT be swallowed.
            def read_forbidden_flow(req, timeout):
                if "/pulls/" in req.full_url:
                    return MockResponse(make_pr(number=42))
                return MockResponse([])

            def write_forbidden_flow(req, timeout):
                raise HTTPError(req.full_url, 403, "Forbidden", {}, None)

            stderr = io.StringIO()
            env = {
                "GITHUB_TOKEN": "tok",
                "GITHUB_REPOSITORY": "owner/repo",
                "PR_NUMBER": "42",
                "BASE_SHA": BASE_SHA,
                "HEAD_SHA": HEAD_SHA,
                "INPUT_ONLY_MISSING_OR_STALE": "false",
            }
            with patch.dict("os.environ", env, clear=False), \
                    patch.object(df.fp, "urlopen", side_effect=read_forbidden_flow), \
                    patch.object(df, "write_urlopen", side_effect=write_forbidden_flow), \
                    contextlib.redirect_stderr(stderr):
                code = df.main(["post", "--report-dir", str(report_dir)])
            self.assertNotEqual(code, 0)
            self.assertIn("403", stderr.getvalue())

    def test_pagination_recomputes_remaining_deadline_before_every_page(self):
        # Advance clock past deadline between page 1 and page 2 of fetch_open_prs.
        clock_prs = iter([100.0, 111.0])
        pages_prs = [
            MockResponse(
                [make_pr(number=1)],
                headers={"Link": '<https://api.github.com/repos/owner/repo/pulls?page=2>; rel="next"'},
            ),
            MockResponse([make_pr(number=2)]),
        ]
        with patch.object(df.time, "monotonic", side_effect=lambda: next(clock_prs, 111.0)), \
                patch.object(df.fp, "urlopen", side_effect=pages_prs) as mocked:
            with self.assertRaisesRegex(TimeoutError, "batch time budget exceeded"):
                df.fetch_open_prs("owner/repo", "tok", self.cfg, deadline=110.0)
        self.assertEqual(mocked.call_count, 1)

        # Advance clock past deadline between page 1 and page 2 of find_bot_comment.
        clock_comments = iter([100.0, 111.0])
        pages_comments = [
            MockResponse(
                [],
                headers={"Link": '<https://api.github.com/repos/owner/repo/issues/10/comments?page=2>; rel="next"'},
            ),
            MockResponse([]),
        ]
        with patch.object(df.time, "monotonic", side_effect=lambda: next(clock_comments, 111.0)), \
                patch.object(df.fp, "urlopen", side_effect=pages_comments) as mocked:
            with self.assertRaisesRegex(TimeoutError, "batch time budget exceeded"):
                df.find_bot_comment("owner/repo", 10, "tok", self.cfg, deadline=110.0)
        self.assertEqual(mocked.call_count, 1)

        # cmd_grade enforces deadline during discovery and returns exit 2 cleanly.
        stderr = io.StringIO()
        env = {"GITHUB_TOKEN": "tok", "GITHUB_REPOSITORY": "owner/repo"}
        with patch.dict("os.environ", env, clear=False), \
                patch.object(df, "fetch_open_prs", side_effect=TimeoutError("batch time budget exceeded")) as mocked_open, \
                contextlib.redirect_stderr(stderr):
            code = df.main(["grade", "--report-dir", "/tmp/unused", "--deadline-seconds", "10"])
        self.assertEqual(code, 2)
        self.assertIn("batch time budget exceeded", stderr.getvalue())
        self.assertIsNotNone(mocked_open.call_args.kwargs.get("deadline"))

    def test_process_pr_rechecks_live_state_and_shas_after_freshness_match(self):
        pr = {"number": 55, "base_sha": BASE_SHA, "head_sha": HEAD_SHA}
        open_initial = {"number": 55, "base_sha": BASE_SHA, "head_sha": HEAD_SHA, "state": "open"}
        moved_after = {"number": 55, "base_sha": BASE_SHA, "head_sha": OTHER_HEAD_SHA, "state": "open"}
        closed_after = {"number": 55, "base_sha": BASE_SHA, "head_sha": HEAD_SHA, "state": "closed"}

        with tempfile.TemporaryDirectory() as tmp:
            report_dir = Path(tmp) / "reports"
            # Case 1: head moves during has_fresh_comment -> grades new revision instead of skipping.
            with patch.object(df, "fetch_single_pr", side_effect=[open_initial, moved_after]) as refetch, \
                    patch.object(df, "has_fresh_comment", return_value=True), \
                    patch.object(df, "fetch_pr_commits", return_value=(True, "")) as fetch_commits, \
                    patch.object(
                        df,
                        "run_pr_report",
                        return_value={
                            "status": "ready",
                            "grade": "A",
                            "note": "",
                            "report_bytes": make_report(self.cfg, BASE_SHA, OTHER_HEAD_SHA, "A").encode("utf-8"),
                        },
                    ):
                row = df.process_pr(
                    pr,
                    "owner/repo",
                    "tok",
                    self.cfg,
                    only_missing_or_stale=True,
                    report_dir=report_dir,
                    refresh_live=True,
                )
            self.assertEqual(refetch.call_count, 2)
            fetch_commits.assert_called_once_with(55, BASE_SHA, OTHER_HEAD_SHA, deadline=None)
            self.assertEqual(row["status"], "ready")
            self.assertEqual(row["head_sha"], OTHER_HEAD_SHA)

            # Case 2: PR closes during has_fresh_comment -> skipped (PR closed).
            with patch.object(df, "fetch_single_pr", side_effect=[open_initial, closed_after]), \
                    patch.object(df, "has_fresh_comment", return_value=True), \
                    patch.object(df, "fetch_pr_commits") as fetch_commits:
                row = df.process_pr(
                    pr,
                    "owner/repo",
                    "tok",
                    self.cfg,
                    only_missing_or_stale=True,
                    report_dir=report_dir,
                    refresh_live=True,
                )
            fetch_commits.assert_not_called()
            self.assertEqual(row["status"], "skipped (PR closed)")

            # Case 3: still open and unchanged -> skipped (up to date).
            with patch.object(df, "fetch_single_pr", side_effect=[open_initial, open_initial]), \
                    patch.object(df, "has_fresh_comment", return_value=True), \
                    patch.object(df, "fetch_pr_commits") as fetch_commits:
                row = df.process_pr(
                    pr,
                    "owner/repo",
                    "tok",
                    self.cfg,
                    only_missing_or_stale=True,
                    report_dir=report_dir,
                    refresh_live=True,
                )
            fetch_commits.assert_not_called()
            self.assertEqual(row["status"], "skipped (up to date)")

    def test_post_rechecks_live_state_and_shas_after_freshness_match(self):
        report = make_report(self.cfg)
        bot_user = {"type": "Bot", "login": "github-actions[bot]"}
        with tempfile.TemporaryDirectory() as tmp:
            report_dir = Path(tmp) / "reports"
            report_dir.mkdir()
            (report_dir / "pr-42.md").write_text(report, encoding="utf-8")

            for second_pr, expected_status in (
                (make_pr(number=42, head_sha=OTHER_HEAD_SHA), "skipped (PR revision changed)"),
                (make_pr(number=42, state="closed"), "skipped (PR closed)"),
            ):
                with self.subTest(expected_status=expected_status):
                    pr_reads = 0

                    def flow(req, timeout):
                        nonlocal pr_reads
                        if "/pulls/" in req.full_url:
                            pr_reads += 1
                            return MockResponse(make_pr(number=42) if pr_reads == 1 else second_pr)
                        return MockResponse([{"id": 99, "body": report, "user": bot_user}])

                    with patch.object(df.fp, "urlopen", side_effect=flow):
                        status, _ = df.post_report_for_pr(
                            report_dir,
                            "owner/repo",
                            42,
                            BASE_SHA,
                            HEAD_SHA,
                            "tok",
                            self.cfg,
                            only_missing_or_stale=True,
                        )
                    self.assertEqual(status, expected_status)
                    self.assertEqual(pr_reads, 2)

    def test_rate_limit_budget_and_low_remaining_pauses_remaining_prs(self):
        self.assertEqual(df.MAX_OPEN_PRS, 1000)
        self.assertEqual(df.MAX_REPORTS_PER_RUN, 100)
        self.assertEqual(df.MIN_RATE_LIMIT_REMAINING, 50)
        self.assertEqual(df.DEFAULT_BATCH_DEADLINE_SECONDS, 20 * 60)

        state = {"remaining": 100}
        df._record_rate_limit({"X-RateLimit-Remaining": "-1"}, state)
        df._record_rate_limit({"X-RateLimit-Remaining": "4²"}, state)
        self.assertEqual(state["remaining"], 100)
        df._record_rate_limit({"X-RateLimit-Remaining": "49"}, state)
        self.assertEqual(state["remaining"], 49)

        prs = [
            {"number": i, "base_sha": BASE_SHA, "head_sha": HEAD_SHA}
            for i in range(1, 6)
        ]
        report_bytes = make_report(self.cfg, grade="A").encode("utf-8")

        # 70 remaining reserves 50 + (len(matrix)+1)*6: allows 3 queued reports (50+18=68 <= 70),
        # then pauses PRs 4-5 because 50 + 4*6 = 74 > 70 so queued comment jobs keep budget.
        def open_with_tight_limit(req, timeout):
            pr_num = int(req.full_url.rsplit("/", 1)[-1])
            return MockResponse(make_pr(number=pr_num), headers={"X-RateLimit-Remaining": "70"})

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report_dir = root / "reports"
            summary_path = root / "summary.md"
            output_path = root / "github_output"
            env = {
                "GITHUB_TOKEN": "tok",
                "GITHUB_REPOSITORY": "owner/repo",
                "GITHUB_STEP_SUMMARY": str(summary_path),
                "GITHUB_OUTPUT": str(output_path),
            }
            with patch.dict("os.environ", env, clear=False), \
                    patch.object(df, "fetch_open_prs", return_value=prs), \
                    patch.object(df.fp, "urlopen", side_effect=open_with_tight_limit), \
                    patch.object(df, "fetch_pr_commits", return_value=(True, "")), \
                    patch.object(
                        df,
                        "run_pr_report",
                        side_effect=lambda *a, **kw: {"status": "ready", "grade": "A", "note": "", "report_bytes": report_bytes},
                    ):
                code = df.main(["grade", "--report-dir", str(report_dir)])

            self.assertEqual(code, 0)
            outputs = dict(line.split("=", 1) for line in output_path.read_text(encoding="utf-8").splitlines())
            self.assertEqual(outputs["has_reports"], "true")
            self.assertEqual(outputs["had_errors"], "true")
            self.assertEqual(
                [item["pr_number"] for item in json.loads(outputs["reports_matrix"])],
                ["1", "2", "3"],
            )
            summary = summary_path.read_text(encoding="utf-8")
            self.assertIn("Total: 5 · Ready: 3 · Skipped: 0 · Errors: 2", summary)
            self.assertEqual(
                summary.count("GitHub API rate-limit budget low; re-run with only_missing_or_stale=true after reset"),
                2,
            )

    def test_report_cap_allows_stale_only_rerun_to_reach_later_prs(self):
        prs = [
            {"number": 1, "base_sha": BASE_SHA, "head_sha": HEAD_SHA},
            {"number": 2, "base_sha": BASE_SHA, "head_sha": HEAD_SHA},
            {"number": 3, "base_sha": BASE_SHA, "head_sha": HEAD_SHA},
        ]
        report_bytes = make_report(self.cfg, grade="A").encode("utf-8")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report_dir = root / "reports"
            output_path = root / "github_output"
            summary_path = root / "summary.md"
            env = {
                "GITHUB_TOKEN": "tok",
                "GITHUB_REPOSITORY": "owner/repo",
                "GITHUB_STEP_SUMMARY": str(summary_path),
                "GITHUB_OUTPUT": str(output_path),
            }
            # PR 1 is already up to date (skipped), PR 2 hits report cap (1), PR 3 is deferred to next rerun.
            with patch.dict("os.environ", env, clear=False), \
                    patch.object(df, "MAX_REPORTS_PER_RUN", 1), \
                    patch.object(df, "fetch_open_prs", return_value=prs), \
                    patch.object(
                        df,
                        "process_pr",
                        side_effect=[
                            {"number": 1, "base_sha": BASE_SHA, "head_sha": HEAD_SHA, "grade": "?", "status": "skipped (up to date)", "note": ""},
                            {"number": 2, "base_sha": BASE_SHA, "head_sha": HEAD_SHA, "grade": "A", "status": "ready", "note": ""},
                        ],
                    ):
                code = df.main(["grade", "--report-dir", str(report_dir), "--only-missing-or-stale", "true"])

            self.assertEqual(code, 0)
            outputs = dict(line.split("=", 1) for line in output_path.read_text(encoding="utf-8").splitlines())
            self.assertEqual(outputs["has_reports"], "true")
            self.assertEqual(outputs["had_errors"], "true")
            self.assertEqual([item["pr_number"] for item in json.loads(outputs["reports_matrix"])], ["2"])
            self.assertIn("per-run report cap (1) reached", summary_path.read_text(encoding="utf-8"))

    def test_write_rejects_redirects_and_validates_status_and_payload(self):
        handler = df._NoRedirectHandler()
        post_req = df.Request("https://api.github.com/repos/owner/repo/issues/42/comments", method="POST")
        for code in (301, 302):
            with self.subTest(redirect_code=code):
                self.assertIsNone(
                    handler.redirect_request(post_req, None, code, "Redirect", {}, "https://api.github.com/other")
                )

        report = make_report(self.cfg)
        bot_user = {"type": "Bot", "login": "github-actions[bot]"}
        with tempfile.TemporaryDirectory() as tmp:
            report_dir = Path(tmp) / "reports"
            report_dir.mkdir()
            (report_dir / "pr-42.md").write_text(report, encoding="utf-8")

            # POST returning 200 + list fails validation.
            with patch.object(
                df.fp,
                "urlopen",
                side_effect=lambda req, timeout: MockResponse(make_pr(number=42) if "/pulls/" in req.full_url else []),
            ), patch.object(df, "write_urlopen", return_value=MockResponse([], status=200)):
                with self.assertRaisesRegex(RuntimeError, "unexpected GitHub comment POST response \\(status=200\\)"):
                    df.post_report_for_pr(
                        report_dir, "owner/repo", 42, BASE_SHA, HEAD_SHA, "tok", self.cfg, only_missing_or_stale=False
                    )

            # PATCH returning mismatched or non-integer id (e.g. float 99.0) fails validation.
            for bad_id in (100, 99.0):
                with self.subTest(bad_id=bad_id):
                    with patch.object(
                        df.fp,
                        "urlopen",
                        side_effect=lambda req, timeout: MockResponse(
                            make_pr(number=42)
                            if "/pulls/" in req.full_url
                            else [{"id": 99, "body": f"{self.cfg.comment_marker}\nold", "user": bot_user}]
                        ),
                    ), patch.object(df, "write_urlopen", return_value=MockResponse({"id": bad_id}, status=200)):
                        with self.assertRaisesRegex(RuntimeError, "unexpected GitHub comment PATCH response \\(status=200\\)"):
                            df.post_report_for_pr(
                                report_dir, "owner/repo", 42, BASE_SHA, HEAD_SHA, "tok", self.cfg, only_missing_or_stale=False
                            )

            # PATCH returning non-200 status fails validation and cmd_post exits 2 cleanly.
            stderr = io.StringIO()
            env = {
                "GITHUB_TOKEN": "tok",
                "GITHUB_REPOSITORY": "owner/repo",
                "PR_NUMBER": "42",
                "BASE_SHA": BASE_SHA,
                "HEAD_SHA": HEAD_SHA,
                "INPUT_ONLY_MISSING_OR_STALE": "false",
            }
            with patch.dict("os.environ", env, clear=False), \
                    patch.object(
                        df.fp,
                        "urlopen",
                        side_effect=lambda req, timeout: MockResponse(
                            make_pr(number=42)
                            if "/pulls/" in req.full_url
                            else [{"id": 99, "body": f"{self.cfg.comment_marker}\nold", "user": bot_user}]
                        ),
                    ), \
                    patch.object(df, "write_urlopen", return_value=MockResponse({"id": 99}, status=201)), \
                    contextlib.redirect_stderr(stderr):
                code = df.main(["post", "--report-dir", str(report_dir)])
            self.assertEqual(code, 2)
            self.assertIn("unexpected GitHub comment PATCH response (status=201)", stderr.getvalue())

    def test_dispatch_workflow_contract_and_isolation(self):
        root = CI_DIR.parent.parent
        workflow = (root / ".github/workflows/fork-footprint-dispatch.yml").read_text(encoding="utf-8")
        self.assertIn("name: Fork footprint dispatch", workflow)
        self.assertNotIn("pull_request_target", workflow)
        self.assertNotIn("workflow_run:", workflow)
        header, jobs = workflow.split("jobs:\n", 1)
        self.assertIn("  workflow_dispatch:", header)
        self.assertIn("      pr_number:", header)
        self.assertIn("      only_missing_or_stale:", header)
        self.assertIn("permissions:\n  contents: read", header)
        self.assertIn("cache-mode: none", header)
        self.assertNotIn("concurrency:", header)
        dispatch_block, comment_block = jobs.split("  dispatch-comment:\n", 1)
        self.assertIn("if: ${{ github.event_name == 'workflow_dispatch' }}", dispatch_block)
        self.assertIn("permissions:\n      contents: read\n      pull-requests: read", dispatch_block)
        self.assertNotIn("pull-requests: write", dispatch_block)
        self.assertIn("fetch-depth: 0", dispatch_block)
        self.assertIn("persist-credentials: false", dispatch_block)
        self.assertIn("ref: ${{ github.event.repository.default_branch }}", dispatch_block)
        self.assertIn("group: fork-footprint-dispatch\n", dispatch_block)
        self.assertIn("queue: max", dispatch_block)
        self.assertIn("upload_succeeded: ${{ steps.upload.outcome == 'success' && 'true' || 'false' }}", dispatch_block)
        self.assertIn("actions/setup-python@ece7cb06caefa5fff74198d8649806c4678c61a1", dispatch_block)
        self.assertIn("actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9", dispatch_block)
        self.assertIn("python3 tooling/ci/dispatch_fork_footprint.py grade --report-dir dispatch-reports", dispatch_block)
        self.assertIn("if: ${{ steps.grade.outputs.had_errors == 'true' }}", dispatch_block)
        self.assertNotIn("download-artifact", dispatch_block)
        self.assertNotIn("refs/pull/", dispatch_block)
        self.assertIn(
            "if: ${{ !cancelled() && github.event_name == 'workflow_dispatch' && (needs.dispatch.result == 'success' || needs.dispatch.result == 'failure') && needs.dispatch.outputs.upload_succeeded == 'true' }}",
            comment_block,
        )
        self.assertIn("permissions:\n      contents: read\n      pull-requests: write", comment_block)
        self.assertIn("fetch-depth: 1", comment_block)
        self.assertIn("persist-credentials: false", comment_block)
        self.assertIn("ref: ${{ github.event.repository.default_branch }}", comment_block)
        self.assertIn("fromJSON(needs.dispatch.outputs.reports_matrix || '[]')", comment_block)
        self.assertIn("group: fork-footprint-comment-pr-${{ matrix.pr_number }}", comment_block)
        self.assertIn("queue: max", comment_block)
        self.assertIn("actions/download-artifact@9000827ccba6bdab643e8b6fd33ac0654aef8333", comment_block)
        self.assertNotIn("run-id:", comment_block)
        self.assertIn("python3 tooling/ci/dispatch_fork_footprint.py post --report-dir dispatch-reports", comment_block)
        self.assertNotIn("git fetch", comment_block)
        self.assertNotIn("refs/pull/", comment_block)
        self.assertEqual(workflow.count("actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1"), 2)
        self.assertEqual(workflow.count("persist-credentials: false"), 2)
        in_run_block_indent = None
        for line in workflow.splitlines():
            stripped = line.strip()
            indent = len(line) - len(line.lstrip(" "))
            if in_run_block_indent is not None:
                if stripped and indent <= in_run_block_indent:
                    in_run_block_indent = None
                else:
                    self.assertNotIn("${{", line)
                    continue
            if stripped.startswith("run:"):
                self.assertNotIn("${{", line)
                value = stripped[len("run:"):].strip()
                if value.startswith(("|", ">")):
                    in_run_block_indent = indent

    def test_main_returns_2_on_invalid_input(self):
        stderr = io.StringIO()
        with patch.dict(
            "os.environ",
            {"GITHUB_TOKEN": "tok", "GITHUB_REPOSITORY": "owner/repo"},
            clear=False,
        ), contextlib.redirect_stderr(stderr):
            code = df.main(["grade", "--report-dir", "/tmp/unused", "--pr-number", "12/comments"])
        self.assertEqual(code, 2)
        self.assertIn("pr_number", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
