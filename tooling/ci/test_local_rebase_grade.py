"""Exercise local grading against a real shallow Git remote with filtering."""

from contextlib import chdir
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import local_rebase_grade as grade


class GradingViewTests(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.enterContext(chdir(self.root))
        self.enterContext(patch.dict(os.environ, {
            "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1",
            "GIT_AUTHOR_NAME": "Test", "GIT_AUTHOR_EMAIL": "test@example.org",
            "GIT_COMMITTER_NAME": "Test", "GIT_COMMITTER_EMAIL": "test@example.org",
        }))
        os.environ.pop("GIT_NO_LAZY_FETCH", None)
        self.source = self.root / "source"
        grade.git("init", "-q", "-b", "main", "source")
        with chdir(self.source):
            grade.git("config", "uploadpack.allowFilter", "true")
            grade.git("config", "uploadpack.allowAnySHA1InWant", "true")
            for version in ("old", "middle", "new"):
                Path("file").write_text(version)
                grade.git("add", "file")
                grade.git("commit", "-qm", version)
            self.old = grade.git("rev-parse", "HEAD~2:file")
            self.middle = grade.git("rev-parse", "HEAD~1:file")
        grade.git("clone", "-q", "--depth=1", "--filter=blob:none", self.source.as_uri(), "clone")
        self.enterContext(chdir("clone"))
        self.shallow = Path(".git/shallow").resolve()
        self.boundaries = self.shallow.read_bytes()

    def test_fill_only_needed_objects_and_reuse_offline_from_linked_worktree(self):
        grade.git("worktree", "add", "-q", "--detach", "../linked")
        with grade.grading_view("origin/main", "HEAD") as (base, head, env):
            self.assertEqual(grade.git("rev-list", "--count", head, env=env), "3")
            missing = grade.git("rev-list", "--objects", "--missing=print", base, env=env)
            self.assertIn("?" + self.old, missing)
            self.assertIn("?" + self.middle, missing)
            self.assertEqual(grade.git("show", head + "~1:file", env=env), "middle")
            self.assertIn("?" + self.old, grade.git("rev-list", "--objects", "--missing=print", head, env=env))
        self.assertFalse(Path(env["GIT_DIR"]).exists())
        self.source.rename(self.root / "offline")
        with chdir("../linked"), grade.grading_view("origin/main", "HEAD") as (_, head, env):
            self.assertEqual(grade.git("show", head + "~1:file", env=env), "middle")
        self.assertEqual(self.shallow.read_bytes(), self.boundaries)

    def test_ordinary_clone_keeps_partial_packs_separate(self):
        grade.git("clone", "-q", "--depth=1", self.source.as_uri(), "../ordinary")
        self.enterContext(chdir("../ordinary"))
        # Model a filter-capable host using the local upload-pack server.
        configure = grade.configure_fetch
        with patch.object(grade, "configure_fetch", lambda env, remote, partial: configure(env, remote, True)):
            with grade.grading_view("origin/main", "HEAD") as (_, head, env):
                self.assertEqual(grade.git("show", head + "~1:file", env=env), "middle")
        with patch.dict(os.environ, GIT_NO_LAZY_FETCH="1"):
            with grade.grading_view("origin/main", "HEAD") as (_, head, env):
                self.assertEqual(grade.git("show", head + "~1:file", env=env), "middle")
        self.assertNotIn(self.middle, grade.git("cat-file", "--batch-check", "--batch-all-objects"))

    def test_offline_missing_history_never_yields_a_partial_grade(self):
        with patch.dict(os.environ, GIT_NO_LAZY_FETCH="1"), self.assertRaisesRegex(RuntimeError, "Incomplete"):
            with grade.grading_view("origin/main", "HEAD"):
                self.fail("incomplete history reached the grader")
        self.assertEqual(self.shallow.read_bytes(), self.boundaries)

    def test_failed_fetch_cleans_up_view(self):
        self.source.rename(self.root / "offline")
        with self.assertRaises(subprocess.CalledProcessError):
            with grade.grading_view("origin/main", "HEAD"):
                self.fail("failed fetch reached the grader")
        self.assertFalse(list(self.shallow.parent.glob("grade-*")))
        self.assertEqual(self.shallow.read_bytes(), self.boundaries)

    def test_full_clone_keeps_existing_environment_and_refs(self):
        with chdir(self.source), grade.grading_view("main", "HEAD") as view:
            self.assertEqual(view, ("main", "HEAD", None))
