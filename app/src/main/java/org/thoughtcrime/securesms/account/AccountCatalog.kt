package org.thoughtcrime.securesms.account

import android.content.Context
import androidx.annotation.VisibleForTesting
import im.molly.unifiedpush.recovery.InstallationRecovery
import org.signal.core.util.crypto.AttachmentSecret
import org.signal.storage.database.DatabaseSecretSealer
import org.signal.storage.database.DatabaseSecretStore
import org.signal.storage.database.KeystoreDatabaseSecretSealer
import org.signal.storage.keyvalue.KeyValueDatabase
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.database.JobDatabase
import org.thoughtcrime.securesms.database.SignalDatabase
import java.io.File
import java.security.SecureRandom
import java.util.UUID

/** Catalog backed by [AccountLifecycleJournal]. Only opaque identifiers and sealed keys belong here. */
internal class AccountCatalog private constructor(
  private val context: Context,
  private val directory: File,
  internal val journal: AccountLifecycleJournal,
) {
  data class Record(val id: UUID, val incarnation: UUID)

  companion object {
    fun forApplication(context: Context): AccountCatalog {
      val appContext = context.applicationContext
      val dir = File(appContext.noBackupFilesDir, "account-storage")
      return AccountCatalog(appContext, dir, AccountLifecycleJournal.forApplication(appContext, dir))
    }

    @VisibleForTesting
    fun forTesting(
      context: Context,
      fixture: UUID,
      sealer: DatabaseSecretSealer = KeystoreDatabaseSecretSealer,
      legacyAccountPresent: () -> Boolean = { false },
      recoveryInspector: (Context) -> InstallationRecovery.RecoveryStatus = { InstallationRecovery.RecoveryStatus.CLEAR },
    ): AccountCatalog {
      check(BuildConfig.DEBUG)
      val appContext = context.applicationContext ?: context
      val dir = File(appContext.noBackupFilesDir, "catalog-test-$fixture")
      return AccountCatalog(
        context = appContext,
        directory = dir,
        journal = AccountLifecycleJournal.forTesting(
          context = appContext,
          directory = dir,
          sealer = sealer,
          legacyAccountPresent = legacyAccountPresent,
          recoveryInspector = recoveryInspector,
        ),
      )
    }
  }

  fun records(): List<Record> = journal.records()

  /**
   * Convenience creation path for existing isolated storage fixtures: reconciles initial
   * `RECOVERY_REQUIRED` status once, then admits atomically through [journal].
   */
  fun create(): Record {
    if (journal.installationState().recoveryState == InstallationRecovery.RecoveryStatus.RECOVERY_REQUIRED) {
      journal.reconcileRecovery()
    }
    val expectedRevision = journal.installationState().membershipRevision
    return journal.admit(expectedRevision)
  }

  fun open(record: Record): AccountStorageBroker.Runtime {
    journal.requireActive(record)
    journal.checkCatalogPath()
    val root = journal.checkedChild(directory, record.id.toString())
    check(directory.isDirectory && (root.mkdir() || root.isDirectory))
    journal.checkedChild(root, "owner.lock")
    val admissionCheck = { journal.requireActive(record) }
    return AccountStorageBroker.openRuntime(root, record.incarnation, admissionCheck) { lockedRoot ->
      // Revalidate after acquiring owner.lock and before touching the incarnation's data.
      val sealed = journal.withCatalog(write = false) { db ->
        journal.requireActive(db, record)
        db.rawQuery(
          """
          SELECT a.sealed FROM accounts a
          INNER JOIN account_lifecycle l ON a.id = l.id AND a.incarnation = l.incarnation
          WHERE a.id = ? AND a.incarnation = ? AND l.state = 'ACTIVE' AND l.operation_id IS NULL
          """.trimIndent(),
          arrayOf(record.id.toString(), record.incarnation.toString()),
        ).use {
          check(it.moveToFirst()) { "Unknown or stale account" }
          checkNotNull(it.getString(0))
        }
      }
      val data = journal.checkedChild(lockedRoot, record.incarnation.toString())
      check(data.mkdir() || data.isDirectory)
      val ownerContext = AccountDatabaseContext(context, data)
      AccountStorageBroker.Binding(SealedStore(sealed), { true }, journal.boundSealer(record)) { secret ->
        val database = KeyValueDatabase.createForOwner(ownerContext, secret, KeyValueDatabase.DATABASE_NAME)
        attach(database)
        database.writableDatabase
        val key = attachmentKey(record, data)
        own(AutoCloseable { key.fill(0) })
        val messages = SignalDatabase(ownerContext, secret, AttachmentSecret(null, null, key), SignalDatabase.DATABASE_NAME, CatalogMigrationDependencies(database))
        attach(messages)
        messages.rawWritableDatabase
        attach(JobDatabase(ownerContext, secret))
      }
    }
  }

  /** Older catalog records may have key-value data only. Never replace a lost attachment key. */
  private fun attachmentKey(record: Record, data: File): ByteArray = journal.withCatalog(write = true) { db ->
    journal.requireActive(db, record)
    val id = record.incarnation.toString()
    val sealer = journal.boundSealer(record, "collie-attachments-v1")
    val sealed = db.rawQuery("SELECT sealed FROM attachment_keys WHERE incarnation = ?", arrayOf(id)).use {
      if (it.moveToFirst()) checkNotNull(it.getString(0)) else null
    }
    if (sealed != null) return@withCatalog sealer.unseal(sealed)

    check(checkNotNull(data.list()).all { it == KeyValueDatabase.DATABASE_NAME || it.startsWith(KeyValueDatabase.DATABASE_NAME + "-") }) {
      "Missing attachment key for existing account storage"
    }
    val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
    try {
      db.execSQL("INSERT INTO attachment_keys VALUES (?, ?)", arrayOf(id, sealer.seal(key)))
      key
    } catch (failure: Throwable) {
      key.fill(0)
      throw failure
    }
  }

  private class SealedStore(private val sealed: String) : DatabaseSecretStore {
    override var legacyUnencryptedSecret: String?
      get() = null
      set(value) = error("No legacy secret")
    override var encryptedSecret: String?
      get() = sealed
      set(value) = error("Cannot replace a catalog key")
  }
}
