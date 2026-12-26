package org.thoughtcrime.securesms.account

import androidx.annotation.VisibleForTesting
import org.signal.storage.database.DatabaseSecret
import org.signal.storage.database.DatabaseSecretLifetime
import org.signal.storage.database.DatabaseSecretSealer
import org.signal.storage.database.DatabaseSecretStore
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValueDatabase
import org.signal.storage.keyvalue.KeyValuePersistentStorage
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.database.DraftTable
import org.thoughtcrime.securesms.database.JobDatabase
import org.thoughtcrime.securesms.database.SearchTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.jobmanager.persistence.ConstraintSpec
import org.thoughtcrime.securesms.jobmanager.persistence.FullSpec
import org.thoughtcrime.securesms.jobmanager.persistence.JobSpec
import org.thoughtcrime.securesms.jobmanager.persistence.JobStorage
import org.thoughtcrime.securesms.jobs.FastJobStorage
import org.thoughtcrime.securesms.jobs.MinimalJobSpec
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.function.Predicate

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
    fun attach(database: JobDatabase)
  }

  private class Entry(
    val handle: Handle,
    val admissionCheck: () -> Unit,
  ) : Resources {
    val ready = CompletableFuture<Unit>()
    val drained = CompletableFuture<Unit>()
    var lifetime: DatabaseSecretLifetime? = null
    var keyValue: KeyValueDatabase? = null
    var messages: SignalDatabase? = null
    var jobs: FastJobStorage? = null
    val runtime = Runtime(handle)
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

    override fun attach(database: JobDatabase) {
      check(messages != null && jobs == null)
      jobs = FastJobStorage(own(database)).apply { init() }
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
  private val maintenance = mutableSetOf<File>()

  /** Reserve before opening owner.lock. Closing a competing descriptor in this process can
   * release a live POSIX lock. Never enter while holding the catalog writer. */
  fun <T> withDrainedRoot(root: File, operation: () -> T): T = nonRecursive {
    val canonical = root.canonicalFile
    synchronized(entries) {
      check(canonical !in entries && maintenance.add(canonical)) { "Account is still in use" }
    }
    try {
      RandomAccessFile(File(canonical, "owner.lock"), "rw").use { file ->
        checkNotNull(file.channel.tryLock()) { "Account still owned by another process" }.use {
          operation()
        }
      }
    } finally {
      synchronized(entries) { maintenance.remove(canonical) }
    }
  }

  fun open(
    root: File,
    incarnation: UUID,
    admissionCheck: () -> Unit = {},
    bind: (File) -> Binding,
  ): Handle = nonRecursive {
    val canonical = root.canonicalFile
    val handle = Handle(canonical, incarnation)
    val entry = synchronized(entries) {
      check(canonical !in maintenance) { "Account is being updated" }
      entries.getOrPut(canonical) { Entry(handle, admissionCheck) }.also {
        check(it.accepting && it.handle.incarnation == incarnation) { "Store unavailable or replaced" }
      }
    }
    if (entry.handle === handle) {
      var initializingSecret = false
      try {
        val file = entry.own(RandomAccessFile(File(canonical, "owner.lock"), "rw"))
        entry.own(checkNotNull(file.channel.tryLock()) { "Store already owned" })
        // Verify lifecycle admission after owner.lock acquisition and before reading keys.
        entry.admissionCheck()
        val binding = bind(canonical)
        entry.lifetime = DatabaseSecretLifetime(binding.store, binding.databaseExists, binding.sealer)
        initializingSecret = true
        val secret = checkNotNull(entry.lifetime).getOrCreateDatabaseSecret()
        initializingSecret = false
        borrow(secret) { binding.openHelpers(entry, it) }
        // Final lifecycle admission check before publishing the runtime.
        entry.admissionCheck()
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
      // Existing-entry reuse must still recheck lifecycle admission outside entries monitor.
      entry.admissionCheck()
      if (admissionCheck !== entry.admissionCheck) {
        admissionCheck()
      }
    }
    synchronized(entries) { active(entry.handle).handle }
  }

  fun <T> withSecret(handle: Handle, operation: (DatabaseSecret) -> T): T = lease(handle) {
    check(it.keyValue == null) { "Bound database owners only support typed operations" }
    borrow(checkNotNull(it.lifetime).getOrCreateDatabaseSecret(), operation)
  }

  fun openRuntime(
    root: File,
    incarnation: UUID,
    admissionCheck: () -> Unit = {},
    bind: (File) -> Binding,
  ): Runtime {
    val handle = open(root, incarnation, admissionCheck, bind)
    // Open already revalidated before publication. A second fallible admission here
    // could strand a just-published owner with no handle available to drain it.
    return synchronized(entries) {
      val entry = active(handle)
      checkNotNull(entry.jobs)
      entry.runtime
    }
  }

  /** One capability per unlock. Retained callbacks only keep the handle, never open resources. */
  class Runtime internal constructor(private val handle: Handle) : KeyValuePersistentStorage {
    val jobs: JobStorage = RuntimeJobs(handle)

    override fun getDataSet(): KeyValueDataSet = lease(handle) { checkNotNull(it.keyValue).getDataSet() }

    override fun writeDataSet(dataSet: KeyValueDataSet, removes: Collection<String>) = lease(handle) {
      checkNotNull(it.keyValue).writeDataSet(dataSet, removes)
    }

    fun messageCount(threadId: Long) = lease(handle) {
      checkNotNull(it.messages).messageTable.getMessageCountForThread(threadId)
    }

    fun search(threadId: Long, query: String): List<Long> = lease(handle) {
      checkNotNull(it.messages).searchTable.queryMessages(query, threadId)?.use { cursor ->
        val column = cursor.getColumnIndexOrThrow(SearchTable.MESSAGE_ID)
        buildList {
          while (cursor.moveToNext()) add(cursor.getLong(column))
        }
      }.orEmpty()
    }

    fun drafts(threadId: Long) = lease(handle) {
      checkNotNull(it.messages).draftTable.getDrafts(threadId)
    }

    fun replaceDrafts(threadId: Long, drafts: List<DraftTable.Draft>) = lease(handle) {
      checkNotNull(it.messages).draftTable.replaceDrafts(threadId, drafts)
    }

    @VisibleForTesting
    fun withMessagesForTest(operation: (SignalDatabase) -> Unit) = lease(handle) {
      check(BuildConfig.DEBUG)
      operation(checkNotNull(it.messages))
    }

    @VisibleForTesting
    fun withKeyValueForTest(operation: (KeyValueDatabase) -> Unit) = lease(handle) {
      check(BuildConfig.DEBUG)
      operation(checkNotNull(it.keyValue))
    }

    fun threadForMessage(messageId: Long) = lease(handle) {
      checkNotNull(it.messages).messageTable.getThreadIdForMessage(messageId)
    }

    fun drain() = AccountStorageBroker.drain(handle)
  }

  // JobController retains its JobStorage between calls. Check the original epoch for every
  // access, including late completions. Never hand out FastJobStorage or its database.
  private class RuntimeJobs(private val handle: Handle) : JobStorage {
    private fun <T> access(operation: (JobStorage) -> T): T = lease(handle) { operation(checkNotNull(it.jobs)) }

    // The broker initializes the cache exactly once, before publishing the runtime.
    override fun init() = access { Unit }
    override fun insertJobs(fullSpecs: List<FullSpec>) = access { it.insertJobs(fullSpecs) }
    override fun getJobSpec(id: String) = access { it.getJobSpec(id) }
    override fun getAllMatchingFilter(predicate: Predicate<JobSpec>) = access { it.getAllMatchingFilter(predicate) }
    override fun getAllMinimalJobSpecsMatchingFilter(predicate: Predicate<MinimalJobSpec>) = access { it.getAllMinimalJobSpecsMatchingFilter(predicate) }

    // JobController synchronously asks for the candidate's constraints inside its filter.
    // Share only that snapshot on this adapter and thread. Other broker calls stay forbidden.
    private val candidate = ThreadLocal<Pair<String, List<ConstraintSpec>>>()

    override fun getNextEligibleJob(currentTime: Long, filter: (MinimalJobSpec) -> Boolean) = access { storage ->
      storage.getNextEligibleJob(currentTime) { job ->
        candidate.set(job.id to storage.getConstraintSpecs(job.id).toList())
        try {
          filter(job)
        } finally {
          candidate.remove()
        }
      }
    }

    override fun getConstraintSpecs(jobId: String): List<ConstraintSpec> {
      candidate.get()?.let { (id, constraints) -> if (id == jobId) return constraints }
      return access { it.getConstraintSpecs(jobId).toList() }
    }


    override fun getEligibleJobCount(currentTime: Long) = access { it.getEligibleJobCount(currentTime) }
    override fun getJobsInQueue(queue: String) = access { it.getJobsInQueue(queue) }
    override fun getJobCountForFactory(factoryKey: String) = access { it.getJobCountForFactory(factoryKey) }
    override fun getJobCountForFactoryAndQueue(factoryKey: String, queueKey: String) = access { it.getJobCountForFactoryAndQueue(factoryKey, queueKey) }
    override fun areQueuesEmpty(queueKeys: Set<String>) = access { it.areQueuesEmpty(queueKeys) }
    override fun areFactoriesEmpty(factoryKeys: Set<String>) = access { it.areFactoriesEmpty(factoryKeys) }
    override fun markJobAsRunning(id: String, currentTime: Long) = access { it.markJobAsRunning(id, currentTime) }
    override fun updateJobAfterRetry(id: String, currentTime: Long, runAttempt: Int, nextBackoffInterval: Long, serializedData: ByteArray?) = access { it.updateJobAfterRetry(id, currentTime, runAttempt, nextBackoffInterval, serializedData) }
    override fun updateAllJobsToBePending() = access { it.updateAllJobsToBePending() }
    override fun updateJobs(jobSpecs: List<JobSpec>) = access { it.updateJobs(jobSpecs) }
    override fun transformJobs(transformer: (JobSpec) -> JobSpec) = access { it.transformJobs(transformer) }
    override fun deleteJob(id: String) = access { it.deleteJob(id) }
    override fun deleteJobs(ids: List<String>) = access { it.deleteJobs(ids) }
    override fun getDependencySpecsThatDependOnJob(jobSpecId: String) = access { it.getDependencySpecsThatDependOnJob(jobSpecId) }
    override fun debugGetJobSpecs(limit: Int) = access { it.debugGetJobSpecs(limit) }
    override fun debugGetConstraintSpecs(limit: Int) = access { it.debugGetConstraintSpecs(limit) }
    override fun debugGetAllDependencySpecs() = access { it.debugGetAllDependencySpecs() }
    override fun debugAdditionalDetails() = access { it.debugAdditionalDetails() }
  }

  private fun <T> lease(handle: Handle, operation: (Entry) -> T): T = nonRecursive {
    val entry = synchronized(entries) {
      active(handle).also { it.users++ }
    }
    try {
      // Recheck lifecycle admission on every new operation lease outside entries monitor.
      entry.admissionCheck()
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
    entry.jobs = null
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
