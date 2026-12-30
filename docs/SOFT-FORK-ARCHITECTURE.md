# Soft-fork architecture

Collie tracks Signal and Molly while keeping a small set of product, release, and policy differences. Keep those differences legible at the next upstream merge. A short hook at a stable boundary is easier to review than a second implementation of a recurring upstream flow.

## Keep recurring upstream edits small

When changing a recurring upstream monolith, aim for a one to three line hook: a narrow call, guard, or provider choice at an existing boundary. Keep new behavior in a Collie-owned class or module and make the upstream call site delegate to it. Avoid copy-and-paste forks, broad rewrites, and unrelated formatting in the same change. If a small hook cannot express the behavior, document why and isolate the larger seam.

**Implement the best overall option.** Compare correctness, user experience, maintainability and compatibility with upstream. If a different implementation wins, change the code and rerun the check. Work already done is no reason to keep a weaker design. A larger upstream change can be the better choice when it preserves behavior or avoids a more fragile abstraction. When quality is comparable, prefer the option closest to upstream.

The required `Layer trailers` check asks for a comparison when either limit is exceeded.

| Files | Separate edits | Replaced lines |
| --- | ---: | ---: |
| Files that conflicted in the latest Signal merge or changed in at least six Signal commits in the preceding 180 days | 3 | 9 |
| Other Java and Kotlin files in the latest merged Signal or Molly trees, including Kotlin scripts | 6 | 9 |

Generated paths and upstream merge PRs are exempt. `tooling/ci/check_upstream_hotspots.py` counts Git hunks with zero context. Within each hunk, replacing four lines with seven counts as four replacements and three insertions. Pure insertions and deletions still count toward the separate edit limit.

The PR comment also compares the touched Signal files at the PR merge base and head against the same Signal release. This includes inherited differences and shows whether the patch adds to or reduces them. Only the PR edits count toward the limits. Likely Java and Kotlin conditions and loops are prompts for review.

For each file still over budget, put a block like this in the PR description. Use one line per field with at least 20 characters. CI checks the structure and rejects identical fields and unfilled placeholders. Reviewers assess the evidence and tradeoffs. Preflight reports the same limits as warnings.

```
Hotspot: app/src/main/java/org/thoughtcrime/securesms/database/ThreadTable.kt
Choice: Filter each query before pagination so each account gets a full page.
Alternative: Filtering once in a wrapper changes fewer queries but can hide matching rows beyond the page limit.
Compatibility: Both retain the public API. The query edits need review when Signal adds queries, but preserve page semantics.
Evidence: With a limit of two and rows from accounts A, A, B in order, filtering after the limit returns no rows for B.
```

## Isolate product data

Keep Collie-only strings in a dedicated resource file such as `collie_strings.xml`; avoid inserting them into upstream `values*/strings.xml` unless an upstream resource must be changed in place. Keep Collie-only manifest declarations in the appropriate Collie flavor or a small manifest overlay. This makes upstream resource and manifest edits easier to merge independently.

## Keep Signal database versions aligned

`SignalDatabaseMigrations.DATABASE_VERSION` and `signalMigrations` in `app/src/main/java/org/thoughtcrime/securesms/database/helpers/SignalDatabaseMigrations.kt` must always match upstream Signal's schema version (`PRAGMA user_version`). Never add Collie-only migrations to `signalMigrations` or bump `DATABASE_VERSION` outside a verified `Upstream:` merge (intentional realignments lowering the version require `Allow-Database-Version-Align: <reason>` in preflight); doing so collides with future upstream Signal migrations and causes SQLite to skip them. Put Collie-only schema additions (columns, indexes, tables) in `CollieDatabaseMigrations`, which tracks Collie's own schema version separately inside `signal.db` (`collie_schema_meta`) and applies idempotently on fresh creation, upgrade, and open. `SignalDatabase.onConfigure` normalizes pre-alignment TrailBlazer Beta 1 (`334..335` lacking `collie_schema_meta`) back to `333` before SQLCipher reads `getVersion()`; keep that recovery hook (along with Beta 1 V1 backup normalization in `FullBackupImporter`) until TrailBlazer Beta 1 is no longer supported.

## Model Signal and Molly separately

Signal is the primary upstream lineage. Molly is another public fork with its own changes and may already contain behavior that Collie carries or adapts. Do not assume that a Signal merge describes the complete Molly state, or that matching names imply matching semantics. For each upgrade, identify the exact upstream commit, inspect both lineage-specific changes, and record adaptations at the upgrade seam. Use the merge helper's expected commit pin when planning a merge; resolve conflicts against the intended upstream revision.

## Track deliberate removals

`tooling/upstream/signal-donation-removals.json` records donation-related removals. The optional schema-1 `tooling/upstream/persistent-removals.json` records other deliberate removals that should stay removed when an upstream edit conflicts with them. Each entry has a repository-relative `path` and a concise `reason`. Add an entry only when the removal is intentional and verified against the relevant upstream history. The merge helper validates paths and reasons, deduplicates overlap between manifests, preserves those deletions during an edit/edit conflict, and reports if upstream reintroduces a listed path. Renames and unrelated conflicts remain for human review.

These lists are narrowly scoped merge guidance, not a substitute for reviewing every merge. Remove stale entries when the corresponding upstream path no longer exists.

## Review and verify meaning

Review semantic behavior, not just clean merges or matching text. Trace callers, persisted data, permission and manifest effects, and security boundaries affected by a hook. For upgrade work, verify the feature across the intended Signal and Molly lineage and check that a removal did not leave an active caller or an alternate path. See [the security review methodology](security/REVIEW-METHODOLOGY.md) for provenance, trust-domain, and falsification prompts.

## Shadow rebase burden grade

The footprint comment and local preflight also report an advisory **S–F** grade.
The existing required edit limits and all other checks remain in force. A
`Hotspot` explanation can satisfy the edit-limit policy but never changes the
grade. The grade is not a correctness, security, or release approval. An F can
be the best overall implementation if the benefits justify the extra work.

In shallow checkouts, preflight runs `python3 tooling/ci/local_rebase_grade.py
--base origin/main` (or the selected base). It reads cached history first,
fetches missing ancestry without file contents from GitHub or a configured
`blob:none` remote, and loads file contents on demand. Worktrees share the
cache and keep their shallow boundaries. Set `GIT_NO_LAZY_FETCH=1` for offline
grading. If history is unavailable, check the PR’s Fork footprint report.

The versioned `shadow-v1` rubric operates on Git trees and histories, not PR
body text. It finds both upstream snapshots at the PR's merge base, examines
recent historical upstream ownership, counts non-restoring modifications,
churn in the preceding 180 days, and distinct recorded conflict-bearing
upgrades (up to six per lineage). It computes each lineage separately and
applies the same ceilings to the union of impacted paths. Counts of recorded
conflicts are not counts of keyword-matched follow-up fixes.

Removing fork edits is credited per path and lineage:

- **Exact:** the file now matches that upstream.
- **Partial:** some fork edits are gone and every remaining one is unchanged.
  A shorter rewrite does not qualify and still incurs review cost.
- **Converging:** the change is exact or partial for one upstream and leaves
  fewer changed lines against the other. This matters where Signal and Molly
  differ, because no file can match both.

A credited path adds nothing to that lineage's grade. The overall grade credits
it only if every lineage that has the file does.

Changed-path divergence before/after is shown separately, in files and
added+deleted text lines against identical baselines.
Binary text deltas are unknown. Generated files are flagged for regeneration;
localization has its own volume ceilings but still contributes to scatter, which
the report names separately from source rewrites.

| Grade | Example interpretation |
| --- | --- |
| S | No measured added upstream edits or credited removals of fork edits only; no detected new runtime or generated-file surface |
| A+ | One tiny insertion on a low-churn path, or Collie-owned runtime work with no measured upstream delta |
| A | A few small hooks or minor replacement |
| B | Busy or previously conflicted path, or moderate spread |
| C | Multiple integration points, repeat-conflict path, or exact detected upstream copy |
| D | Broad spread, file deletion/relocation, opaque changes, or substantial rewrite |
| F | Extensive handwritten upstream implementation changes |
| ? | Missing/insufficient upstream history or an upstream integration PR needing actual resolution review |

A ceiling cannot be compensated for by many small changes elsewhere. Full
thresholds are in `tooling/ci/fork_grader.toml` (loaded by the vendored
canonical fork grader from `0cwa/collie-release-engineering/tools/fork-grader`)
and have not yet been calibrated for merge gating. S is **not** a promise of
future compatibility. Copy detection only recognizes identical source blobs, not
rewritten clones; semantic API coupling and future overlapping lines are not
measured. Confidence is low when the branch is behind its target or either
upstream has fewer than three recorded upgrades; the report states which
applies. The report deliberately makes no behavioral claim based on a
successful text merge.

Run `python3 tooling/ci/verify_vendored.py` to check vendored script SHA-256
hashes recorded in `tooling/ci/fork_grader.toml` (pass `--canonical-dir` to
also compare byte-for-byte with a `collie-release-engineering` checkout).

Use `python3 tooling/ci/rebase_grade.py --base origin/main --head HEAD --json`
for structured results, optionally adding `--waiting-upstream LINEAGE=REF@SHA`
(or `FORK_GRADER_WAITING_UPSTREAM`) to measure live merge conflicts against a
waiting upstream commit alongside an ungraded `owned_coupling` summary of
upstream module imports in added/modified Collie-owned runtime files. Both
fields are advisory and never change the `shadow-v1` grade.

Use `python3 tooling/ci/backtest_rebase_grade.py --history
origin/main --per-window 6 --windows 2` for bounded historical replay on a
trusted full-history checkout. The latter predicts using each accepted PR's
original target/head and compares disposable Git merge results for the target
and accepted merge against the same first subsequent Signal or Molly parent.
It distinguishes newly conflicted, removed, and shared conflicting paths;
shared conflicts touched by the PR are compared for changed or additional textual
conflict regions (non-text/missing evidence remains unknown). It does not execute
candidate code or change refs. A clean textual replay is not evidence of
semantic correctness. A summary of outcomes per lineage grade goes to stderr.
The command exits nonzero if it found no samples or any replay failed. Record follow-up semantic repairs separately and hold
out complete upgrade windows when tuning thresholds. Missing or failed replay
is not a passing result.

For a local reverse replay on a trusted checkout, run
`python3 tooling/ci/local_reverse_replay.py --base BASE --head HEAD --latest INTEGRATED --prior OLDER`.
Use upstream commits from the same lineage. Git replays the change from
`INTEGRATED` back to `OLDER` on both trees. The report covers changed paths
by default, or exact paths supplied with `--paths`. When Git detects an
upstream rename, the report also checks the prior name. Read the marked region
count alongside total body lines and the largest block. Several conflicts
can join into a larger one. Both sides count, excluding markers. Conflicts
without readable markers are shown separately and suppress the total.
Compare one window at a time. Identical upstream files can recur across
windows, so summing the results can count the same change twice.

### Historical baseline recovery

Recorded integration parents remain authoritative. When a lineage has no
recorded integration, the grader may use a reviewed official release commit
from `tooling/ci/fork_grader.toml` (loaded by `tooling/ci/rebase_baselines.py`): the pins are canonical upstream tag
commit identities, and Git must prove ancestry at the PR's origin. Incomparable
reachable snapshots are ambiguous; absent or future commits are not evidence.
A reachable release is not proof of the precise imported tree (particularly
after cherry-picks or source consolidation), nor of a signed tag.

The available lineage is measured independently. If either integration
parent is missing, the combined exact grade remains `?`. The provisional
display uses `~A` or worse, with the observed lineages and provenance visible.
This is a conservative structural estimate, not yet calibrated; the absence
of a second lineage cannot be treated as zero burden. The required edit
budget and every other existing check are unchanged. An upgrade PR still
requires a separate resolution assessment.

### Measuring observed conflict magnitude

The historical backtest can consume a trusted frozen JSON list of immutable
`pr, lineage, base, head, accepted, upstream, upgrade` tuples via
`--pairs PATH --offset N --limit N --magnitude-only`. This evaluates the same
base and accepted merge against the same later upstream commit without
recomputing prediction. `--magnitude` also emits the usual grades. Both
options record newly/removed conflicted paths, per-path before/after counts,
added/removed conflict-body multiset counts and their line volumes, shared
regions that grow/shrink/change at the same count, and opaque/unknown
paths. All shared paths are considered, not just paths named in the PR diff.
A shared conflict Git cannot show as regions (binary, or edited on one side and
deleted on the other) counts as unchanged when both replays leave the same file.
Counts are mechanical measures; changed bodies cannot always be paired,
and local text equality never establishes correct conflict resolution.

`--integrations --history REF` (or `BASE..HEAD`) separately compares each recorded two-parent
upstream integration against its automatic merge tree. Resolution diffs on
conflicted paths and other adaptations are distinct; unchanged automatic
conflict paths and unmeasured binary line deltas remain explicit. This is
descriptive evidence, not an ordinary feature-PR grade or labor estimate.

### Checking grades against past upgrades

`tooling/ci/rebase_outcomes.json` counts, for each lineage and grade, how many
replayed PRs added conflict work at the next upstream upgrade. Added work means
a newly conflicted path, or a longer textual conflict in a path that already
conflicted. PRs whose effect could not be measured are counted as `unknown`.
PRs graded against a recovered baseline are left out: their grades are estimates.

These are counts, not a forecast. The rubric was written after these upgrades,
PRs before the same upgrade are not independent, and textual conflicts say
nothing about semantic repairs. There are too few recorded upgrades, above all
for Molly, to fit and hold out a statistical model.

Replay again after an upstream upgrade or a rubric change (raise `RUBRIC`), on a
trusted full-history checkout:

```
python3 tooling/ci/backtest_rebase_grade.py --history origin/main \
  --per-window 500 --windows 10 --magnitude > replay.jsonl
python3 tooling/ci/backtest_rebase_grade.py --history origin/main \
  --outcomes-from replay.jsonl > tooling/ci/rebase_outcomes.json
```

The replay takes several minutes; split it with `--pairs`, `--offset` and `--limit`
to run parts in parallel. Commit only the table, not the replay log.

### Reading the PR comment

The comment and local preflight lead with the grade, the Signal and Molly
releases it was measured against, and the reason. The track record lines quote
`rebase_outcomes.json` and appear only for a grade with recorded baselines under
the current rubric; fewer than 10 earlier PRs is reported as too few to compare.
An estimated grade has a `~` and no track record. A missing or broken table never
hides the grade.

Files that cost the most follow, with a suggestion when something specific
applies: opaque edits, copied or removed upstream files, inline strings, and
files upstream changes often. Suggestions are review prompts, not required
fixes, and nothing in this section changes a required check.
