#!/usr/bin/env python3
"""Run the pinned grader against complete history without changing shared shallow boundaries."""

import argparse
from contextlib import contextmanager
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory


def git(*args, env=None):
    return subprocess.check_output(["git", *args], env=env, text=True).strip()


def configure_fetch(env, remote, partial):
    if os.environ.get("GIT_NO_LAZY_FETCH") == "1":
        return False
    url = git("remote", "get-url", remote)
    # Some servers silently ignore filters and send every blob. Only use
    # GitHub or a remote already configured for blobless partial clones.
    if not partial and not url.startswith(("https://github.com/", "git@github.com:", "ssh://git@github.com/")):
        return False
    env.update(
        GIT_CONFIG_COUNT="4",
        GIT_CONFIG_KEY_0="remote.origin.url", GIT_CONFIG_VALUE_0=url,
        GIT_CONFIG_KEY_1="remote.origin.promisor", GIT_CONFIG_VALUE_1="true",
        GIT_CONFIG_KEY_2="remote.origin.partialclonefilter", GIT_CONFIG_VALUE_2="blob:none",
        # The alternate's shallow tips cannot promise complete ancestry to upload-pack.
        GIT_CONFIG_KEY_3="core.alternateRefsCommand", GIT_CONFIG_VALUE_3="true",
    )
    return True


@contextmanager
def grading_view(base, head):
    if git("rev-parse", "--is-shallow-repository") != "true":
        yield base, head, None
        return

    # Resolve before switching Git directories. Never expose the checkout's
    # refs or shallow file to a fetch, even when invoked from a Git hook.
    base_oid, head_oid = (
        git("rev-parse", "--verify", "--end-of-options", ref + "^{commit}") for ref in (base, head)
    )
    common = Path(git("rev-parse", "--path-format=absolute", "--git-common-dir"))
    objects = git("rev-parse", "--path-format=absolute", "--git-path", "objects")
    env = os.environ.copy()
    for key in git("rev-parse", "--local-env-vars").splitlines():
        env.pop(key, None)
    env["GIT_TERMINAL_PROMPT"] = "0"
    with TemporaryDirectory(prefix="grade-", dir=common) as view:
        git("init", "--quiet", "--bare", "--template=", "--object-format=" + git("rev-parse", "--show-object-format"),
            view, env=env)
        env["GIT_DIR"] = view
        # A partial clone already understands promisor packs. Keep them out
        # of ordinary clones, which cannot lazily resolve their missing blobs.
        remote = base.removeprefix("refs/remotes/").split("/", 1)[0]
        remotes = git("remote").splitlines()
        if remote not in remotes:
            remote = "origin"
        partial = git("config", "--default", "", "--get", f"remote.{remote}.partialclonefilter") == "blob:none"
        if partial:
            env["GIT_OBJECT_DIRECTORY"] = objects
        else:
            cache = common / "rebase-grade-objects"
            (cache / "pack").mkdir(parents=True, exist_ok=True)
            env.update(GIT_OBJECT_DIRECTORY=str(cache), GIT_ALTERNATE_OBJECT_DIRECTORIES=objects)

        # Only walk the chosen tips. Other worktrees may have unrelated
        # shallow roots (including commits from entirely different repos).
        tips = (base_oid, head_oid)
        missing = git("rev-list", "--quiet", "--missing=print", *tips, env=env).splitlines()
        can_fetch = remote in remotes and configure_fetch(env, remote, partial)
        if missing:
            if not can_fetch:
                raise RuntimeError("Incomplete commit history and filtered fetch unavailable")
            git("fetch", "--no-tags", "--no-write-fetch-head", "--no-auto-maintenance", "--no-recurse-submodules",
                "--filter=blob:none", "origin", *(line.removeprefix("?") for line in missing), env=env)
            if git("rev-parse", "--is-shallow-repository", env=env) == "true":
                raise RuntimeError("Remote returned shallow history")
            # Verify that the fetch closed every gap in both histories.
            git("rev-list", "--count", *tips, env=env)
        yield base_oid, head_oid, env


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", required=True)
    parser.add_argument("--head", default="HEAD")
    args = parser.parse_args()
    try:
        with grading_view(args.base, args.head) as (base, head, env):
            return subprocess.call([sys.executable, str(Path(__file__).with_name("rebase_grade.py")),
                                    "--base", base, "--head", head], env=env)
    except (OSError, subprocess.CalledProcessError, RuntimeError) as error:
        print(f"Local rebase grade unavailable: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
