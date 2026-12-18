"""Verify pr.yml main-push Gradle profiling guard, exit-code preservation, and context capture."""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
import stat
import subprocess
from tempfile import TemporaryDirectory
from textwrap import dedent
import unittest


PR_WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/pr.yml"
TRUSTED_MAIN_APP_GATE = (
    "github.repository == '0cwa/collieim-android' && "
    "github.event_name == 'push' && "
    "github.ref == 'refs/heads/main' && "
    "startsWith(matrix.shard, 'app-')"
)


def extract_step_script(workflow: str, step_name: str) -> str:
    match = re.search(
        rf"(?ms)^      - name: {re.escape(step_name)}\n.*?^        run: \|\n((?:(?:^          [^\n]*|^)\n)+)",
        workflow,
    )
    assert match is not None, f"Missing script for step {step_name!r}"
    return dedent(match[1])


class PrWorkflowGradleProfileTests(unittest.TestCase):
    def setUp(self):
        self.workflow = PR_WORKFLOW.read_text(encoding="utf-8")

    def test_trusted_main_guard_and_existing_ci_contract_preserved(self):
        self.assertRegex(self.workflow, r"(?m)^  workflow_dispatch:\s*$")
        self.assertNotIn("inputs:", self.workflow.split("jobs:", 1)[0])
        for required_name in ("name: Unit tests", "name: Unsigned production build", "name: Security readiness"):
            self.assertIn(required_name, self.workflow)
        matrix = re.search(r"(?m)^\s+shard: (\$\{\{.*\}\})$", self.workflow)
        self.assertIsNotNone(matrix)
        routing = matrix.group(1)
        self.assertIn("fromJSON('[\"app-0\",\"app-1\",\"app-2\",\"app-3\",\"modules\"]')", routing)
        self.assertIn("github.event_name == 'pull_request'", routing)
        self.assertIn("github.event.pull_request.head.repo.full_name == '0cwa/collieim-android'", routing)
        self.assertIn("!github.event.pull_request.draft", routing)
        self.assertIn("github.event.action != 'edited' || github.event.changes.base.ref.from", routing)
        self.assertIn("fromJSON('[\"app-0\",\"app-1\",\"app-2\",\"app-3\"]')", routing)
        self.assertIn("cache-read-only: ${{ matrix.shard != 'app-0' && matrix.shard != 'modules' || github.ref != 'refs/heads/main' }}", self.workflow)
        self.assertIn("cache-cleanup: ${{ (matrix.shard == 'app-0' || matrix.shard == 'modules') && 'always' || 'on-success' }}", self.workflow)
        self.assertIn(f"PROFILE_GRADLE: ${{{{ {TRUSTED_MAIN_APP_GATE} && 'true' || 'false' }}}}", self.workflow)
        self.assertEqual(self.workflow.count(f"if: ${{{{ !cancelled() && {TRUSTED_MAIN_APP_GATE} }}}}"), 2)
        self.assertIn("name: gradle-profile-${{ matrix.shard }}-${{ github.run_id }}-${{ github.run_attempt }}", self.workflow)
        self.assertIn("retention-days: 7", self.workflow)
        self.assertIn("if-no-files-found: warn", self.workflow)
        self.assertEqual(self.workflow.count("continue-on-error: true"), 2)

    def test_run_unit_test_shard_preserves_exit_codes_and_profile_gate(self):
        script = extract_step_script(self.workflow, "Run unit test shard")
        with TemporaryDirectory() as directory:
            root = Path(directory)
            fake_home = root / "home"
            fake_home.mkdir()
            runner_temp = root / "runner-temp"
            runner_temp.mkdir()
            args_log = root / "args.txt"
            gradlew = root / "gradlew"
            gradlew.write_text(
                "#!/usr/bin/env bash\nprintf '%s\\n' \"$*\" > \"$ARGS_LOG\"\nexit \"${FAKE_EXIT_CODE:-0}\"\n",
                encoding="utf-8",
            )
            gradlew.chmod(gradlew.stat().st_mode | stat.S_IXUSR)

            def run_shard(
                shard: str,
                profile: str,
                fake_exit: int = 0,
                event: str = "push",
                ref: str = "refs/heads/main",
            ) -> subprocess.CompletedProcess[str]:
                timing = runner_temp / "gradle-profile-timing.json"
                if timing.exists():
                    timing.unlink()
                return subprocess.run(
                    ["bash", "-eo", "pipefail", "-c", script],
                    cwd=root,
                    text=True,
                    capture_output=True,
                    env={
                        **os.environ,
                        "HOME": str(fake_home),
                        "GITHUB_EVENT_NAME": event,
                        "GITHUB_REF": ref,
                        "SHARD": shard,
                        "PROFILE_GRADLE": profile,
                        "RUNNER_TEMP": str(runner_temp),
                        "ARGS_LOG": str(args_log),
                        "FAKE_EXIT_CODE": str(fake_exit),
                    },
                )

            build_cache = fake_home / ".gradle/caches/build-cache-1"
            build_cache.mkdir(parents=True)
            ok = run_shard("app-0", "true", fake_exit=0)
            self.assertEqual(ok.returncode, 0)
            self.assertFalse(build_cache.exists())
            args = args_log.read_text(encoding="utf-8")
            self.assertIn("--profile", args)
            self.assertIn("--build-cache", args)
            self.assertIn("--parallel", args)
            self.assertIn("--max-workers=2", args)
            self.assertIn("-PcollieAppTestShards=4", args)
            self.assertIn("-PcollieAppTestForks=2", args)
            self.assertIn("-PcollieAppTestMaxHeap=1536m", args)
            self.assertEqual(json.loads((runner_temp / "gradle-profile-timing.json").read_text())["exit_code"], 0)

            failed = run_shard("app-3", "true", fake_exit=1)
            self.assertEqual(failed.returncode, 1)
            args = args_log.read_text(encoding="utf-8")
            self.assertIn("-PcollieAppTestShard=3", args)
            self.assertIn("-PcollieAppTestShards=4", args)
            self.assertIn("--parallel", args)
            self.assertNotIn("--build-cache", args)
            self.assertEqual(json.loads((runner_temp / "gradle-profile-timing.json").read_text())["exit_code"], 1)

            build_cache.mkdir(parents=True, exist_ok=True)
            pr_run = run_shard("app-0", "false", fake_exit=0, event="pull_request", ref="refs/pull/1/merge")
            self.assertEqual(pr_run.returncode, 0)
            self.assertTrue(build_cache.exists())
            args = args_log.read_text(encoding="utf-8")
            self.assertNotIn("--profile", args)
            self.assertIn("--build-cache", args)
            self.assertIn("--parallel", args)
            self.assertIn("--max-workers=2", args)
            self.assertFalse((runner_temp / "gradle-profile-timing.json").exists())

            build_cache.mkdir(parents=True, exist_ok=True)
            modules = run_shard("modules", "true", fake_exit=0)
            self.assertEqual(modules.returncode, 0)
            self.assertFalse(build_cache.exists())
            args = args_log.read_text(encoding="utf-8")
            self.assertNotIn("--profile", args)
            self.assertIn("--parallel", args)
            self.assertIn("--max-workers=2", args)
            self.assertIn("--build-cache", args)

    def test_run_unit_test_shard_passes_only_when_the_failed_classes_pass_on_retry(self):
        script = extract_step_script(self.workflow, "Run unit test shard")
        with TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "home").mkdir()
            (root / "runner-temp").mkdir()
            gradlew = root / "gradlew"
            gradlew.write_text("#!/usr/bin/env bash\nexit 3\n", encoding="utf-8")
            gradlew.chmod(gradlew.stat().st_mode | stat.S_IXUSR)
            retry = root / "tooling/ci/retry_failed_unit_tests.py"
            retry.parent.mkdir(parents=True)
            calls = root / "retry-calls.txt"
            for profile in ("true", "false"):
                for retry_exit, expected in ((0, 0), (1, 3)):
                    retry.write_text(
                        f"import sys\nopen({str(calls)!r}, 'a').write(' '.join(sys.argv[1:]) + '\\n')\nsys.exit({retry_exit})\n",
                        encoding="utf-8",
                    )
                    result = subprocess.run(
                        ["bash", "-eo", "pipefail", "-c", script],
                        cwd=root, text=True, capture_output=True,
                        env={**os.environ, "HOME": str(root / "home"), "GITHUB_EVENT_NAME": "pull_request",
                             "GITHUB_REF": "refs/pull/1/merge", "SHARD": "app-1", "PROFILE_GRADLE": profile,
                             "RUNNER_TEMP": str(root / "runner-temp")},
                    )
                    self.assertEqual(result.returncode, expected, (profile, retry_exit, result.stderr))
            invocations = calls.read_text(encoding="utf-8").splitlines()
            self.assertEqual(len(invocations), 4)
            self.assertTrue(all(line.startswith("-- ./gradlew --no-daemon --continue ") for line in invocations))
            self.assertTrue(all("--profile" not in line for line in invocations))

    def test_collect_diagnostics_copies_native_profile_and_compact_context(self):
        script = extract_step_script(self.workflow, "Collect Gradle profile diagnostics")
        with TemporaryDirectory() as directory:
            root = Path(directory)
            runner_temp = root / "runner-temp"
            runner_temp.mkdir()
            (root / "build/ci").mkdir(parents=True)
            (root / "build/ci/source-commit.txt").write_text("0" * 40 + "\n", encoding="utf-8")
            (root / "build/ci/source-tree.txt").write_text("1" * 40 + "\n", encoding="utf-8")
            (runner_temp / "gradle-profile-timing.json").write_text(
                '{"started_epoch":100,"finished_epoch":220,"duration_seconds":120,"exit_code":0}\n',
                encoding="utf-8",
            )
            (root / "build/reports/profile/css").mkdir(parents=True)
            (root / "build/reports/profile/profile-2026-12-01.html").write_text("<html/>", encoding="utf-8")
            (root / "build/reports/profile/css/style.css").write_text("body{}", encoding="utf-8")
            (root / "build/reports/profile/escape.html").symlink_to(root / "build/ci/source-commit.txt")

            env = {
                **os.environ,
                "RUNNER_TEMP": str(runner_temp),
                "RUNNER_OS": "Linux",
                "RUNNER_ARCH": "X64",
                "GITHUB_REPOSITORY": "0cwa/collieim-android",
                "GITHUB_EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "GITHUB_RUN_ID": "46706611356",
                "GITHUB_RUN_ATTEMPT": "1",
                "GITHUB_JOB": "unit-test-shards",
                "SHARD": "app-0",
                "HOST_JNI_CACHE_HIT": "true",
                "ROBOLECTRIC_CACHE_HIT": "true",
                "ROBOLECTRIC_CACHE_MATCHED_KEY": "robolectric-jars-Linux-abc",
                "GRADLE_CACHE_READ_ONLY": "false",
                "GRADLE_CACHE_CLEANUP": "always",
            }
            res = subprocess.run(["bash", "-eo", "pipefail", "-c", script], cwd=root, text=True, capture_output=True, env=env)
            self.assertEqual(res.returncode, 0, res.stderr)
            ctx = json.loads((runner_temp / "gradle-profile/context.json").read_text(encoding="utf-8"))
            self.assertEqual(ctx["source_commit"], "0" * 40)
            self.assertEqual(ctx["source_tree"], "1" * 40)
            self.assertEqual(ctx["run_id"], "46706611356")
            self.assertEqual(ctx["run_attempt"], "1")
            self.assertEqual(ctx["shard"], "app-0")
            self.assertEqual(ctx["runner_os"], "Linux")
            self.assertEqual(ctx["gradle_timing"]["duration_seconds"], 120)
            self.assertEqual(ctx["cache"], {
                "host_jni_cache_hit": True,
                "robolectric_cache_hit": True,
                "robolectric_cache_matched_key": "robolectric-jars-Linux-abc",
                "gradle_cache_read_only": False,
                "gradle_cache_cleanup": "always",
            })
            self.assertEqual(ctx["profile_files"], ["css/style.css", "profile-2026-12-01.html"])
            self.assertFalse((runner_temp / "gradle-profile/profile/escape.html").exists())


if __name__ == "__main__":
    unittest.main()
