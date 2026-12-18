import unittest
from android_ci_routing import requires_android_build


class AndroidCiRoutingTest(unittest.TestCase):
    def test_safe_paths(self):
        self.assertFalse(requires_android_build(['docs/a.md', 'app/src/test/java/Test.kt', 'tooling/ci/test_example.py']))

    def test_sensitive_or_unknown_paths_fail_closed(self):
        for path in ('app/src/main/java/A.kt', 'app/src/androidTest/A.kt', 'app/build.gradle.kts',
                     'gradle/libs.versions.toml', 'tooling/ci/run_ui_smoke.py',
                     '.github/workflows/debug-apk.yml', 'new-file', 'app/src/testFixtures/A.kt'):
            with self.subTest(path=path):
                self.assertTrue(requires_android_build(['docs/a.md', path]))
        self.assertTrue(requires_android_build([]))


class MainCacheBuildTest(unittest.TestCase):
    def route(self, changes):
        import os
        from pathlib import Path
        import subprocess
        import sys
        import tempfile
        router = Path(__file__).with_name('android_ci_routing.py').resolve()
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            def commit(files):
                for name, text in files.items():
                    (repo / name).parent.mkdir(parents=True, exist_ok=True)
                    (repo / name).write_text(text)
                for command in (['add', '-A'], ['-c', 'user.name=T', '-c', 'user.email=t@example.invalid',
                                                '-c', 'commit.gpgsign=false', 'commit', '-qm', 'x']):
                    subprocess.run(['git', *command], cwd=repo, check=True)
            subprocess.run(['git', 'init', '-q'], cwd=repo, check=True)
            commit({'gradle.properties': 'org.gradle.jvmargs=-Xmx4g\nbetaReleaseVersionName=1\nbetaReleaseVersionCode=1\n'})
            commit(changes)
            return subprocess.run([sys.executable, str(router), '--release-files'], cwd=repo, check=True,
                                  capture_output=True, text=True, env=dict(os.environ)).stdout.strip()

    NOTES = {'app/src/main/assets/collie-log/releases/beta/2.txt': 'note', 'docs/a.md': 'a',
             'fastlane/metadata/trailblazer-beta/en-US/changelogs/2.txt': 'note'}
    VERSION = 'org.gradle.jvmargs=-Xmx4g\nbetaReleaseVersionName=2\nbetaReleaseVersionCode=2\n'

    def test_notes_and_version_numbers_need_no_cache_build(self):
        self.assertEqual(self.route({**self.NOTES, 'gradle.properties': self.VERSION}), 'required=false')

    def test_code_or_another_property_still_builds(self):
        for extra in ({'app/src/main/java/A.kt': 'class A'}, {'app/src/test/java/A.kt': 'class A'},
                      {'gradle.properties': self.VERSION.replace('-Xmx4g', '-Xmx8g')}):
            with self.subTest(extra=extra):
                self.assertEqual(self.route({**self.NOTES, 'gradle.properties': self.VERSION, **extra}), 'required=true')


class TrustedWorkflowRoutingTest(unittest.TestCase):
    def test_merge_uses_base_router_and_rejects_bad_refs(self):
        import os
        from pathlib import Path
        import subprocess
        import tempfile
        import textwrap

        root = Path(__file__).resolve().parents[2]
        workflow = (root / '.github/workflows/debug-apk.yml').read_text()
        route = workflow.split('      - id: route\n', 1)[1].split('  debug-apk:', 1)[0]
        self.assertIn('github.event.pull_request.base.sha', route)
        self.assertIn('github.event.pull_request.head.sha', route)
        self.assertIn('needs.route.result != \'success\'', workflow)
        command = textwrap.dedent(route.split('        run: |\n', 1)[1])
        scratch = Path.home() / 'agent-scratch/collie/routing-tests'
        scratch.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=scratch) as directory:
            repo = Path(directory)
            def git(*args):
                return subprocess.run(['git', *args], cwd=repo, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True).stdout.strip()
            git('init', '-q')
            git('config', 'user.email', 'test@example.invalid')
            git('config', 'user.name', 'Test')
            git('config', 'commit.gpgsign', 'false')
            router = repo / 'tooling/ci/android_ci_routing.py'
            router.parent.mkdir(parents=True)
            router.write_text((root / 'tooling/ci/android_ci_routing.py').read_text())
            git('add', '.')
            git('commit', '-qm', 'base')
            base = git('rev-parse', 'HEAD')
            git('checkout', '-qb', 'pr')
            router.write_text("print('required=false')\n")
            (repo / 'app.kt').write_text('changed')
            git('add', '.')
            git('commit', '-qm', 'malicious PR')
            head = git('rev-parse', 'HEAD')
            git('checkout', '-q', '--detach', base)
            git('merge', '--no-ff', '-qm', 'merge', head)
            output = repo / 'output'
            env = dict(os.environ, PR_BASE_SHA=base, PR_HEAD_SHA=head,
                       RUNNER_TEMP=directory, GITHUB_OUTPUT=str(output))
            result = subprocess.run(['bash', '-c', command], cwd=repo, env=env, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(output.read_text().strip(), 'required=true')
            # A merge that does not match the event (the base branch moved, or bad refs) never runs either
            # side's router: every Android job runs instead.
            for bad_base, bad_head in ((head, head), (base, base)):
                output.unlink()
                env['PR_BASE_SHA'], env['PR_HEAD_SHA'] = bad_base, bad_head
                result = subprocess.run(['bash', '-c', command], cwd=repo, env=env, capture_output=True, text=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(output.read_text().strip(), 'required=true')
                self.assertIn('every Android job runs', result.stdout)
            env['PR_BASE_SHA'], env['PR_HEAD_SHA'] = base, head
            router.unlink()
            git('checkout', '-q', '--orphan', 'no-router')
            git('rm', '-q', '-rf', '--ignore-unmatch', '.')
            (repo / 'base.txt').write_text('base')
            git('add', '.')
            git('commit', '-qm', 'base without router')
            missing_base = git('rev-parse', 'HEAD')
            git('checkout', '-qb', 'no-router-pr')
            (repo / 'base.txt').write_text('changed')
            git('commit', '-qam', 'change')
            missing_head = git('rev-parse', 'HEAD')
            git('checkout', '-q', '--detach', missing_base)
            git('merge', '--no-ff', '-qm', 'merge', missing_head)
            env.update(PR_BASE_SHA=missing_base, PR_HEAD_SHA=missing_head)
            result = subprocess.run(['bash', '-c', command], cwd=repo, env=env, capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)


if __name__ == '__main__':
    unittest.main()
