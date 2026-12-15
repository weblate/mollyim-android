"""Recognize edits confined to the main-only Gradle profile reporting script."""

import subprocess
import sys


WORKFLOW = ".github/workflows/pr.yml"
PROFILE_STEP = b"      - name: Collect Gradle profile diagnostics\n"
RUN = b"        run: |\n"
PROFILE_CONDITION = (
    b"        if: ${{ !cancelled() && github.repository == '0cwa/collieim-android' && "
    b"github.event_name == 'push' && github.ref == 'refs/heads/main' && "
    b"startsWith(matrix.shard, 'app-') }}\n"
)


def without_profile_script(workflow):
    # Actions' YAML reader recognizes additional line separators. Require
    # ordinary LF lines so the literal block boundaries agree with the reader.
    if any(separator in workflow for separator in (b"\r", b"\xc2\x85", b"\xe2\x80\xa8", b"\xe2\x80\xa9")):
        return None
    lines = workflow.splitlines(keepends=True)
    if lines.count(PROFILE_STEP) != 1:
        return None
    step = lines.index(PROFILE_STEP)
    if lines[step + 1:step + 2] != [PROFILE_CONDITION]:
        return None
    for start in range(step + 2, len(lines)):
        line = lines[start]
        if line != b"\n" and not line.startswith(b"        "):
            return None
        if line == RUN:
            break
    else:
        return None

    end = start + 1
    while end < len(lines) and (lines[end] == b"\n" or lines[end].startswith(b"          ")):
        end += 1
    if end == start + 1 or lines[end:end + 1] != [b"      - name: Keep Gradle profile diagnostics\n"]:
        return None
    return b"".join(lines[:start + 1] + lines[end:])


def git(*args):
    return subprocess.check_output(["git", *args])


def reporting_only(base, head):
    changed = git("diff-tree", "-r", "--no-commit-id", "--no-renames", "--ignore-submodules=none",
                  "--name-only", "-z", base, head, "--")
    if changed != WORKFLOW.encode() + b"\0":
        return False

    blobs = []
    for revision in (base, head):
        entry = git("ls-tree", revision, "--", WORKFLOW)
        if not entry.startswith(b"100644 blob "):
            return False
        blobs.append(git("show", f"{revision}:{WORKFLOW}"))

    before, after = map(without_profile_script, blobs)
    return before is not None and before == after and blobs[0] != blobs[1]


if __name__ == "__main__":
    sys.exit(0 if reporting_only(*sys.argv[1:]) else 1)
