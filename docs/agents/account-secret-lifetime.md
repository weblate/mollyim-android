# Database secret lifetime

`DatabaseSecretLifetime` isolates a database secret's store, database-existence check, sealer and in-memory cache. The existing `DatabaseSecretProvider` remains the process-wide adapter for the legacy preference keys and Android keystore. A lifetime must be shared by callers of the same store so that its cache and initialization lock cover those callers.

This is a storage foundation, not account switching. The key-value database, application database initialization, job, log, megaphone and metrics databases, backup and avatar paths still use process-wide dependencies or the legacy provider. Blob storage is supplied through `AppDependencies.blobs` and `AppAttachmentSecretStore`. Recovery is wired into database helpers through `SqlCipherErrorHandler`, while recovery callbacks and surrounding database lifetimes also need account-aware ownership. These dependencies must be addressed before separate account lifetimes can be used end to end.

Before enabling independent accounts, a process-wide registry must own exactly one lifetime per canonical physical preference store, including across simultaneous opens and removal. Its lookup, initialization, database closing and removal must be serialized; callers must not construct competing lifetimes for aliases of the same store. Removal must evict the lifetime only after all users and databases are closed. This releases the cache reference, but does not guarantee zeroization of secret bytes or copies. A second process must be excluded from accessing the store for the entire ownership interval, using an interprocess lock or an equivalent single-process service. The current constructor does not enforce these requirements, so secondary stores must not be activated until that registry and exclusion exist.

Store setters must synchronously confirm durable persistence or throw. Failed writes may still change in-memory preference values; a retry confirms the sealed value again before returning it. Migration writes the sealed value successfully before clearing the legacy value. A failed clear is retried on the next initialization; either the old or the sealed value remains recoverable on disk under the SharedPreferences commit contract.

## Broker boundary

`AccountStorageBroker` is an internal worker-thread primitive with no production opener yet. A trusted factory must map one physical preference store to exactly one stable app-private directory, outside replaceable generations. Never use a caller-supplied path, move the directory, or unlink or independently open its reserved `owner.lock` file. Inside the binding callback, revalidate the requested incarnation against the durable catalog under `owner.lock` before opening preferences or helpers. An earlier lookup can race replacement. Supply only adapters here. Open helpers in `openHelpers` after the broker has initialized the secret. The catalog validates the incarnation at first bind, before publication, on reuse and on each new operation lease.

Concurrent opens of the same canonical directory and incarnation share initialization. Register helpers with `own` immediately as they are acquired. Initialization and callbacks are synchronous. Never call back into the broker or wait on work that does. Secret operations may run concurrently and must finish all work before returning. Each operation gets a temporary copy. Clearing its bytes cannot erase other copies.

Drain revokes the handle before waiting for admitted operations. Helpers close in reverse order before the file lock is released. A helper close failure leaves the entry unavailable and the lock held until process exit. Secret initialization failure also blocks reopening in this process, even after successful cleanup, because preferences may cache an uncommitted key. Never bypass a blocked drain or reuse an old handle. JVM tests cover cooperating processes on the host. Android process death, durable incarnation checks, account-bound database factories and complete shutdown of asynchronous work remain prerequisites for activation. Keep the legacy process-exit lock and the additional-account guard in place.

## Catalog and key-value storage

`AccountCatalog.forApplication` still calls the unconditional secondary-storage guard. Only debug instrumentation uses a separate fixture directory. No production code creates a catalog or migrates legacy preferences.

The catalog in private no-backup storage commits an opaque account UUID, an incarnation UUID and a sealed random database key in one SQLite transaction. A published row can exist before its first helper opens. Opening never generates a database key. The existing installation Keystore sealer protects the identifiers together with the key. This detects a key copied between rows. It does not provide separate passphrases, rollback protection or conceal the number of records. Do not copy this catalog to another device.

The stable UUID directory owns the broker lock. Binding rechecks both IDs in the catalog under that lock. The SQLCipher key-value helper and its diagnostic context use only the incarnation subdirectory. Multiple opens share the same epoch. Calling `Owner.drain()` revokes all views of that epoch. Only the lifecycle coordinator should drain. Cutover of populated stores and independent master-secret ownership remain unimplemented.

### Process-death check

Install matching debug app and test APKs on a disposable API 35 emulator. Run `org.thoughtcrime.securesms.account.AccountCatalogDeviceTest` normally first. Then run its `isolatedValuesSurviveReopen` method twice with the same fresh UUID in the `catalogFixture` instrumentation argument, without clearing app data between runs.

1. With `catalogPhase=interrupt`, the test commits distinct values for two owners and kills its process during an uncommitted delete. Expect the runner to report a process crash.
2. With `catalogPhase=recover`, require a passing test in a different process. It checks the interruption marker, opens both records from disk, verifies both committed values and removes the fixture. The crash alone is never a pass.

## Messaging storage

For catalog accounts the broker opens the key-value helper before the messaging helper. The latter uses the incarnation's database path and attachment directories. Its migration dependencies read the already-open key-value database. Catalog accounts have no legacy preference store. Index recovery runs on the affected connection and does not enqueue a job against the process-wide database.

The attachment key is generated separately from the database key. The catalog seals it with a distinct purpose and both record IDs. A key-value-only account can acquire this key on first messaging open. Existing messaging or attachment files without the key stop the open. After leases drain, the broker closes the job and messaging helpers, clears its attachment key bytes, closes the key-value helper and releases the file lock.

The runtime exposes message counts, thread lookup, search result IDs and draft operations. The underlying helpers stay within the lease. Delivery, notifications, sending, background jobs and other unconverted table operations still use legacy services. Do not register a catalog database as the process singleton or enable additional accounts.

Run the process-death check above with a new fixture and `catalogPhase=interruptMessages` to interrupt a delete in the message database instead. Recovery must find both committed messages through search and read both original drafts.

## One runtime per unlock

The catalog chooses the account and incarnation once. The broker publishes one runtime after all helpers and the job cache open successfully. Every consumer of an unlock shares this runtime. Foreground selection never changes where accepted work runs. Drain revokes the handle first, waits for admitted storage calls and then closes the databases. A retained queue adapter or callback cannot use a later unlock, even for the same record.

The durable job identity comes from the database under the incarnation directory. Only an explicit open of that account can recover its jobs. The existing job controller uses the runtime's storage adapter. Its cache is initialized once per open. Each storage call checks the original handle, including retry and completion. Storage predicates and transformations must be synchronous and must not call back into the broker.

The device fixture uses the real controller and individual-send payload format with a local lookup job. Two accounts share job, queue, message and thread IDs. One retries while the other is running. Run both process-death checks above to verify recovery of the distinct attempt counts and account data. A normal reopen also tests revocation of a late completion.

### Before routing real work

Build one controller and its factories, constraints, transport, observers and notification routes together from the same runtime. Do not mix a catalog queue with legacy job factories. IndividualSendJobV2 still resolves the global message database, credentials, upload jobs and completion services. Replacing only the enqueue path would let a job resolve a matching message ID in the wrong account.

Run `AccountTransportDeviceTest` on API 35 for the local round trip. It enqueues work in both directions, switches the foreground selection before dispatch, delays receipts and invokes an immutable Android mark-read action for the background account. Both accounts use the same local IDs and timestamps. After drain and reopen, the old action and receipt must fail. The test exercises the job controller, SQLCipher stores, message state transitions, search and Android broadcast delivery. It seeds the outbox and simulates inbox insertion, transport, selection and notification routing. It does not post a notification or invoke the production sender, push service or mark-read receiver.

Bind callbacks to the original unlock, recheck admission before each external effect and cancel or drain outstanding effects on lock. A storage lease alone does not cover network activity. Before connecting production jobs, exercise a delayed queue-empty listener after drain and reopen, including delivery receipt cleanup. Test a crash between message commit and enqueue, and reconcile durable pending work before retrying. Keep secondary activation disabled until these paths, legacy migration and independent lock are verified.

A persistently corrupt job database currently prevents the entire runtime from opening. Before enabling secondary accounts, provide recovery under the affected incarnation’s owner lock. Preserve the original queue, allow reads of healthy messages, drafts and settings, and block dispatch until queued work is reconciled. Test with a damaged queue across process restarts and verify that the other account and the legacy queue remain untouched.

## Lifecycle journal and serialized admission

The installation owns the no-backup account directory and the coordinator's SQLite catalog.
The account owns its databases and attachments under its ID and incarnation. None of the catalog,
locks, recovery grants or account roots are portable settings.

The journal upgrades the original catalog in one transaction. Schema version 1 starts in
`RECOVERY_REQUIRED`. Admission requires a fresh inspection of recovery under both recovery
monitors, a readable sealed snapshot, a matching membership revision and no outstanding
operation. The installation row points to a new sealed snapshot in the same SQLite transaction.
The pointer is independent of the protocol grant identifier, which can remain the same when
a pending command expires. A missing or unreadable snapshot blocks access. An unreferenced
row has no authority. The catalog has no rollback protection against restoration of a whole
old installation image.

The snapshot retains the last full inspection separately from each protocol's revision.
A single protocol update cannot release a pending or unreadable installation. Check the
current installation scope and the exact grant for every command, including lock and retry.
For accepted commands, commit the recovery pointer before promoting staged files or claiming
execution. An ordinary unlink can preserve an identical pending grant. Only explicit local
resolution may revoke a pending grant.

### Lock order and transitions

Take the remote erase lock before the push lifecycle monitor, then the installation writer,
`catalog.lock` and the SQLite transaction. No code holding the installation writer can wait
for a broker operation, an account's `owner.lock`, helper shutdown or a worker callback.
The broker reserves a root before opening its lock file. It releases its registry monitor
before checking admission, taking a file lock or waiting for another operation.

An `ACTIVE` row authorizes its exact incarnation. Commit `REMOVING` or `MIGRATING` before
drain to reject new operations, including calls on cached job adapters. Release the writer,
drain the broker and verify exclusive ownership before completing the operation. Failed
cleanup leaves the fence in force. Finish removal only after the incarnation directory is
gone. Retain the tombstone and retired incarnation. Migration can be aborted before publication.
This layer permits replacement of an unmaterialized account only. An existing database needs
a separate verified copy and cutover before its old key can be retired.

These changes exercise the journal with isolated debug fixtures. The application still refuses
additional storage. Startup adoption, association with all live recovery sources and migration
of legacy app data must be verified before enabling that factory. A fixture's injected recovery
status never establishes the state of a real installation.

### Process-death checks

Use the same debug app and test APKs on API 35. Invoke the named method alone with
`clearPackageData=false`, a fresh `catalogFixture` UUID per pair and the same UUID on restart.

| Method on AccountCatalogDeviceTest | First catalogPhase | Restart catalogPhase |
|---|---|---|
| isolatedValuesSurviveReopen | interrupt or interruptMessages | recover |
| lifecycleProcessDeathRecovery | interruptAdmitBeforeCommit or interruptAdmitAfterCommit | recoverLifecycle |
| lifecycleProcessDeathRecovery | interruptMigrationBeforeCommit or interruptMigrationAfterCommit | recoverLifecycle |
| lifecycleProcessDeathRecovery | interruptRemovalAfterFence | recoverLifecycle |

The first run must die at the injection point. The second must verify the original or committed
state under a new process ID. Run the normal catalog and transport tests separately. No fixture
requires a real controller, remote command or clearing application data.
