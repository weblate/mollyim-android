package org.thoughtcrime.securesms.database

import android.app.Application
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.test.core.app.ApplicationProvider
import org.signal.core.util.crypto.AttachmentSecret
import org.signal.storage.database.DatabaseSecret
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import net.zetetic.database.sqlcipher.SQLiteDatabase as CipherDatabase
import net.zetetic.database.sqlcipher.SQLiteTransactionListener

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class DatabaseObserverOwnerTest {
  // Model SQLCipher's outer transaction listener and nested success propagation while exercising
  // the production SQLiteDatabase callback queue and DatabaseObserver executor.
  private class Connection {
    private var depth = 0
    private var successful = mutableListOf<Boolean>()
    private var childFailed = mutableListOf<Boolean>()
    var failBegin = false
    var failEnd = false
    private lateinit var listener: SQLiteTransactionListener
    private val cipher = mockk<CipherDatabase>()
    val db = SQLiteDatabase(cipher)
    val anotherWrapper = SQLiteDatabase(cipher)

    init {
      every { cipher.inTransaction() } answers { depth > 0 }
      every { cipher.beginTransactionWithListener(any<SQLiteTransactionListener>()) } answers {
        if (failBegin) throw IllegalStateException("begin")
        listener = firstArg()
        depth++
        successful.add(false)
        childFailed.add(false)
        listener.onBegin()
      }
      every { cipher.beginTransaction() } answers { depth++; successful.add(false); childFailed.add(false) }
      every { cipher.setTransactionSuccessful() } answers { successful[depth - 1] = true }
      every { cipher.endTransaction() } answers {
        val marked = successful.removeAt(depth - 1)
        val success = marked && !childFailed.removeAt(depth - 1)
        depth--
        if (depth > 0 && !success) childFailed[depth - 1] = true
        if (depth == 0) {
          if (success) listener.onCommit() else listener.onRollback()
          if (failEnd) throw IllegalStateException("end")
        }
      }
    }
  }

  private fun helper(connection: Connection): SignalDatabase = object : SignalDatabase(
    ApplicationProvider.getApplicationContext(),
    DatabaseSecret.fromBytes(ByteArray(32)),
    AttachmentSecret(null, null, ByteArray(32))
  ) {
    override val signalWritableDatabase: SQLiteDatabase get() = connection.anotherWrapper
  }

  @Test
  fun concurrentHelperTransactionsKeepCallbacksSeparate() {
    val first = helper(Connection())
    val second = helper(Connection())
    val ready = CountDownLatch(2)
    val callbacks = AtomicInteger()
    val executor = Executors.newFixedThreadPool(2)
    try {
      val jobs = listOf(first, second).map { owner ->
        executor.submit {
          owner.withTransaction { db ->
            db.runPostSuccessfulTransaction("same") { callbacks.incrementAndGet() }
            ready.countDown()
            check(ready.await(10, TimeUnit.SECONDS))
          }
        }
      }
      jobs.forEach { it.get(20, TimeUnit.SECONDS) }
      assertEquals(2, callbacks.get())
    } finally {
      executor.shutdownNow()
    }
  }

  @Test
  fun helperTransactionUsesItsOwnConnectionAndLegacyFacadeUsesGlobal() {
    val a = Connection()
    val b = Connection()
    val global = helper(a)
    val target = helper(b)
    val field = SignalDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }
    val previous = field.get(null)
    SignalDatabase.setSignalDatabaseInstanceForTesting(global)
    val events = mutableListOf<String>()
    try {
      target.withTransaction { db ->
        db.runPostSuccessfulTransaction("same") { events.add("target") }
        target.withTransaction { b.db.runPostSuccessfulTransaction("same") { events.add("duplicate") } }
        SignalDatabase.runInTransaction { it.runPostSuccessfulTransaction("same") { events.add("global") } }
        assertEquals(listOf("global"), events)
      }
      try {
        target.withTransaction { db ->
          db.runPostSuccessfulTransaction { events.add("rolled back") }
          throw IllegalStateException("rollback")
        }
      } catch (_: IllegalStateException) { }
      assertEquals(listOf("global", "target"), events)
    } finally {
      field.set(null, previous)
    }
  }

  @Test
  fun transactionEdgesAndQueueCleanup() {
    val a = Connection()
    val b = Connection()
    val events = mutableListOf<String>()
    a.db.runPostSuccessfulTransaction("outside") { events.add("outside") }
    a.db.beginTransaction()
    a.db.beginTransaction()
    a.anotherWrapper.runPostSuccessfulTransaction("key") { events.add("rollback") }
    a.db.setTransactionSuccessful()
    a.db.endTransaction()
    a.db.endTransaction()
    a.db.beginTransaction()
    a.db.beginTransaction()
    a.db.runPostSuccessfulTransaction("key") { events.add("child failure") }
    a.db.endTransaction()
    a.db.setTransactionSuccessful()
    a.db.endTransaction()
    a.db.beginTransaction()
    a.db.runPostSuccessfulTransaction("key") { events.add("a") }
    a.anotherWrapper.runPostSuccessfulTransaction("key") { events.add("duplicate") }
    b.failBegin = true
    try { b.db.beginTransaction() } catch (_: IllegalStateException) { }
    b.failBegin = false
    b.db.beginTransaction()
    b.db.runPostSuccessfulTransaction("key") { events.add("b") }
    b.db.setTransactionSuccessful()
    b.db.endTransaction()
    a.db.setTransactionSuccessful()
    a.db.endTransaction()
    a.failEnd = true
    a.db.beginTransaction()
    a.db.runPostSuccessfulTransaction { events.add("failed end") }
    a.db.setTransactionSuccessful()
    try { a.db.endTransaction() } catch (_: IllegalStateException) { }
    a.failEnd = false
    a.db.beginTransaction()
    a.db.runPostSuccessfulTransaction { events.add("next") }
    a.db.setTransactionSuccessful()
    a.db.endTransaction()
    a.db.beginTransaction()
    a.db.runPostSuccessfulTransaction { throw IllegalStateException("callback") }
    a.db.runPostSuccessfulTransaction { events.add("after exception") }
    a.db.setTransactionSuccessful()
    try { a.db.endTransaction() } catch (_: IllegalStateException) { }
    a.db.beginTransaction()
    a.db.runPostSuccessfulTransaction { events.add("clean") }
    a.db.setTransactionSuccessful()
    a.db.endTransaction()
    assertEquals(listOf("outside", "b", "a", "next", "clean"), events)
  }

  @Test
  fun ownerNotificationsWaitForOutermostCommitAndDoNotLeakBetweenConnections() {
    val connectionA = Connection()
    val a = connectionA.db
    val b = Connection().db
    val global = mockk<SignalDatabase>()
    every { global.signalWritableDatabase } returns b
    val field = SignalDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }
    val previous = field.get(null)
    SignalDatabase.setSignalDatabaseInstanceForTesting(global)
    val observer = DatabaseObserver()
    var events = 0
    observer.registerConversationListObserver { events++ }
    observer.flush()
    try {
      a.beginTransaction()
      observer.notifyConversationListListeners(connectionA.anotherWrapper)
      observer.flush()
      assertEquals(0, events)
      a.endTransaction()
      observer.flush()
      assertEquals(0, events)

      a.beginTransaction()
      a.beginTransaction()
      observer.notifyConversationListListeners(connectionA.anotherWrapper)
      a.setTransactionSuccessful()
      a.endTransaction()
      observer.flush()
      assertEquals(0, events)
      // A second connection committing the same dedupe key must not drain A's queue.
      b.beginTransaction()
      observer.notifyConversationListListeners()
      b.setTransactionSuccessful()
      b.endTransaction()
      observer.flush()
      assertEquals(1, events)
      a.setTransactionSuccessful()
      a.endTransaction()
      observer.flush()
      assertEquals(2, events)
    } finally {
      field.set(null, previous)
    }
  }
}
