/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.account

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.annotation.VisibleForTesting
import im.molly.unifiedpush.recovery.InstallationRecovery
import im.molly.unifiedpush.recovery.InstallationRecovery.Operation
import im.molly.unifiedpush.recovery.InstallationRecovery.ProtectedRevision
import im.molly.unifiedpush.recovery.InstallationRecovery.RecoveryStatus
import im.molly.unifiedpush.recovery.InstallationRecovery.Source
import org.signal.core.util.logging.Log
import org.signal.storage.database.DatabaseSecretSealer
import org.signal.storage.database.KeystoreDatabaseSecretSealer
import org.thoughtcrime.securesms.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Installation-scoped lifecycle journal and transactional admission authority backed by
 * `catalog.db` (`user_version = 1`), `catalog.lock`, and sealed recovery snapshots.
 *
 * Lock order:
 * `RemoteErase.lock -> UnifiedPushLifecycle.monitor -> installation writer (JVM lock + catalog.lock) -> SQLite transaction`.
 *
 * Never wait for per-account `owner.lock`, broker drain, helper shutdown, or worker callbacks
 * while holding the installation writer.
 */
internal class AccountLifecycleJournal private constructor(
  private val context: Context,
  internal val directory: File,
  private val baseSealer: DatabaseSecretSealer = KeystoreDatabaseSecretSealer,
  private val legacyAccountPresent: () -> Boolean = { AccountStorage.protectedDatabaseExists(context) },
  private val sourceInspector: (Context) -> InspectedSources = { ctx ->
    val inspected = InstallationRecovery.inspect(ctx)
    InspectedSources(
      overall = inspected.status,
      v1 = inspected.v1Status,
      v2 = inspected.v2Status,
      unlocked = inspected.unlocked,
    )
  },
  private val beforeCommit: (() -> Unit)? = null,
) : InstallationRecovery.InstallationAdmission {

  internal data class InspectedSources(
    val overall: RecoveryStatus,
    val v1: RecoveryStatus? = null,
    val v2: RecoveryStatus? = null,
    val unlocked: Boolean = true,
  )

  enum class AccountState(val wireName: String) {
    ACTIVE("ACTIVE"),
    MIGRATING("MIGRATING"),
    REMOVING("REMOVING"),
    TOMBSTONED("TOMBSTONED");

    companion object {
      fun fromWire(value: String): AccountState = entries.firstOrNull { it.wireName == value }
        ?: error("Unknown account lifecycle state: $value")
    }
  }

  data class AccountLifecycleRow(
    val id: UUID,
    val incarnation: UUID,
    val state: AccountState,
    val revision: Long,
    val operationId: UUID?,
  )

  data class InstallationState(
    val membershipRevision: Long,
    val recoveryRevision: String?,
    val recoveryState: RecoveryStatus,
    val pendingRef: String?,
    val operationId: UUID?,
  )

  companion object {
    private val TAG = Log.tag(AccountLifecycleJournal::class.java)
    internal const val SCHEMA_VERSION = 1
    internal const val CATALOG_FILE_NAME = "catalog.db"
    internal const val LOCK_FILE_NAME = "catalog.lock"

    // A single installation writer. Tests also open many short-lived fixture directories.
    private val writer = ReentrantLock()
    private val sha256HexRegex = Regex("[0-9a-fA-F]{64}")

    private fun combineStatus(first: RecoveryStatus, second: RecoveryStatus): RecoveryStatus = when {
      first == RecoveryStatus.RECOVERY_REQUIRED || second == RecoveryStatus.RECOVERY_REQUIRED -> RecoveryStatus.RECOVERY_REQUIRED
      first == RecoveryStatus.PENDING || second == RecoveryStatus.PENDING -> RecoveryStatus.PENDING
      first == RecoveryStatus.PAIRED || second == RecoveryStatus.PAIRED -> RecoveryStatus.PAIRED
      else -> RecoveryStatus.CLEAR
    }

    fun forApplication(context: Context, directory: File): AccountLifecycleJournal {
      AccountStorage.requireAdditionalAccountStorageAllowed()
      return AccountLifecycleJournal(context, directory)
    }

    @VisibleForTesting
    internal fun forTesting(
      context: Context,
      directory: File,
      sealer: DatabaseSecretSealer = KeystoreDatabaseSecretSealer,
      legacyAccountPresent: () -> Boolean = { false },
      recoveryInspector: (Context) -> RecoveryStatus = { RecoveryStatus.CLEAR },
      sourceInspector: ((Context) -> InspectedSources)? = null,
      beforeCommit: (() -> Unit)? = null,
    ): AccountLifecycleJournal {
      check(BuildConfig.DEBUG)
      val inspector: (Context) -> InspectedSources = sourceInspector ?: { ctx ->
        InspectedSources(overall = recoveryInspector(ctx))
      }
      return AccountLifecycleJournal(
        context = context.applicationContext ?: context,
        directory = directory,
        baseSealer = sealer,
        legacyAccountPresent = legacyAccountPresent,
        sourceInspector = inspector,
        beforeCommit = beforeCommit,
      )
    }
  }

  internal fun checkedChild(parent: File, name: String): File = File(parent, name).also {
    check(!Files.isSymbolicLink(it.toPath())) { "Unexpected link in account storage" }
  }

  internal fun checkCatalogPath() {
    val parent = checkNotNull(directory.parentFile) { "Missing account storage parent" }
    check(!Files.isSymbolicLink(parent.toPath())) { "Unexpected link in account storage parent" }
    check(!Files.isSymbolicLink(directory.toPath())) { "Unexpected link in account storage root" }
  }

  private fun hasExistingOwnerDirectories(): Boolean =
    directory.isDirectory && checkNotNull(directory.listFiles()).any { it.isDirectory }

  internal fun <T> withCatalog(write: Boolean = true, action: (SQLiteDatabase) -> T): T {
    checkCatalogPath()
    check(directory.mkdirs() || directory.isDirectory) { "Unable to create account storage directory" }
    check(!writer.isHeldByCurrentThread) { "Recursive catalog writer call" }
    return writer.withLock {
      val lockFile = checkedChild(directory, LOCK_FILE_NAME)
      RandomAccessFile(lockFile, "rw").use { raf ->
        raf.channel.lock().use {
          val file = checkedChild(directory, CATALOG_FILE_NAME)
          val initialized = raf.length() > 0L
          val existingOwners = initialized || hasExistingOwnerDirectories()
          for (suffix in listOf("-wal", "-shm", "-journal")) checkedChild(directory, CATALOG_FILE_NAME + suffix)
          if (existingOwners) check(file.length() > 0L) { "Missing account catalog" }
          val flags = if (existingOwners) SQLiteDatabase.OPEN_READWRITE else SQLiteDatabase.CREATE_IF_NECESSARY
          // Android's default corruption handler deletes the database. Never discard the key catalog.
          SQLiteDatabase.openDatabase(file.path, null, flags) {
            error("Account catalog is corrupt")
          }.use { db ->
            check(!initialized || db.version == SCHEMA_VERSION) { "Previously initialized catalog was replaced" }
            ensureMigratedAndValid(db, existingOwners)
            if (!initialized) {
              // Prior use must survive a missing catalog even before the first account is opened.
              raf.write(1)
              raf.fd.sync()
            }
            if (write) writeTransaction(db, action) else action(db)
          }
        }
      }
    }
  }

  private fun <T> writeTransaction(db: SQLiteDatabase, action: (SQLiteDatabase) -> T): T {
    db.beginTransactionNonExclusive()
    try {
      val result = action(db)
      beforeCommit?.invoke()
      db.setTransactionSuccessful()
      return result
    } finally {
      db.endTransaction()
    }
  }

  private fun ensureMigratedAndValid(db: SQLiteDatabase, existingOwners: Boolean) {
    val version = readUserVersion(db)
    check(version in 0..SCHEMA_VERSION) { "Unsupported account catalog version: $version" }
    if (version == 0) {
      migrateZeroToOne(db, existingOwners)
      return
    }
    validateVersionOneSchemaAndIntegrity(db)
  }

  private fun readUserVersion(db: SQLiteDatabase): Int =
    db.rawQuery("PRAGMA user_version", null).use { cursor ->
      check(cursor.moveToFirst()) { "Unable to read catalog schema version" }
      cursor.getInt(0)
    }

  private fun migrateZeroToOne(db: SQLiteDatabase, existingOwners: Boolean) {
    db.beginTransactionNonExclusive()
    try {
      // Re-check inside transaction in case another opener migrated concurrently before lock handoff.
      if (readUserVersion(db) == SCHEMA_VERSION) {
        validateVersionOneSchemaAndIntegrity(db)
        db.setTransactionSuccessful()
        return
      }

      if (existingOwners) {
        // Existing owner directories prove prior use: accounts table must already exist and be readable.
        // Intentionally run a direct SELECT so an unrelated DB throws SQLiteException.
        db.rawQuery("SELECT id, incarnation, sealed FROM accounts LIMIT 1", null).use {
          check(it.moveToFirst()) { "Existing account storage has no catalog entries" }
        }
        check(userTables(db).all { it == "accounts" || it == "attachment_keys" }) { "Unexpected unversioned schema" }
      } else {
        val existingTables = userTables(db)
        val allowed = setOf("accounts", "attachment_keys")
        check(existingTables.all { it in allowed }) { "Unexpected tables in unversioned account catalog: $existingTables" }
        db.execSQL("CREATE TABLE IF NOT EXISTS accounts (id TEXT PRIMARY KEY NOT NULL, incarnation TEXT UNIQUE NOT NULL, sealed TEXT NOT NULL)")
      }
      db.execSQL("CREATE TABLE IF NOT EXISTS attachment_keys (incarnation TEXT PRIMARY KEY NOT NULL, sealed TEXT NOT NULL)")

      db.execSQL(
        """
        CREATE TABLE account_lifecycle (
          id TEXT PRIMARY KEY NOT NULL,
          incarnation TEXT UNIQUE NOT NULL,
          state TEXT NOT NULL CHECK (
            state IN ('ACTIVE','MIGRATING','REMOVING','TOMBSTONED')
          ),
          revision INTEGER NOT NULL CHECK (revision >= 1),
          operation_id TEXT
        )
        """.trimIndent(),
      )
      db.execSQL(
        """
        CREATE TABLE installation_lifecycle (
          singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
          membership_revision INTEGER NOT NULL CHECK (membership_revision >= 0),
          recovery_revision TEXT,
          recovery_state TEXT NOT NULL CHECK (
            recovery_state IN ('CLEAR','PAIRED','PENDING','RECOVERY_REQUIRED')
          ),
          pending_ref TEXT,
          operation_id TEXT
        )
        """.trimIndent(),
      )
      db.execSQL(
        """
        CREATE TABLE recovery_revisions (
          revision_id TEXT PRIMARY KEY NOT NULL,
          sealed TEXT NOT NULL
        )
        """.trimIndent(),
      )
      db.execSQL(
        """
        CREATE TABLE retired_incarnations (
          incarnation TEXT PRIMARY KEY NOT NULL
        )
        """.trimIndent(),
      )

      var existingCount = 0L
      db.rawQuery("SELECT id, incarnation, sealed FROM accounts ORDER BY rowid", null).use { cursor ->
        while (cursor.moveToNext()) {
          val id = UUID.fromString(checkNotNull(cursor.getString(0)))
          val incarnation = UUID.fromString(checkNotNull(cursor.getString(1)))
          val sealed = checkNotNull(cursor.getString(2))
          check(sealed.isNotEmpty()) { "Empty sealed key in account catalog" }
          db.execSQL(
            "INSERT INTO account_lifecycle (id, incarnation, state, revision, operation_id) VALUES (?, ?, 'ACTIVE', 1, NULL)",
            arrayOf(id.toString(), incarnation.toString()),
          )
          existingCount = Math.addExact(existingCount, 1L)
        }
      }

      db.execSQL(
        """
        INSERT INTO installation_lifecycle (singleton, membership_revision, recovery_revision, recovery_state, pending_ref, operation_id)
        VALUES (1, ?, NULL, 'RECOVERY_REQUIRED', NULL, NULL)
        """.trimIndent(),
        arrayOf(existingCount),
      )

      db.execSQL("PRAGMA user_version = $SCHEMA_VERSION")
      db.setTransactionSuccessful()
    } finally {
      db.endTransaction()
    }
  }

  private fun userTables(db: SQLiteDatabase): Set<String> =
    db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name != 'android_metadata'", null).use { cursor ->
      buildSet {
        while (cursor.moveToNext()) add(cursor.getString(0))
      }
    }

  private fun validateVersionOneSchemaAndIntegrity(db: SQLiteDatabase) {
    val tables = userTables(db)
    val required = setOf("accounts", "attachment_keys", "account_lifecycle", "installation_lifecycle", "recovery_revisions", "retired_incarnations")
    check(required.all { it in tables }) { "Incomplete version 1 account catalog schema" }

    val singletonCount = queryLong(db, "SELECT COUNT(*) FROM installation_lifecycle WHERE singleton = 1")
    check(singletonCount == 1L) { "Missing or duplicate installation_lifecycle singleton row" }

    // Every accounts row must have a matching non-tombstoned (id, incarnation) lifecycle row.
    val orphanAccounts = queryLong(
      db,
      """
      SELECT COUNT(*) FROM accounts a
      LEFT JOIN account_lifecycle l ON a.id = l.id AND a.incarnation = l.incarnation
      WHERE l.id IS NULL OR l.state = 'TOMBSTONED'
      """.trimIndent(),
    )
    check(orphanAccounts == 0L) { "Inconsistent accounts and account_lifecycle rows" }

    // Every non-tombstoned lifecycle row must have its matching accounts row.
    val missingKeys = queryLong(
      db,
      """
      SELECT COUNT(*) FROM account_lifecycle l
      LEFT JOIN accounts a ON a.id = l.id AND a.incarnation = l.incarnation
      WHERE l.state != 'TOMBSTONED' AND a.id IS NULL
      """.trimIndent(),
    )
    check(missingKeys == 0L) { "Live account lifecycle row missing key entry" }
  }

  fun installationState(): InstallationState = withCatalog(write = false) { db ->
    readInstallationState(db)
  }

  fun lifecycleRow(accountId: UUID): AccountLifecycleRow? = withCatalog(write = false) { db ->
    readLifecycleRow(db, accountId)
  }

  fun records(): List<AccountCatalog.Record> = withCatalog(write = false) { db ->
    db.rawQuery(
      """
      SELECT a.id, a.incarnation FROM accounts a
      INNER JOIN account_lifecycle l ON a.id = l.id AND a.incarnation = l.incarnation
      WHERE l.state != 'TOMBSTONED'
      ORDER BY a.rowid
      """.trimIndent(),
      null,
    ).use { cursor ->
      buildList {
        while (cursor.moveToNext()) {
          add(AccountCatalog.Record(UUID.fromString(cursor.getString(0)), UUID.fromString(cursor.getString(1))))
        }
      }
    }
  }

  /**
   * Inspect under the recovery monitors, then reconcile under the installation writer.
   * Refuses to persist an inspection performed while the phone is locked so live locked-phone
   * commands are not disabled by an unreadable encrypted pairing store.
   */
  fun reconcileRecovery(): RecoveryStatus = InstallationRecovery.withRecoveryLocked(context) {
    val inspected = sourceInspector(context)
    if (!inspected.unlocked) {
      return@withRecoveryLocked RecoveryStatus.RECOVERY_REQUIRED
    }
    withCatalog { db ->
      val state = readInstallationState(db)
      val snapshot = readSnapshot(db, state)
      if (snapshot == null) {
        // Preserve the damaged pointer and row. Never select an earlier snapshot.
        RecoveryStatus.RECOVERY_REQUIRED
      } else {
        val reconciled = reconcileSnapshot(snapshot, inspected)
        persistSnapshot(db, reconciled)
        reconciled.status
      }
    }
  }

  private fun reconcileSnapshot(
    snapshot: RecoverySnapshot,
    inspected: InspectedSources,
  ): RecoverySnapshot {
    val v1 = inspected.v1
    val v2 = inspected.v2
    if (v1 == null || v2 == null) {
      return snapshot.copy(inspected = inspected.overall, sourceExternal = emptyMap())
    }
    val effectiveV1 = if (snapshot.revisions[Source.V1]?.status == RecoveryStatus.PENDING && v1 != RecoveryStatus.PENDING) {
      RecoveryStatus.RECOVERY_REQUIRED
    } else {
      v1
    }
    val nextSourceExternal = buildMap {
      for ((source, observed) in listOf(Source.V1 to effectiveV1, Source.V2 to v2)) {
        if (observed == RecoveryStatus.CLEAR) continue
        val revStatus = snapshot.revisions[source]?.status
        // If the published revision already tracks this exact status, do not duplicate it as an
        // external fence that would outlive expiry or removal of that revision.
        if (revStatus != observed) {
          put(source, observed)
        }
      }
    }
    val combinedSources = combineStatus(effectiveV1, v2)
    val explained = snapshot.revisions.values.fold(combinedSources) { acc, rev -> combineStatus(acc, rev.status) }
    val external = if (inspected.overall == combinedSources || inspected.overall == explained) {
      RecoveryStatus.CLEAR
    } else {
      inspected.overall
    }
    return snapshot.copy(inspected = external, sourceExternal = nextSourceExternal)
  }

  /**
   * Atomically admits a new account into the catalog and lifecycle journal.
   * Requires reconciled `CLEAR` recovery, no competing migration/removal, and exact [expectedRevision].
   */
  fun admit(expectedRevision: Long): AccountCatalog.Record {
    val record = AccountCatalog.Record(UUID.randomUUID(), UUID.randomUUID())
    val sealed = sealFreshAccountKey(record)
    return InstallationRecovery.withRecoveryLocked(context) {
      val live = sourceInspector(context)
      check(!InstallationRecovery.isEraseInFlight() && live.unlocked && live.overall == RecoveryStatus.CLEAR) {
        "Installation recovery is not clear"
      }
      withCatalog { db ->
        val state = readInstallationState(db)
        check(state.membershipRevision == expectedRevision) {
          "Stale membership revision: expected $expectedRevision, actual ${state.membershipRevision}"
        }
        check(state.recoveryState == RecoveryStatus.CLEAR) {
          "Cannot admit account while installation recovery state is ${state.recoveryState}"
        }
        check(state.pendingRef == null) { "Cannot admit account while pending recovery reference exists" }
        check(state.operationId == null) { "Cannot admit account while installation operation ${state.operationId} is active" }
        requireRecoverySnapshot(db)
        check(countActiveTransitions(db) == 0L) { "Cannot admit account while migration or removal is in progress" }
        checkIncarnationUnused(db, record.incarnation)

        val nextRevision = Math.addExact(expectedRevision, 1L)
        db.execSQL(
          "INSERT INTO accounts (id, incarnation, sealed) VALUES (?, ?, ?)",
          arrayOf(record.id.toString(), record.incarnation.toString(), sealed),
        )
        db.execSQL(
          "INSERT INTO account_lifecycle (id, incarnation, state, revision, operation_id) VALUES (?, ?, 'ACTIVE', 1, NULL)",
          arrayOf(record.id.toString(), record.incarnation.toString()),
        )
        val updated = conditionalUpdate(
          db,
          """
          UPDATE installation_lifecycle
          SET membership_revision = ?
          WHERE singleton = 1
            AND membership_revision = ?
            AND recovery_state = 'CLEAR'
            AND pending_ref IS NULL
            AND operation_id IS NULL
          """.trimIndent(),
          arrayOf(nextRevision, expectedRevision),
        )
        check(updated == 1) { "Admission commit failed conditional membership check" }
        record
      }
    }
  }

  fun beginRemoval(record: AccountCatalog.Record, expectedRevision: Long): UUID =
    beginTransition(record, expectedRevision, AccountState.REMOVING)

  fun beginMigration(record: AccountCatalog.Record, expectedRevision: Long): UUID =
    beginTransition(record, expectedRevision, AccountState.MIGRATING)

  private fun beginTransition(record: AccountCatalog.Record, expectedRevision: Long, target: AccountState): UUID = withCatalog { db ->
    val state = readInstallationState(db)
    check(state.membershipRevision == expectedRevision && state.operationId == null && countActiveTransitions(db) == 0L)
    checkAccess(db, state)
    val row = requireMatchingRow(db, record, AccountState.ACTIVE, expectedOp = null)
    val op = UUID.randomUUID()
    check(conditionalUpdate(
      db,
      """
      UPDATE account_lifecycle SET state = ?, revision = ?, operation_id = ?
      WHERE id = ? AND incarnation = ? AND state = 'ACTIVE' AND revision = ? AND operation_id IS NULL
      """.trimIndent(),
      arrayOf(target.wireName, Math.addExact(row.revision, 1L), op.toString(), record.id.toString(), record.incarnation.toString(), row.revision),
    ) == 1)
    check(conditionalUpdate(
      db,
      "UPDATE installation_lifecycle SET membership_revision = ?, operation_id = ? WHERE singleton = 1 AND membership_revision = ? AND operation_id IS NULL",
      arrayOf(Math.addExact(expectedRevision, 1L), op.toString(), expectedRevision),
    ) == 1)
    op
  }

  /**
   * Finalizes `REMOVING -> TOMBSTONED` after caller has drained the broker and cleaned up incarnation data.
   * Deletes key rows from `accounts` and `attachment_keys` while retaining the tombstone permanently.
   */
  fun finishRemoval(record: AccountCatalog.Record, operationId: UUID) = afterDrain(record) {
    withCatalog { db ->
      val state = readInstallationState(db)
      check(state.operationId == operationId) {
        "Mismatched installation operation for removal completion: expected $operationId, actual ${state.operationId}"
      }
      checkAccess(db, state)
      val row = requireMatchingRow(db, record, AccountState.REMOVING, expectedOp = operationId)
      val nextRowRev = Math.addExact(row.revision, 1L)
      val nextInstallRev = Math.addExact(state.membershipRevision, 1L)

      db.execSQL("DELETE FROM attachment_keys WHERE incarnation = ?", arrayOf(record.incarnation.toString()))
      db.execSQL(
        "DELETE FROM accounts WHERE id = ? AND incarnation = ?",
        arrayOf(record.id.toString(), record.incarnation.toString()),
      )
      db.execSQL(
        "INSERT OR IGNORE INTO retired_incarnations (incarnation) VALUES (?)",
        arrayOf(record.incarnation.toString()),
      )

      val rowUpdated = conditionalUpdate(
        db,
        """
        UPDATE account_lifecycle
        SET state = 'TOMBSTONED', revision = ?, operation_id = NULL
        WHERE id = ? AND incarnation = ? AND state = 'REMOVING' AND revision = ? AND operation_id = ?
        """.trimIndent(),
        arrayOf(nextRowRev, record.id.toString(), record.incarnation.toString(), row.revision, operationId.toString()),
      )
      check(rowUpdated == 1) { "Failed to tombstone account" }

      val installUpdated = conditionalUpdate(
        db,
        """
        UPDATE installation_lifecycle
        SET membership_revision = ?, operation_id = NULL
        WHERE singleton = 1 AND membership_revision = ? AND operation_id = ?
        """.trimIndent(),
        arrayOf(nextInstallRev, state.membershipRevision, operationId.toString()),
      )
      check(installUpdated == 1) { "Failed to finalize installation removal operation" }
    }
  }

  // A populated source needs a verified copy and a cutover protocol. Only an unmaterialized
  // account can change incarnation here. Never silently replace a database with an empty one.
  fun publishMigration(record: AccountCatalog.Record, operationId: UUID): AccountCatalog.Record = afterDrain(record) {
    val replacement = AccountCatalog.Record(record.id, UUID.randomUUID())
    check(replacement.incarnation != record.incarnation)
    val sealed = sealFreshAccountKey(replacement)
    withCatalog { db ->
      val state = readInstallationState(db)
      check(state.operationId == operationId) {
        "Mismatched installation operation for migration publication: expected $operationId, actual ${state.operationId}"
      }
      check(state.recoveryState != RecoveryStatus.PENDING && state.recoveryState != RecoveryStatus.RECOVERY_REQUIRED) {
        "Cannot publish migration while recovery state is ${state.recoveryState}"
      }
      requireRecoverySnapshot(db)
      val row = requireMatchingRow(db, record, AccountState.MIGRATING, expectedOp = operationId)
      checkIncarnationUnused(db, replacement.incarnation)

      val nextRowRev = Math.addExact(row.revision, 1L)
      val nextInstallRev = Math.addExact(state.membershipRevision, 1L)

      db.execSQL(
        "INSERT INTO retired_incarnations (incarnation) VALUES (?)",
        arrayOf(record.incarnation.toString()),
      )
      check(queryLong(db, "SELECT COUNT(*) FROM attachment_keys WHERE incarnation = ?", arrayOf(record.incarnation.toString())) == 0L) {
        "A materialized account needs verified migration"
      }
      val keyUpdated = conditionalUpdate(
        db,
        "UPDATE accounts SET incarnation = ?, sealed = ? WHERE id = ? AND incarnation = ?",
        arrayOf(replacement.incarnation.toString(), sealed, record.id.toString(), record.incarnation.toString()),
      )
      check(keyUpdated == 1) { "Failed to publish replacement account key" }

      val rowUpdated = conditionalUpdate(
        db,
        """
        UPDATE account_lifecycle
        SET incarnation = ?, state = 'ACTIVE', revision = ?, operation_id = NULL
        WHERE id = ? AND incarnation = ? AND state = 'MIGRATING' AND revision = ? AND operation_id = ?
        """.trimIndent(),
        arrayOf(
          replacement.incarnation.toString(),
          nextRowRev,
          record.id.toString(),
          record.incarnation.toString(),
          row.revision,
          operationId.toString(),
        ),
      )
      check(rowUpdated == 1) { "Failed to publish replacement account lifecycle row" }

      val installUpdated = conditionalUpdate(
        db,
        """
        UPDATE installation_lifecycle
        SET membership_revision = ?, operation_id = NULL
        WHERE singleton = 1 AND membership_revision = ? AND operation_id = ?
        """.trimIndent(),
        arrayOf(nextInstallRev, state.membershipRevision, operationId.toString()),
      )
      check(installUpdated == 1) { "Failed to finalize installation migration operation" }
      replacement
    }
  }

  /** Explicitly aborts an in-flight migration before cutover, returning the original incarnation to `ACTIVE`. */
  fun abortMigration(record: AccountCatalog.Record, operationId: UUID) {
    withCatalog(write = true) { db ->
      val state = readInstallationState(db)
      check(state.operationId == operationId) {
        "Mismatched installation operation for migration abort: expected $operationId, actual ${state.operationId}"
      }
      val row = requireMatchingRow(db, record, AccountState.MIGRATING, expectedOp = operationId)
      val nextRowRev = Math.addExact(row.revision, 1L)
      val nextInstallRev = Math.addExact(state.membershipRevision, 1L)

      val rowUpdated = conditionalUpdate(
        db,
        """
        UPDATE account_lifecycle
        SET state = 'ACTIVE', revision = ?, operation_id = NULL
        WHERE id = ? AND incarnation = ? AND state = 'MIGRATING' AND revision = ? AND operation_id = ?
        """.trimIndent(),
        arrayOf(nextRowRev, record.id.toString(), record.incarnation.toString(), row.revision, operationId.toString()),
      )
      check(rowUpdated == 1) { "Failed to abort migration" }

      val installUpdated = conditionalUpdate(
        db,
        """
        UPDATE installation_lifecycle
        SET membership_revision = ?, operation_id = NULL
        WHERE singleton = 1 AND membership_revision = ? AND operation_id = ?
        """.trimIndent(),
        arrayOf(nextInstallRev, state.membershipRevision, operationId.toString()),
      )
      check(installUpdated == 1) { "Failed to clear installation migration operation" }
    }
  }

  private fun <T> afterDrain(record: AccountCatalog.Record, operation: () -> T): T {
    checkCatalogPath()
    val root = checkedChild(directory, record.id.toString())
    check(root.mkdir() || root.isDirectory)
    checkedChild(root, "owner.lock")
    return AccountStorageBroker.withDrainedRoot(root) {
      val old = checkedChild(root, record.incarnation.toString())
      check(Files.notExists(old.toPath())) { "Previous account data is still present or inaccessible" }
      operation()
    }
  }

  private fun checkAccess(db: SQLiteDatabase, state: InstallationState) {
    check(state.recoveryState == RecoveryStatus.CLEAR || state.recoveryState == RecoveryStatus.PAIRED)
    check(state.pendingRef == null)
    requireRecoverySnapshot(db)
  }

  fun requireActive(record: AccountCatalog.Record) = withCatalog(write = false) { db ->
    requireActive(db, record)
  }

  internal fun requireActive(db: SQLiteDatabase, record: AccountCatalog.Record) {
    checkAccess(db, readInstallationState(db))
    requireMatchingRow(db, record, AccountState.ACTIVE, expectedOp = null)
  }

  private val Operation.commitsImmediately: Boolean
    get() = this == Operation.ACCEPT_COMMAND ||
      this == Operation.RETRY_PENDING ||
      this == Operation.RESOLVE_FENCED ||
      this == Operation.CHANGE_PERMISSIONS

  /** The catalog writer and process lock span the entire callback, even for read-only checks. */
  override fun <T> transact(
    context: Context,
    operation: Operation,
    block: (InstallationRecovery.Transaction) -> T,
  ): T = withCatalog(write = operation != Operation.INSPECT && !operation.commitsImmediately) { db ->
    var state = readInstallationState(db)
    var snapshot = readSnapshot(db, state)
    val originalScope = legacyAccountPresent() &&
      queryLong(db, "SELECT COUNT(*) FROM account_lifecycle WHERE state != 'TOMBSTONED'") == 0L &&
      state.operationId == null
    var live = true
    val owner = Thread.currentThread()
    val tx = object : InstallationRecovery.Transaction {
      private fun checkLive() = check(Thread.currentThread() === owner && live)
      override val revisionsReadable: Boolean
        get() {
          checkLive()
          return snapshot != null
        }

      override val legacyPairingAllowed: Boolean
        get() {
          checkLive()
          return snapshot != null && originalScope &&
            !requiresRepair(Source.V1) && !requiresRepair(Source.V2) &&
            (state.recoveryState == RecoveryStatus.CLEAR || state.recoveryState == RecoveryStatus.PAIRED)
        }

      override val canImportLegacyV1: Boolean
        get() {
          checkLive()
          return operation == Operation.RETRY_PENDING &&
            snapshot != null &&
            originalScope &&
            state.recoveryState != RecoveryStatus.RECOVERY_REQUIRED &&
            currentRevision(Source.V1) == null
        }

      override val canResolveFencedRecovery: Boolean
        get() {
          checkLive()
          return operation == Operation.RESOLVE_FENCED && snapshot != null
        }

      override fun currentRevision(source: Source): ProtectedRevision? {
        checkLive()
        return snapshot?.revisions?.get(source)
      }

      private var commandAuthorized = false
      private var authorizedSource: Source? = null
      private var authorizedBaseline: ProtectedRevision? = null

      override fun authorizesCommand(source: Source, expected: ProtectedRevision?): Boolean {
        checkLive()
        commandAuthorized = false
        authorizedSource = null
        authorizedBaseline = null
        val snap = snapshot ?: return false
        if (operation != Operation.ACCEPT_COMMAND && operation != Operation.RETRY_PENDING) return false
        if (!originalScope || requiresRepair(source)) return false
        val hasDurableFence = snap.inspected == RecoveryStatus.RECOVERY_REQUIRED ||
          snap.revisions.values.any { it.status == RecoveryStatus.RECOVERY_REQUIRED }
        if (operation == Operation.ACCEPT_COMMAND) {
          if (state.recoveryState == RecoveryStatus.RECOVERY_REQUIRED) return false
        } else if (hasDurableFence) {
          return false
        }
        val published = currentRevision(source)
        val allowed = if (published == null) {
          // Older pairings have no revision. Only a fresh verified delivery can use one.
          operation == Operation.ACCEPT_COMMAND &&
            state.recoveryState != RecoveryStatus.PENDING &&
            when (source) {
              Source.V1 -> expected?.source == source && expected.status == RecoveryStatus.PAIRED
              Source.V2 -> expected == null
            }
        } else {
          val matches = if (source == Source.V2 && published.recordDigestHex == null) {
            published == expected?.copy(recordDigestHex = null)
          } else {
            published == expected
          }
          if (!matches) {
            false
          } else if (state.recoveryState == RecoveryStatus.PENDING && published.status != RecoveryStatus.PENDING) {
            false
          } else {
            published.status == RecoveryStatus.PAIRED || published.status == RecoveryStatus.PENDING
          }
        }
        if (allowed) {
          commandAuthorized = true
          authorizedSource = source
          authorizedBaseline = published
        }
        return allowed
      }

      override fun publishRecovery(revision: ProtectedRevision): Boolean {
        checkLive()
        val previous = snapshot ?: return false
        if (operation != Operation.RESOLVE_FENCED && requiresRepair(revision.source)) return false
        if (!validRevision(revision)) return false
        val current = previous.revisions[revision.source]
        if (revision.status == RecoveryStatus.PAIRED || revision.status == RecoveryStatus.PENDING) {
          if (!originalScope) return false
        }
        when (operation) {
          Operation.PAIR -> {
            if (!legacyPairingAllowed || revision.status == RecoveryStatus.PENDING || revision.status == RecoveryStatus.RECOVERY_REQUIRED) {
              return false
            }
          }
          Operation.CHANGE_PERMISSIONS -> {
            if (revision.status == RecoveryStatus.PENDING || revision.status == RecoveryStatus.RECOVERY_REQUIRED) {
              return false
            }
            if (current?.status == RecoveryStatus.PENDING) return false
            if (!legacyPairingAllowed) {
              // Allow a non-pending source to reduce its own existing grant (e.g. passphrase
              // lock disabled on V1) even while the other source has a pending command.
              val reducingExistingGrant = current?.status == RecoveryStatus.PAIRED &&
                (revision.status == RecoveryStatus.PAIRED || revision.status == RecoveryStatus.CLEAR) &&
                originalScope &&
                state.recoveryState != RecoveryStatus.RECOVERY_REQUIRED
              if (!reducingExistingGrant) return false
            }
          }
          Operation.REVOKE, Operation.RECONCILE -> {
            if (revision.status == RecoveryStatus.RECOVERY_REQUIRED) return false
            // Consented unlink can retain an accepted command, but cannot create or replace one.
            if (current?.status == RecoveryStatus.PENDING || revision.status == RecoveryStatus.PENDING) return current == revision
          }
          Operation.RESOLVE_FENCED -> {
            if (!canResolveFencedRecovery) return false
            val fence = InstallationRecovery.removalFence(revision.source)
            val allowed = revision == fence || (revision.status == RecoveryStatus.CLEAR && current == fence)
            if (!allowed) return false
          }
          Operation.ACCEPT_COMMAND -> {
            if (!commandAuthorized || authorizedSource != revision.source || current != authorizedBaseline) return false
            // V2 permits another authenticated erase to replace a refused request. V1 keeps
            // its original signed envelope. Both must authorize the exact current revision.
            if (current?.status == RecoveryStatus.PENDING) {
              if (revision.status != RecoveryStatus.PENDING) return false
              if (revision.source == Source.V1 && current.pendingRef != revision.pendingRef) return false
            } else if (revision.status == RecoveryStatus.RECOVERY_REQUIRED) {
              return false
            }
          }
          Operation.RETRY_PENDING -> {
            val v2Expiry = commandAuthorized &&
              authorizedSource == Source.V2 &&
              current != null &&
              current.status == RecoveryStatus.PENDING &&
              current == authorizedBaseline &&
              revision.source == Source.V2 &&
              revision.status == RecoveryStatus.PAIRED &&
              revision.id == current.id
            val v1LegacyImport = canImportLegacyV1 &&
              revision.source == Source.V1 &&
              revision.status == RecoveryStatus.PENDING &&
              current == null
            if (!v2Expiry && !v1LegacyImport) return false
          }
          Operation.INSPECT -> return false
        }
        val nextSourceExternal = when {
          operation == Operation.RESOLVE_FENCED && revision.status == RecoveryStatus.CLEAR -> {
            previous.sourceExternal - revision.source
          }
          operation == Operation.RETRY_PENDING && revision.source == Source.V1 &&
            previous.sourceExternal[Source.V1] == RecoveryStatus.PENDING -> {
            previous.sourceExternal - Source.V1
          }
          previous.sourceExternal[revision.source] == RecoveryStatus.PAIRED -> {
            previous.sourceExternal - revision.source
          }
          else -> previous.sourceExternal
        }
        val next = previous.copy(
          sourceExternal = nextSourceExternal,
          revisions = previous.revisions + (revision.source to revision),
        )
        // Command, fenced-removal, and permission-change callers promote staged files, anchor a
        // post-expiry generation before mutating the pairing, destroy local artifacts, or take the
        // execution claim as soon as publishRecovery returns. Commit first under both catalog locks.
        val persisted = try {
          if (operation.commitsImmediately) {
            writeTransaction(db) { persistSnapshot(it, next) }
          } else {
            db.execSQL("SAVEPOINT collie_publish_recovery")
            try {
              persistSnapshot(db, next)
              db.execSQL("RELEASE SAVEPOINT collie_publish_recovery")
            } catch (e: Exception) {
              runCatching {
                // Leading semicolon avoids Android API 27 DatabaseUtils classifying "ROLLBACK TO" as STATEMENT_ABORT.
                db.execSQL(";ROLLBACK TO SAVEPOINT collie_publish_recovery")
                db.execSQL("RELEASE SAVEPOINT collie_publish_recovery")
              }
              throw e
            }
          }
          true
        } catch (e: Exception) {
          Log.w(TAG, "Unable to persist installation recovery snapshot for $operation.", e)
          false
        }
        if (!persisted) return false
        snapshot = next
        commandAuthorized = false
        authorizedSource = null
        authorizedBaseline = null
        state = readInstallationState(db)
        return true
      }
    }
    try {
      block(tx)
    } finally {
      live = false
    }
  }

  internal fun sealFreshAccountKey(record: AccountCatalog.Record): String {
    val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
    return try {
      boundSealer(record).seal(key)
    } finally {
      key.fill(0)
    }
  }

  internal fun boundSealer(record: AccountCatalog.Record, purpose: String = "collie-account-v1"): DatabaseSecretSealer =
    BoundAccountSealer(record, purpose, baseSealer)

  // The protected snapshot and its opaque pointer share one SQLite commit. A revision ID
  // may legitimately recur with different state (for example after expiry of a retry).
  private data class RecoverySnapshot(
    val inspected: RecoveryStatus,
    val sourceExternal: Map<Source, RecoveryStatus>,
    val revisions: Map<Source, ProtectedRevision>,
  ) {
    // Only a full inspection can remove an unexplained fence observed independently of revisions.
    val status: RecoveryStatus
      get() {
        var acc = inspected
        for (ext in sourceExternal.values) acc = combineStatus(acc, ext)
        for (rev in revisions.values) acc = combineStatus(acc, rev.status)
        return acc
      }
  }

  private fun persistSnapshot(db: SQLiteDatabase, snapshot: RecoverySnapshot) {
    val status = snapshot.status
    val sourceExternal = snapshot.sourceExternal
    val revisions = snapshot.revisions
    val pointer = UUID.randomUUID().toString()
    val payload = ByteArrayOutputStream().apply {
      DataOutputStream(this).use { out ->
        out.writeUTF("account-recovery-v2")
        out.writeUTF(pointer)
        out.writeUTF(snapshot.inspected.name)
        out.writeInt(sourceExternal.size)
        for ((source, ext) in sourceExternal) {
          out.writeUTF(source.name)
          out.writeUTF(ext.name)
        }
        out.writeInt(revisions.size)
        for ((source, rev) in revisions) {
          out.writeUTF(source.name)
          out.writeUTF(rev.id)
          out.writeUTF(rev.status.name)
          out.writeUTF(rev.pendingRef.orEmpty())
          out.writeUTF(rev.recordDigestHex.orEmpty())
        }
      }
    }.toByteArray()
    val sealed = try {
      baseSealer.seal(payload)
    } finally {
      payload.fill(0)
    }
    db.execSQL("INSERT INTO recovery_revisions VALUES (?, ?)", arrayOf(pointer, sealed))
    val pending = pointer.takeIf { status == RecoveryStatus.PENDING }
    db.execSQL(
      "UPDATE installation_lifecycle SET recovery_revision = ?, recovery_state = ?, pending_ref = ? WHERE singleton = 1",
      arrayOf(pointer, status.name, pending),
    )
    check(readSnapshot(db, readInstallationState(db)) == snapshot) { "Unable to verify recovery revision" }
    db.execSQL("DELETE FROM recovery_revisions WHERE revision_id != ?", arrayOf(pointer))
  }

  private fun validRevision(rev: ProtectedRevision): Boolean =
    rev.id.isNotBlank() && (rev.pendingRef == null || rev.pendingRef.isNotBlank()) &&
      (rev.status == RecoveryStatus.PENDING) == (rev.pendingRef != null) &&
      (rev.recordDigestHex == null || rev.recordDigestHex.matches(sha256HexRegex))

  private fun readSnapshot(db: SQLiteDatabase, state: InstallationState): RecoverySnapshot? {
    val pointer = state.recoveryRevision ?: return if (
      state.recoveryState == RecoveryStatus.RECOVERY_REQUIRED && state.pendingRef == null &&
      queryLong(db, "SELECT COUNT(*) FROM recovery_revisions") == 0L
    ) RecoverySnapshot(RecoveryStatus.RECOVERY_REQUIRED, emptyMap(), emptyMap()) else null
    if (state.pendingRef != pointer.takeIf { state.recoveryState == RecoveryStatus.PENDING }) return null
    val sealed = db.rawQuery("SELECT sealed FROM recovery_revisions WHERE revision_id = ?", arrayOf(pointer)).use {
      if (!it.moveToFirst()) return null
      it.getString(0)
    }
    return try {
      val bytes = baseSealer.unseal(sealed)
      try {
        DataInputStream(bytes.inputStream()).use { input ->
          check(input.readUTF() == "account-recovery-v2" && input.readUTF() == pointer)
          val inspected = RecoveryStatus.valueOf(input.readUTF())
          val extCount = input.readInt()
          check(extCount in 0..Source.entries.size)
          val sourceExternal = buildMap {
            repeat(extCount) {
              val source = Source.valueOf(input.readUTF())
              val extStatus = RecoveryStatus.valueOf(input.readUTF())
              check(extStatus != RecoveryStatus.CLEAR && put(source, extStatus) == null)
            }
          }
          val sourceCount = input.readInt()
          check(sourceCount in 0..Source.entries.size)
          val revisions = buildMap {
            repeat(sourceCount) {
              val source = Source.valueOf(input.readUTF())
              val revision = ProtectedRevision(
                source, input.readUTF(), RecoveryStatus.valueOf(input.readUTF()),
                input.readUTF().ifEmpty { null }, input.readUTF().ifEmpty { null },
              )
              check(validRevision(revision) && put(source, revision) == null)
            }
            check(input.read() == -1)
          }
          RecoverySnapshot(inspected, sourceExternal, revisions).also { check(it.status == state.recoveryState) }
        }
      } finally {
        bytes.fill(0)
      }
    } catch (e: Exception) {
      null
    }
  }

  private fun requireRecoverySnapshot(db: SQLiteDatabase) {
    checkNotNull(readSnapshot(db, readInstallationState(db))) { "Missing or unreadable recovery snapshot" }
  }

  private fun readInstallationState(db: SQLiteDatabase): InstallationState =
    db.rawQuery(
      "SELECT membership_revision, recovery_revision, recovery_state, pending_ref, operation_id FROM installation_lifecycle WHERE singleton = 1",
      null,
    ).use { cursor ->
      check(cursor.moveToFirst()) { "Missing installation_lifecycle row" }
      InstallationState(
        membershipRevision = cursor.getLong(0),
        recoveryRevision = cursor.getString(1),
        recoveryState = RecoveryStatus.valueOf(checkNotNull(cursor.getString(2))),
        pendingRef = cursor.getString(3),
        operationId = cursor.getString(4)?.let(UUID::fromString),
      )
    }

  private fun readLifecycleRow(db: SQLiteDatabase, accountId: UUID): AccountLifecycleRow? =
    db.rawQuery(
      "SELECT id, incarnation, state, revision, operation_id FROM account_lifecycle WHERE id = ?",
      arrayOf(accountId.toString()),
    ).use { cursor ->
      if (!cursor.moveToFirst()) return null
      AccountLifecycleRow(
        id = UUID.fromString(cursor.getString(0)),
        incarnation = UUID.fromString(cursor.getString(1)),
        state = AccountState.fromWire(cursor.getString(2)),
        revision = cursor.getLong(3),
        operationId = cursor.getString(4)?.let(UUID::fromString),
      )
    }

  private fun requireMatchingRow(
    db: SQLiteDatabase,
    record: AccountCatalog.Record,
    expectedState: AccountState,
    expectedOp: UUID?,
  ): AccountLifecycleRow {
    val row = checkNotNull(readLifecycleRow(db, record.id)) { "Unknown account ${record.id}" }
    check(row.incarnation == record.incarnation) {
      "Stale account incarnation for ${record.id}: expected ${row.incarnation}, got ${record.incarnation}"
    }
    check(row.state == expectedState) {
      "Account ${record.id} in state ${row.state}, expected $expectedState"
    }
    check(row.operationId == expectedOp) {
      "Account ${record.id} operation mismatch: expected $expectedOp, actual ${row.operationId}"
    }
    return row
  }

  private fun countActiveTransitions(db: SQLiteDatabase): Long =
    queryLong(db, "SELECT COUNT(*) FROM account_lifecycle WHERE state IN ('MIGRATING', 'REMOVING')")

  private fun checkIncarnationUnused(db: SQLiteDatabase, incarnation: UUID) {
    val idStr = incarnation.toString()
    check(queryLong(db, "SELECT COUNT(*) FROM account_lifecycle WHERE incarnation = ?", arrayOf(idStr)) == 0L) {
      "Incarnation already exists in lifecycle journal"
    }
    check(queryLong(db, "SELECT COUNT(*) FROM accounts WHERE incarnation = ?", arrayOf(idStr)) == 0L) {
      "Incarnation already exists in accounts"
    }
    check(queryLong(db, "SELECT COUNT(*) FROM retired_incarnations WHERE incarnation = ?", arrayOf(idStr)) == 0L) {
      "Incarnation was previously retired and cannot be reused"
    }
  }

  private fun conditionalUpdate(db: SQLiteDatabase, sql: String, args: Array<Any?>): Int {
    db.compileStatement(sql).use { stmt ->
      args.forEachIndexed { idx, value ->
        val pos = idx + 1
        when (value) {
          null -> stmt.bindNull(pos)
          is Long -> stmt.bindLong(pos, value)
          is Int -> stmt.bindLong(pos, value.toLong())
          is String -> stmt.bindString(pos, value)
          else -> error("Unsupported SQL argument type: ${value.javaClass.name}")
        }
      }
      return stmt.executeUpdateDelete()
    }
  }

  private fun queryLong(db: SQLiteDatabase, sql: String, args: Array<String>? = null): Long =
    db.rawQuery(sql, args).use { cursor ->
      check(cursor.moveToFirst())
      cursor.getLong(0)
    }

  // Bind the sealed payload to both identifiers so rows cannot exchange keys.
  private class BoundAccountSealer(
    record: AccountCatalog.Record,
    purpose: String,
    private val delegate: DatabaseSecretSealer,
  ) : DatabaseSecretSealer {
    private val prefix = "$purpose/${record.id}/${record.incarnation}/".toByteArray()

    override fun seal(secret: ByteArray): String {
      val payload = prefix + secret
      return try {
        delegate.seal(payload)
      } finally {
        payload.fill(0)
      }
    }

    override fun unseal(sealed: String): ByteArray {
      val payload = delegate.unseal(sealed)
      return try {
        check(payload.size == prefix.size + 32 && payload.copyOf(prefix.size).contentEquals(prefix)) {
          "Mismatched account secret"
        }
        payload.copyOfRange(prefix.size, payload.size)
      } finally {
        payload.fill(0)
      }
    }
  }
}
