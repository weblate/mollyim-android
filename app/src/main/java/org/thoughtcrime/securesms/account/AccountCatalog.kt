package org.thoughtcrime.securesms.account

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.annotation.VisibleForTesting
import org.signal.core.util.crypto.AttachmentSecret
import org.signal.storage.database.DatabaseSecretSealer
import org.signal.storage.database.DatabaseSecretStore
import org.signal.storage.database.KeystoreDatabaseSecretSealer
import org.signal.storage.keyvalue.KeyValueDatabase
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValuePersistentStorage
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.database.DraftTable
import org.thoughtcrime.securesms.database.SignalDatabase
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.UUID

/** Append-only catalog. Only opaque identifiers and sealed keys belong here. */
internal class AccountCatalog private constructor(private val context: Context, private val directory: File) {
  data class Record(val id: UUID, val incarnation: UUID)

  companion object {
    fun forApplication(context: Context): AccountCatalog {
      AccountStorage.requireAdditionalAccountStorageAllowed()
      return AccountCatalog(context.applicationContext, File(context.noBackupFilesDir, "account-storage"))
    }

    @VisibleForTesting
    fun forTesting(context: Context, fixture: UUID): AccountCatalog {
      check(BuildConfig.DEBUG)
      return AccountCatalog(context.applicationContext, File(context.noBackupFilesDir, "catalog-test-$fixture"))
    }
  }

  // Android may alias the system-managed data directory. Reject links below that boundary.
  private fun checkedChild(parent: File, name: String): File = File(parent, name).also {
    check(!Files.isSymbolicLink(it.toPath())) { "Unexpected link in account storage" }
  }

  private fun checkCatalogPath() {
    check(!Files.isSymbolicLink(checkNotNull(directory.parentFile).toPath()))
    check(!Files.isSymbolicLink(directory.toPath()))
  }

  private fun <T> catalog(action: (SQLiteDatabase) -> T): T {
    checkCatalogPath()
    check(directory.mkdirs() || directory.isDirectory)
    val file = checkedChild(directory, "catalog.db")
    val existingOwners = checkNotNull(directory.listFiles()).any { it.isDirectory }
    if (existingOwners) check(file.length() > 0) { "Missing account catalog" }
    // Android's default corruption handler deletes the database. Never discard the key catalog.
    val flags = if (existingOwners) SQLiteDatabase.OPEN_READWRITE else SQLiteDatabase.CREATE_IF_NECESSARY
    return SQLiteDatabase.openDatabase(file.path, null, flags) {
      error("Account catalog is corrupt")
    }.use { db ->
      if (!existingOwners) db.execSQL("CREATE TABLE IF NOT EXISTS accounts (id TEXT PRIMARY KEY NOT NULL, incarnation TEXT UNIQUE NOT NULL, sealed TEXT NOT NULL)")
      action(db)
    }
  }

  fun records(): List<Record> = catalog { db ->
    db.rawQuery("SELECT id, incarnation FROM accounts ORDER BY rowid", null).use { cursor ->
      buildList {
        while (cursor.moveToNext()) {
          add(Record(UUID.fromString(cursor.getString(0)), UUID.fromString(cursor.getString(1))))
        }
      }
    }
  }

  fun create(): Record {
    val record = Record(UUID.randomUUID(), UUID.randomUUID())
    val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
    val sealed = try {
      BoundSealer(record).seal(key)
    } finally {
      key.fill(0)
    }
    catalog { db ->
      db.execSQL("INSERT INTO accounts VALUES (?, ?, ?)", arrayOf(record.id.toString(), record.incarnation.toString(), sealed))
    }
    return record
  }

  fun open(record: Record): Owner {
    checkCatalogPath()
    val root = checkedChild(directory, record.id.toString())
    check(directory.isDirectory && (root.mkdir() || root.isDirectory))
    checkedChild(root, "owner.lock")
    val handle = AccountStorageBroker.open(root, record.incarnation) { lockedRoot ->
      // Revalidate after acquiring owner.lock and before touching the incarnation's data.
      val sealed = catalog { db ->
        db.rawQuery("SELECT sealed FROM accounts WHERE id = ? AND incarnation = ?", arrayOf(record.id.toString(), record.incarnation.toString())).use {
          check(it.moveToFirst()) { "Unknown or stale account" }
          checkNotNull(it.getString(0))
        }
      }
      val data = checkedChild(lockedRoot, record.incarnation.toString())
      check(data.mkdir() || data.isDirectory)
      val ownerContext = AccountDatabaseContext(context, data)
      AccountStorageBroker.Binding(SealedStore(sealed), { true }, BoundSealer(record)) { secret ->
        val database = KeyValueDatabase.createForOwner(ownerContext, secret, KeyValueDatabase.DATABASE_NAME)
        attach(database)
        database.writableDatabase
        val key = attachmentKey(record, data)
        own(AutoCloseable { key.fill(0) })
        val messages = SignalDatabase(ownerContext, secret, AttachmentSecret(null, null, key), SignalDatabase.DATABASE_NAME, CatalogMigrationDependencies(database))
        attach(messages)
        messages.rawWritableDatabase
      }
    }
    return Owner(handle)
  }

  /** Older catalog records may have key-value data only. Never replace a lost attachment key. */
  private fun attachmentKey(record: Record, data: File): ByteArray = catalog { db ->
    db.execSQL("CREATE TABLE IF NOT EXISTS attachment_keys (incarnation TEXT PRIMARY KEY NOT NULL, sealed TEXT NOT NULL)")
    val id = record.incarnation.toString()
    val sealer = BoundSealer(record, "collie-attachments-v1")
    val sealed = db.rawQuery("SELECT sealed FROM attachment_keys WHERE incarnation = ?", arrayOf(id)).use {
      if (it.moveToFirst()) checkNotNull(it.getString(0)) else null
    }
    if (sealed != null) return@catalog sealer.unseal(sealed)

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

  class Owner internal constructor(private val handle: AccountStorageBroker.Handle) : KeyValuePersistentStorage {
    override fun getDataSet(): KeyValueDataSet = AccountStorageBroker.read(handle)

    override fun writeDataSet(dataSet: KeyValueDataSet, removes: Collection<String>) =
      AccountStorageBroker.write(handle, dataSet, removes)

    fun messageCount(threadId: Long) = AccountStorageBroker.messageCount(handle, threadId)

    fun search(threadId: Long, query: String) = AccountStorageBroker.search(handle, threadId, query)

    fun drafts(threadId: Long) = AccountStorageBroker.drafts(handle, threadId)

    fun replaceDrafts(threadId: Long, drafts: List<DraftTable.Draft>) =
      AccountStorageBroker.replaceDrafts(handle, threadId, drafts)

    @VisibleForTesting
    fun withMessagesForTest(operation: (SignalDatabase) -> Unit) =
      AccountStorageBroker.withMessagesForTest(handle, operation)

    @VisibleForTesting
    fun withKeyValueForTest(operation: (KeyValueDatabase) -> Unit) =
      AccountStorageBroker.withKeyValueForTest(handle, operation)

    fun drain() = AccountStorageBroker.drain(handle)
  }

  private class SealedStore(private val sealed: String) : DatabaseSecretStore {
    override var legacyUnencryptedSecret: String?
      get() = null
      set(value) = error("No legacy secret")
    override var encryptedSecret: String?
      get() = sealed
      set(value) = error("Cannot replace a catalog key")
  }

  // Bind the sealed payload to both identifiers so rows cannot exchange keys.
  private class BoundSealer(record: Record, purpose: String = "collie-account-v1") : DatabaseSecretSealer {
    private val prefix = "$purpose/${record.id}/${record.incarnation}/".toByteArray()

    override fun seal(secret: ByteArray): String {
      val payload = prefix + secret
      return try {
        KeystoreDatabaseSecretSealer.seal(payload)
      } finally {
        payload.fill(0)
      }
    }

    override fun unseal(sealed: String): ByteArray {
      val payload = KeystoreDatabaseSecretSealer.unseal(sealed)
      return try {
        check(payload.size == prefix.size + 32 && payload.copyOf(prefix.size).contentEquals(prefix)) { "Mismatched account secret" }
        payload.copyOfRange(prefix.size, payload.size)
      } finally {
        payload.fill(0)
      }
    }
  }
}
