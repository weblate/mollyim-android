import json
from pathlib import Path
import re
import subprocess
import unittest


WORKFLOWS = Path(__file__).parents[2] / ".github/workflows"
STRICT_PREP = "COLLIE_REQUIRE_RELEASE_PREP"


def read_workflow(filename):
    # The GitHub-hosted ubuntu-24.04 image ships yq v4.
    return json.loads(subprocess.check_output(
        ["yq", "-o=json", ".", str(WORKFLOWS / filename)], text=True,
    ))


class WorkflowContractTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflow = read_workflow("build-release.yml")

    def test_pr_concurrency_is_confined_to_the_pr_entry_point(self):
        pr = read_workflow("check-release-reproducibility.yml")
        self.assertEqual(set(pr["on"]), {"pull_request"})
        self.assertEqual(set(self.workflow["on"]), {"workflow_dispatch", "workflow_call"})
        self.assertNotIn("concurrency", self.workflow)
        self.assertTrue(all("concurrency" not in job for job in self.workflow["jobs"].values()))
        self.assertEqual(pr["jobs"]["reproducibility"], {
            "uses": "./.github/workflows/build-release.yml",
            "needs": "classify",
            "if": "${{ !cancelled() && needs.classify.outputs.reporting_only != 'true' }}",
            "with": {"ref": "${{ github.event.pull_request.head.sha }}"},
        })
        cancel = "github.event.pull_request.number && github.run_attempt == 1"
        self.assertEqual(pr["concurrency"]["cancel-in-progress"], "${{ " + cancel + " }}")
        self.assertEqual(pr["concurrency"]["group"],
                         "${{ " + cancel + " && format('release-reproducibility-pr-{0}', "
                         "github.event.pull_request.number) || format('release-reproducibility-run-{0}-{1}', "
                         "github.run_id, github.run_attempt) }}")

    def test_footprint_only_queues_validated_comment_jobs(self):
        workflow = read_workflow("fork-footprint-comment.yml")
        self.assertNotIn("concurrency", workflow)
        self.assertNotIn("concurrency", workflow["jobs"]["validate"])
        self.assertEqual(workflow["jobs"]["comment"]["concurrency"], {
            "group": "fork-footprint-comment-pr-${{ needs.validate.outputs.pr_number }}",
            "queue": "max",
        })

    def test_workflow_permissions_are_read_only(self):
        self.assertEqual(self.workflow["permissions"]["contents"], "read")
        for name, scope in [("workflow", self.workflow), *self.workflow["jobs"].items()]:
            with self.subTest(scope=name):
                permissions = scope.get("permissions", {})
                if permissions != "read-all":
                    self.assertIsInstance(permissions, dict)
                    self.assertLessEqual(set(permissions.values()), {"read", "none"})

    def test_only_direct_beta_dispatch_opts_into_strict_preparation(self):
        build = self.workflow["jobs"]["build"]
        environments = [scope.get("env", {}) for scope in (self.workflow, build, *build["steps"])]
        expressions = [env[STRICT_PREP] for env in environments if STRICT_PREP in env]
        self.assertTrue(expressions, f"Missing {STRICT_PREP} from the build")
        gates = (
            ("github.event_name", "'workflow_dispatch'"),
            ("github.repository", "'0cwa/collieim-android'"),
            ("github.ref", "'refs/heads/main'"),
            ("inputs.edition", "'beta'"),
            ("inputs.ref", "github.sha"),
            # A reusable workflow can inherit workflow_dispatch from its caller.
            ("github.workflow_ref", "job.workflow_ref"),
        )
        for expression in expressions:
            with self.subTest(expression=expression):
                match = re.fullmatch(r"\s*\$\{\{\s*(.*?)\s*&&\s*'1'\s*\|\|\s*'0'\s*\}\}\s*",
                                     expression, re.DOTALL)
                self.assertIsNotNone(match, "Expected a strict-preparation gate returning '1' or '0'")
                comparisons = [re.split(r"\s*==\s*", term.strip(), maxsplit=1) for term in match[1].split("&&")]
                # Check the conjunction as unordered equalities so formatting and
                # predicate order can change without weakening the gate.
                self.assertCountEqual([frozenset(pair) for pair in comparisons],
                                      [frozenset(pair) for pair in gates])

    def test_main_builds_exactly_the_edition_a_merge_releases(self):
        jobs = read_workflow("pr.yml")["jobs"]
        beta = jobs["beta-release-build"]
        self.assertEqual(beta["env"], {"COLLIE_BUILD_EDITION": "beta", STRICT_PREP: "1"})
        self.assertEqual(beta["if"], "${{ needs.changes.outputs.beta_release == 'true' }}")
        detect = next(step for step in jobs["changes"]["steps"] if step.get("id") == "beta")
        self.assertEqual(detect["if"], "github.event_name == 'push' && github.ref == 'refs/heads/main'")

        script = jobs["security-readiness"]["steps"][0]["run"]
        # event, build changed, TrailBlazer release, Stable build, TrailBlazer build, passes
        for event, changed, release, stable, trailblazer, passes in (
            ("push", "true", "true", "skipped", "success", True),
            ("push", "true", "true", "skipped", "failure", False),
            ("push", "true", "true", "skipped", "skipped", False),
            ("push", "true", "false", "success", "skipped", True),
            ("push", "true", "false", "skipped", "skipped", False),
            ("push", "true", "false", "failure", "skipped", False),
            ("pull_request", "false", "", "skipped", "skipped", True),
            ("pull_request", "true", "", "success", "skipped", True),
            ("pull_request", "true", "", "skipped", "skipped", False),
        ):
            with self.subTest(event=event, release=release, stable=stable, trailblazer=trailblazer):
                result = subprocess.run(["bash", "-e", "-c", script], capture_output=True, env={
                    "GITHUB_EVENT_NAME": event, "BUILD_CHANGED": changed, "DOCS_ONLY": "false",
                    "CHANGES_RESULT": "success", "UNIT_TESTS_RESULT": "success", "BETA_RELEASE": release,
                    "PRODUCTION_BUILD_RESULT": stable, "BETA_RELEASE_BUILD_RESULT": trailblazer,
                })
                self.assertEqual(result.returncode == 0, passes, result.stderr)

    def test_reusable_release_build_defaults_to_stable(self):
        self.assertEqual(self.workflow["on"]["workflow_call"]["inputs"]["edition"]["default"], "stable")

    def test_production_builds_use_the_same_recipe_with_full_history(self):
        pr_workflow = read_workflow("pr.yml")
        for job, output in [(pr_workflow["jobs"]["production-build"], "production-build"),
                            (self.workflow["jobs"]["build"], "out")]:
            with self.subTest(output=output):
                steps = job["steps"]
                checkout = next(step for step in steps if step.get("uses", "").startswith("actions/checkout@"))
                self.assertEqual(checkout["with"]["fetch-depth"], 0)
                command = f'tooling/reproducible-builds/build-release.sh "$RUNNER_TEMP/{output}"'
                self.assertTrue(any(command in step.get("run", "").splitlines() for step in steps))

        promotion = read_workflow("promote.yml")["jobs"]["build"]
        self.assertEqual(promotion["uses"], "./.github/workflows/build-release.yml")
        self.assertEqual(promotion["with"]["ref"], "${{ needs.check.outputs.source_commit }}")


if __name__ == "__main__":
    unittest.main()
