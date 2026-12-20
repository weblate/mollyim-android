# Soft-fork architecture

Collie tracks Signal and Molly while keeping a small set of product, release, and policy differences. Keep those differences legible at the next upstream merge. A short hook at a stable boundary is easier to review than a second implementation of a recurring upstream flow.

## Keep recurring upstream edits small

When changing a recurring upstream monolith, aim for a one to three line hook: a narrow call, guard, or provider choice at an existing boundary. Keep new behavior in a Collie-owned class or module and make the upstream call site delegate to it. Avoid copy-and-paste forks, broad rewrites, and unrelated formatting in the same change. If a small hook cannot express the behavior, document why and isolate the larger seam.

The required `Layer trailers` check watches files that conflicted in the latest Signal merge into `main` and files Signal changed in at least six commits during the 180 days before that release. A PR must explain each of these files where it changes more than **three separate places** or replaces more than **nine lines**. The second limit allows three three-line hooks and catches a large rewrite in one place.

`tooling/ci/check_upstream_hotspots.py` counts separate places using Git hunks with zero lines of context. Within each hunk, it pairs removed and added lines to estimate replacements. Replacing four lines with seven counts as four replacements and three insertions. Pure insertions and deletions still count toward the three-place limit. The fork footprint comment also flags added Java and Kotlin lines that look like conditions or loops. This is a review prompt. Keyword matches alone never fail CI.

Explain why the code needs to stay in the upstream file on one line per file in the PR description. Use at least 20 characters for the explanation.

```
Hotspot reason: app/src/main/java/org/thoughtcrime/securesms/database/ThreadTable.kt: each query must filter by account before applying its row limit
```

Before adding a reason, drop hunks that only rename or reformat Signal's code, and move logic into a Collie-owned file behind a short hook. Generated files and pull requests that merge an upstream release are exempt. Preflight shows the same result as a warning, and the fork footprint comment lists the busy files a pull request edits.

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
