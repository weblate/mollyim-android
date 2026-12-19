package org.thoughtcrime.securesms.account

import androidx.annotation.VisibleForTesting
import org.signal.storage.database.DatabaseSecret
import org.signal.storage.database.DatabaseSecretLifetime
import org.signal.storage.database.DatabaseSecretSealer
import org.signal.storage.database.DatabaseSecretStore
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValueDatabase
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.database.DraftTable
import org.thoughtcrime.securesms.database.SearchTable
import org.thoughtcrime.securesms.database.SignalDatabase
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * Worker-thread lifecycle for one physical store per stable, app-private root.
 * Only a trusted storage factory may choose the root and incarnation. The root must
 * survive replacement, and its lock file must never be renamed or unlinked.
 * No legacy store participates yet. Never retain a secret beyond [withSecret].
 */
internal object AccountStorageBroker {
  // Identity is the unlock epoch. A stale handle retains neither the cache nor its owner.
  class Handle internal constructor(internal val root: File, internal val incarnation: UUID)

  /** Bind adapters only. The broker initializes the secret before invoking [openHelpers]. */
  class Binding(
    val store: DatabaseSecretStore,
    val databaseExists: () -> Boolean,
    val sealer: DatabaseSecretSealer,
    val openHelpers: Resources.(DatabaseSecret) -> Unit = {}
  )

  interface Resources {
    /** Register each helper as soon as acquired, including during partial initialization. */
    fun <T : AutoCloseable> own(resource: T): T
    fun attach(database: KeyValueDatabase)
    fun attach(database: SignalDatabase)
  }

  private class Entry(val handle: Handle) : Resources {
    val ready = CompletableFuture<Unit>()
    val drained = CompletableFuture<Unit>()
    var lifetime: DatabaseSecretLifetime? = null
    var keyValue: KeyValueDatabase? = null
    var messages: SignalDatabase? = null
    var accepting = true
    var users = 0
    private val acquired = mutableListOf<AutoCloseable>()

    override fun <T : AutoCloseable> own(resource: T): T {
      check(!ready.isDone) { "Resource registration outside initialization" }
      acquired.add(resource)
      return resource
    }

    override fun attach(database: KeyValueDatabase) {
      check(keyValue == null)
      keyValue = own(database)
    }

    override fun attach(database: SignalDatabase) {
      check(keyValue != null && messages == null)
      messages = own(database)
    }

    fun release() {
      // The lock is acquired first. Stop on failure so it stays held for an incomplete drain.
      while (acquired.isNotEmpty()) {
        acquired.last().close()
        acquired.removeAt(acquired.lastIndex)
      }
    }
  }

  private val entries = mutableMapOf<File, Entry>()
  private val inCallback = ThreadLocal<Boolean>()

  fun open(root: File, incarnation: UUID, bind: (File) -> Binding): Handle = nonRecursive {
    val canonical = root.canonicalFile
    val handle = Handle(canonical, incarnation)
    val entry = synchronized(entries) {
      entries.getOrPut(canonical) { Entry(handle) }.also {
        check(it.accepting && it.handle.incarnation == incarnation) { "Store unavailable or replaced" }
      }
    }
    if (entry.handle === handle) {
      var initializingSecret = false
      try {
        val file = entry.own(RandomAccessFile(File(canonical, "owner.lock"), "rw"))
        entry.own(checkNotNull(file.channel.tryLock()) { "Store already owned" })
        val binding = bind(canonical)
        entry.lifetime = DatabaseSecretLifetime(binding.store, binding.databaseExists, binding.sealer)
        initializingSecret = true
        val secret = checkNotNull(entry.lifetime).getOrCreateDatabaseSecret()
        initializingSecret = false
        borrow(secret) { binding.openHelpers(entry, it) }
        entry.ready.complete(Unit)
      } catch (failure: Throwable) {
        synchronized(entries) { entry.accepting = false }
        try {
          // A failed preference commit may have published an unpersisted key in memory.
          // Never reopen that store with a fresh lifetime in this process.
          release(entry, quarantine = initializingSecret)
        } catch (cleanup: Throwable) {
          if (cleanup !== failure) failure.addSuppressed(cleanup)
        } finally {
          entry.ready.completeExceptionally(failure)
        }
        throw failure
      }
    } else {
      entry.ready.join()
      synchronized(entries) { check(entry.accepting) { "Store closed during open" } }
    }
    entry.handle
  }

  fun <T> withSecret(handle: Handle, operation: (DatabaseSecret) -> T): T = lease(handle) {
    check(it.keyValue == null) { "Bound database owners only support typed operations" }
    borrow(checkNotNull(it.lifetime).getOrCreateDatabaseSecret(), operation)
  }

  fun read(handle: Handle): KeyValueDataSet = lease(handle) { checkNotNull(it.keyValue).getDataSet() }

  fun write(handle: Handle, data: KeyValueDataSet, removes: Collection<String>) = lease(handle) {
    checkNotNull(it.keyValue).writeDataSet(data, removes)
  }

  fun messageCount(handle: Handle, threadId: Long) = lease(handle) {
    checkNotNull(it.messages).messageTable.getMessageCountForThread(threadId)
  }

  fun search(handle: Handle, threadId: Long, query: String): List<Long> = lease(handle) {
    checkNotNull(it.messages).searchTable.queryMessages(query, threadId)?.use { cursor ->
      val column = cursor.getColumnIndexOrThrow(SearchTable.MESSAGE_ID)
      buildList {
        while (cursor.moveToNext()) add(cursor.getLong(column))
      }
    }.orEmpty()
  }

  fun drafts(handle: Handle, threadId: Long) = lease(handle) {
    checkNotNull(it.messages).draftTable.getDrafts(threadId)
  }

  fun replaceDrafts(handle: Handle, threadId: Long, drafts: List<DraftTable.Draft>) = lease(handle) {
    checkNotNull(it.messages).draftTable.replaceDrafts(threadId, drafts)
  }

  @VisibleForTesting
  fun withMessagesForTest(handle: Handle, operation: (SignalDatabase) -> Unit) = lease(handle) {
    check(BuildConfig.DEBUG)
    operation(checkNotNull(it.messages))
  }

  @VisibleForTesting
  fun withKeyValueForTest(handle: Handle, operation: (KeyValueDatabase) -> Unit) = lease(handle) {
    check(BuildConfig.DEBUG)
    operation(checkNotNull(it.keyValue))
  }

  private fun <T> lease(handle: Handle, operation: (Entry) -> T): T = nonRecursive {
    val entry = synchronized(entries) {
      active(handle).also { it.users++ }
    }
    try {
      operation(entry)
    } finally {
      val drained = synchronized(entries) { --entry.users == 0 && !entry.accepting }
      if (drained) entry.drained.complete(Unit)
    }
  }

  // DatabaseSecret.asBytes exposes its backing array. Never lend the cache itself.
  private fun <T> borrow(secret: DatabaseSecret, operation: (DatabaseSecret) -> T): T {
    val bytes = secret.asBytes().copyOf()
    return try {
      operation(DatabaseSecret.fromBytes(bytes))
    } finally {
      bytes.fill(0)
    }
  }

  /** Revoke every copy of this handle, then wait for admitted work before closing helpers. */
  fun drain(handle: Handle) = nonRecursive {
    val entry = synchronized(entries) {
      active(handle).also { it.accepting = false }
    }
    if (synchronized(entries) { entry.users > 0 }) entry.drained.join()
    release(entry)
  }

  private fun active(handle: Handle): Entry {
    val entry = entries[handle.root]
    check(entry != null && entry.handle === handle && entry.accepting) { "Store locked or stale handle" }
    return entry
  }

  private fun release(entry: Entry, quarantine: Boolean = false) {
    entry.release()
    entry.messages = null
    entry.keyValue = null
    entry.lifetime = null
    if (!quarantine) synchronized(entries) { entries.remove(entry.handle.root) }
  }

  // A factory waiting for its own open, or an operation draining itself, would deadlock.
  private inline fun <T> nonRecursive(block: () -> T): T {
    check(inCallback.get() != true) { "Recursive storage broker call" }
    inCallback.set(true)
    return try {
      block()
    } finally {
      inCallback.remove()
    }
  }
}
