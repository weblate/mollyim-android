# Database secret lifetime

`DatabaseSecretLifetime` isolates a database secret's store, database-existence check, sealer and in-memory cache. The existing `DatabaseSecretProvider` remains the process-wide adapter for the legacy preference keys and Android keystore. A lifetime must be shared by callers of the same store so that its cache and initialization lock cover those callers.

This is a storage foundation, not account switching. The key-value database, application database initialization, job, log, megaphone and metrics databases, backup and avatar paths still use process-wide dependencies or the legacy provider. Blob storage is supplied through `AppDependencies.blobs` and `AppAttachmentSecretStore`. Recovery is wired into database helpers through `SqlCipherErrorHandler`, while recovery callbacks and surrounding database lifetimes also need account-aware ownership. These dependencies must be addressed before separate account lifetimes can be used end to end.

Before enabling independent accounts, a process-wide registry must own exactly one lifetime per canonical physical preference store, including across simultaneous opens and removal. Its lookup, initialization, database closing and removal must be serialized; callers must not construct competing lifetimes for aliases of the same store. Removal must evict the lifetime only after all users and databases are closed. This releases the cache reference, but does not guarantee zeroization of secret bytes or copies. A second process must be excluded from accessing the store for the entire ownership interval, using an interprocess lock or an equivalent single-process service. The current constructor does not enforce these requirements, so secondary stores must not be activated until that registry and exclusion exist.

Store setters must synchronously confirm durable persistence or throw. Failed writes may still change in-memory preference values; a retry confirms the sealed value again before returning it. Migration writes the sealed value successfully before clearing the legacy value. A failed clear is retried on the next initialization; either the old or the sealed value remains recoverable on disk under the SharedPreferences commit contract.

## Broker boundary

`AccountStorageBroker` is an internal worker-thread primitive with no production opener yet. A trusted factory must map one physical preference store to exactly one stable app-private directory, outside replaceable generations. Never use a caller-supplied path, move the directory, or unlink or independently open its reserved `owner.lock` file. Inside the binding callback, revalidate the requested incarnation against the durable catalog under `owner.lock` before opening preferences or helpers. An earlier lookup can race replacement. Supply only adapters here. Open helpers in `openHelpers` after the broker has initialized the secret. The broker checks a live owner's incarnation but has no catalog to validate an identifier after eviction.

Concurrent opens of the same canonical directory and incarnation share initialization. Register helpers with `own` immediately as they are acquired. Initialization and callbacks are synchronous. Never call back into the broker or wait on work that does. Secret operations may run concurrently and must finish all work before returning. Each operation gets a temporary copy. Clearing its bytes cannot erase other copies.

Drain revokes the handle before waiting for admitted operations. Helpers close in reverse order before the file lock is released. A helper close failure leaves the entry unavailable and the lock held until process exit. Secret initialization failure also blocks reopening in this process, even after successful cleanup, because preferences may cache an uncommitted key. Never bypass a blocked drain or reuse an old handle. JVM tests cover cooperating processes on the host. Android process death, durable incarnation checks, account-bound database factories and complete shutdown of asynchronous work remain prerequisites for activation. Keep the legacy process-exit lock and the additional-account guard in place.

## Catalog and key-value storage

`AccountCatalog.forApplication` still calls the unconditional secondary-storage guard. Only debug instrumentation uses a separate fixture directory. No production code creates a catalog or migrates legacy preferences.

The append-only catalog in private no-backup storage commits an opaque account UUID, an incarnation UUID and a sealed random database key in one SQLite insert. A published row can exist before its first helper opens. Opening never generates a database key. The existing installation Keystore sealer protects the identifiers together with the key. This detects a key copied between rows. It does not provide separate passphrases, rollback protection or conceal the number of records. Do not copy this catalog to another device.

The stable UUID directory owns the broker lock. Binding rechecks both IDs in the catalog under that lock. The SQLCipher key-value helper and its diagnostic context use only the incarnation subdirectory. Multiple opens share the same epoch. Calling `Owner.drain()` revokes all views of that epoch. Only the lifecycle coordinator should drain. Replacement, deletion, master-secret integration and the other database helpers remain unimplemented.

### Process-death check

Install matching debug app and test APKs on a disposable API 35 emulator. Run `org.thoughtcrime.securesms.account.AccountCatalogDeviceTest` normally first. Then run its `isolatedValuesSurviveReopen` method twice with the same fresh UUID in the `catalogFixture` instrumentation argument, without clearing app data between runs.

1. With `catalogPhase=interrupt`, the test commits distinct values for two owners and kills its process during an uncommitted delete. Expect the runner to report a process crash.
2. With `catalogPhase=recover`, require a passing test in a different process. It checks the interruption marker, opens both records from disk, verifies both committed values and removes the fixture. The crash alone is never a pass.

## Messaging storage

For catalog accounts the broker opens the key-value helper before the messaging helper. The latter uses the incarnation's database path and attachment directories. Its migration dependencies read the already-open key-value database. Catalog accounts have no legacy preference store. Index recovery runs on the affected connection and does not enqueue a job against the process-wide database.

The attachment key is generated separately from the database key. The catalog seals it with a distinct purpose and both record IDs. A key-value-only account can acquire this key on first messaging open. Existing messaging or attachment files without the key stop the open. After leases drain, the broker closes the messaging helper, clears its attachment key bytes, closes the key-value helper and releases the file lock.

The owner exposes message counts, search result IDs and draft operations. The underlying helpers stay within the lease. Delivery, notifications, sending, background jobs and other unconverted table operations still use legacy services. Do not register a catalog database as the process singleton or enable additional accounts.

Run the process-death check above with a new fixture and `catalogPhase=interruptMessages` to interrupt a delete in the message database instead. Recovery must find both committed messages through search and read both original drafts.
