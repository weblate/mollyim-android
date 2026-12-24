"""Reviewed historical upstream release pins; no network access during grading.

These are release commit identities read from the canonical upstream tag refs.
Reachability proves an ancestor, not an exact imported source snapshot. Missing
recorded integration provenance therefore remains estimated. Never treat a
tag from the PR checkout or a newer non-ancestor as historical evidence.
"""
import subprocess

# Canonical tag refs (annotated tags peeled to commits), checked 2026-12-24.
# Only releases reachable before the first recorded integration (#218) belong
# here: from then on recorded parents are used and a pin is never consulted.
PINS = {
    "signal": (
        ("v8.19.2", "c47a74ba0961903eeaeda6d22347a990056c3e83"),
        ("v8.34.2", "515db93fb48206d63406cbfb48c5816f6af1d9e2"),
        ("v8.35.1", "a74583b01e260944f699c4da03ba4e8ce04de32b"),
    ),
    "molly": (
        ("v8.19.2-4", "0e202dda90785771ff8c87526eaaf30c655f54f3"),
    ),
}
REPOSITORY = {"signal": "signalapp/Signal-Android", "molly": "mollyim/mollyim-android"}


def is_ancestor(fp, left, right):
    try:
        fp.git("merge-base", "--is-ancestor", left, right)
        return True
    except subprocess.CalledProcessError as e:
        if e.returncode == 1:
            return False
        # A reviewed pin may legitimately not exist in another repository.
        # Distinguish missing objects from an ordinary non-ancestor.
        try:
            fp.git("cat-file", "-e", left + "^{commit}")
        except subprocess.CalledProcessError:
            return False
        raise


def recover(fp, origin, kind, pins=None):
    """Select the uniquely maximal reachable release; incomparable pins are ambiguous."""
    candidates = [(tag, oid) for tag, oid in (PINS if pins is None else pins).get(kind, ())
                  if is_ancestor(fp, oid, origin)]
    maxima = [(tag, oid) for tag, oid in candidates
              if not any(other != oid and is_ancestor(fp, oid, other) for _, other in candidates)]
    if not maxima or len({oid for _, oid in maxima}) != 1:
        return None
    tag, oid = maxima[-1]
    return {"kind": kind, "repository": REPOSITORY[kind], "ref": tag, "upstream_parent": oid,
            "source": "reachable_release"}
