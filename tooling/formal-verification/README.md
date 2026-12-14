# Database open and upgrade checks

Two checks of what happens to `signal.db` when Collie opens, upgrades or restores it and is killed partway.

**1. The design, as a TLA+ model.** Takes seconds. Needs Java 11+ and Python 3, and downloads a 2 MB checker once.

```sh
python3 tooling/formal-verification/check.py          # add --trace to see the route to each failure
```

`check.py` reads version numbers, the repair range and the list of migrations that cannot run twice from the Kotlin
source. It then tries every order of opening, killing, restoring and updating the app. It also checks designs that are
broken on purpose. Every result should start with `ok`.

**2. The shipped code, killed before every write.** About 25 seconds of tests after the build.

```sh
./gradlew :app:testProdWebsiteDebugUnitTest --tests '*DatabaseOpenCrashSafetyTest'
```

[`DatabaseOpenCrashSafetyTest`](../../app/src/test/java/org/thoughtcrime/securesms/backup/DatabaseOpenCrashSafetyTest.kt)
runs the real importer, repair and migrations on SQLite files. From every state left on disk it opens the app again
and kills it again, until nothing new appears.

## What they found

Restoring an old-format backup from TrailBlazer Beta 8.37.3-2-beta1 left the repair unfinished. If the app was killed
just after that, the database could never be opened again. The restore now finishes the repair itself. Both checks
failed before that fix and pass now.

The logic in `DatabaseOpen.tla` is written by hand, so a change to the order of steps can go unnoticed there. The
second check runs the real code and does notice.

## When Signal changes

`check.py` stops with an explanation, instead of passing, in five cases:

- a constant it needs is gone;
- a Signal version has no migration;
- Collie's own schema version changes;
- the repair or the end of a restore is restructured;
- a Signal migration recreates the `message` table.

The last one needs a decision in the merge: Collie's columns disappear while `collie_schema_meta` still says they exist.
