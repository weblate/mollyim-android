/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.testing.JdbcSqliteDatabase
import org.thoughtcrime.securesms.testing.TestSignalDatabase
import org.thoughtcrime.securesms.testing.TestSignalSQLiteDatabase

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class DatabaseTableTest {

  @Test
  fun referenceTablesBelongToTheirDatabase() {
    val first = createDatabase(SignalDatabase.DATABASE_NAME)
    val second = createDatabase(SignalDatabase.DATABASE_NAME)
    val snapshot = createDatabase("remote-signal-snapshot.db")

    try {
      assertTrue(first.recipientIdDatabaseTables.isNotEmpty())
      assertTrue(first.threadIdDatabaseTables.isNotEmpty())
      assertTrue(second.recipientIdDatabaseTables.isNotEmpty())
      assertTrue(second.threadIdDatabaseTables.isNotEmpty())
      assertTrue(first.recipientIdDatabaseTables.intersect(second.recipientIdDatabaseTables).isEmpty())
      assertTrue(first.threadIdDatabaseTables.intersect(second.threadIdDatabaseTables).isEmpty())
      assertTrue(snapshot.recipientIdDatabaseTables.isEmpty())
      assertTrue(snapshot.threadIdDatabaseTables.isEmpty())
    } finally {
      first.close()
      second.close()
      snapshot.close()
    }
  }

  @Test
  fun registryRewritesStayOnTheirConnectionAndRollBackTogether() {
    val first = createDatabase(SignalDatabase.DATABASE_NAME)
    val second = createDatabase(SignalDatabase.DATABASE_NAME)
    try {
      for (helper in listOf(first, second)) {
        // Use small real SQLite tables so this exercises dispatch and transaction ownership
        // without relying on application globals used by the full merge flow.
        helper.recipientIdDatabaseTables.clear()
        helper.threadIdDatabaseTables.clear()
        helper.signalWritableDatabase.execSQL("CREATE TABLE initiating (id INTEGER)")
        helper.signalWritableDatabase.execSQL("CREATE TABLE dependent (recipient INTEGER, thread INTEGER)")
        helper.signalWritableDatabase.execSQL("INSERT INTO initiating VALUES (1)")
        helper.signalWritableDatabase.execSQL("INSERT INTO dependent VALUES (1, 1)")
        TestReference(helper)
      }

      fun rewrite(helper: TestSignalDatabase, target: Long, commit: Boolean) {
        val db = helper.signalWritableDatabase
        db.beginTransaction()
        try {
          db.execSQL("UPDATE initiating SET id = $target WHERE id = 1")
          helper.recipientIdDatabaseTables.forEach { it.remapRecipient(RecipientId.from(1), RecipientId.from(target)) }
          helper.threadIdDatabaseTables.forEach { it.remapThread(1, target) }
          if (commit) db.setTransactionSuccessful()
        } finally {
          db.endTransaction()
        }
      }
      fun values(helper: TestSignalDatabase): List<Long> =
        helper.signalReadableDatabase.rawQuery("SELECT initiating.id, dependent.recipient, dependent.thread FROM initiating, dependent", null).use {
          check(it.moveToFirst())
          listOf(it.getLong(0), it.getLong(1), it.getLong(2))
        }

      rewrite(first, 2, false)
      assertEquals(listOf(1L, 1L, 1L), values(first))
      assertEquals(listOf(1L, 1L, 1L), values(second))
      rewrite(first, 2, true)
      assertEquals(listOf(2L, 2L, 2L), values(first))
      assertEquals(listOf(1L, 1L, 1L), values(second))
      rewrite(second, 3, true)
      assertEquals(listOf(2L, 2L, 2L), values(first))
      assertEquals(listOf(3L, 3L, 3L), values(second))
    } finally {
      first.close()
      second.close()
    }
  }

  @Test
  fun threadMergeUsesOriginatingConnectionAndRollsBack() {
    val first = createDatabase(SignalDatabase.DATABASE_NAME)
    val second = createDatabase(SignalDatabase.DATABASE_NAME)
    val instanceField = SignalDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }
    val previousInstance = instanceField.get(null)
    SignalDatabase.setSignalDatabaseInstanceForTesting(second)
    try {
      for (helper in listOf(first, second)) {
        helper.threadIdDatabaseTables.clear()
        helper.signalWritableDatabase.execSQL(ThreadTable.CREATE_TABLE)
        RemappedRecordTables.CREATE_TABLE.forEach { helper.signalWritableDatabase.execSQL(it) }
        helper.signalWritableDatabase.execSQL("CREATE TABLE dependent (recipient INTEGER, thread INTEGER)")
        helper.signalWritableDatabase.execSQL("INSERT INTO dependent VALUES (2, 20)")
        helper.signalWritableDatabase.execSQL("INSERT INTO thread (_id, recipient_id, expires_in) VALUES (10, 1, 0), (20, 2, 0)")
        TestReference(helper)
      }
      fun merge(commit: Boolean, fail: Boolean = false) {
        val db = first.signalWritableDatabase
        db.beginTransaction()
        try {
          first.threadTable.merge(RecipientId.from(1), RecipientId.from(2))
          if (fail) throw IllegalStateException("injected failure after merge")
          if (commit) db.setTransactionSuccessful()
        } finally {
          db.endTransaction()
        }
      }
      fun state(helper: TestSignalDatabase): List<Long> =
        helper.signalReadableDatabase.rawQuery("SELECT (SELECT count(*) FROM thread), thread, (SELECT count(*) FROM remapped_threads) FROM dependent", null).use {
          check(it.moveToFirst())
          listOf(it.getLong(0), it.getLong(1), it.getLong(2))
        }
      try {
        merge(commit = true, fail = true)
        throw AssertionError("Expected injected failure")
      } catch (expected: IllegalStateException) {
        assertEquals("injected failure after merge", expected.message)
      }
      assertEquals(listOf(2L, 20L, 0L), state(first))
      assertEquals(listOf(2L, 20L, 0L), state(second))
      merge(true)
      assertEquals(listOf(1L, 10L, 1L), state(first))
      assertEquals(listOf(2L, 20L, 0L), state(second))
    } finally {
      instanceField.set(null, previousInstance)
      first.close()
      second.close()
    }
  }

  @Test
  fun threadLookupsFollowOwnerAndTransactionState() {
    val first = createDatabase(SignalDatabase.DATABASE_NAME)
    val second = createDatabase(SignalDatabase.DATABASE_NAME)
    val instanceField = SignalDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }
    val previous = instanceField.get(null)
    val primary = RecipientId.from(1)
    val secondary = RecipientId.from(2)
    try {
      for ((helper, threadId) in listOf(first to 20, second to 30)) {
        helper.signalWritableDatabase.execSQL(ThreadTable.CREATE_TABLE)
        helper.signalWritableDatabase.execSQL("INSERT INTO thread (_id, recipient_id, expires_in) VALUES ($threadId, 2, 0)")
      }
      SignalDatabase.setSignalDatabaseInstanceForTesting(second)
      assertEquals(20L, first.threadTable.getThreadIdFor(secondary))
      assertEquals(30L, second.threadTable.getThreadIdFor(secondary))

      fun reassign(commit: Boolean) {
        val db = first.signalWritableDatabase
        db.beginTransaction()
        try {
          first.threadTable.merge(primary, secondary)
          assertEquals(20L, first.threadTable.getThreadIdFor(primary))
          assertEquals(null, first.threadTable.getThreadIdFor(secondary))
          assertEquals(30L, second.threadTable.getThreadIdFor(secondary))
          if (commit) db.setTransactionSuccessful()
        } finally {
          db.endTransaction()
        }
      }
      reassign(false)
      assertEquals(null, first.threadTable.getThreadIdFor(primary))
      assertEquals(20L, first.threadTable.getThreadIdFor(secondary))
      reassign(true)
      assertEquals(20L, first.threadTable.getThreadIdFor(primary))
      assertEquals(null, first.threadTable.getThreadIdFor(secondary))
      assertEquals(30L, SignalDatabase.threads.getThreadIdFor(secondary))
      first.threadTable.clearCache()
      assertEquals(20L, first.threadTable.getThreadIdFor(primary))
    } finally {
      instanceField.set(null, previous)
      first.close()
      second.close()
    }
  }

  @Test
  fun clearingMissingSnippetNotifiesOnlyAfterOwningTransactionCommits() {
    val global = createDatabase(SignalDatabase.DATABASE_NAME)
    val owner = createDatabase(SignalDatabase.DATABASE_NAME)
    val db = owner.signalWritableDatabase as TestSignalSQLiteDatabase
    db.deferPostTransactionTasks = true
    val instanceField = SignalDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }
    val previous = instanceField.get(null)
    val observer = DatabaseObserver()
    var notifications = 0

    mockkStatic(AppDependencies::class)
    SignalDatabase.setSignalDatabaseInstanceForTesting(global)
    try {
      val application = ApplicationProvider.getApplicationContext<Application>()
      every { AppDependencies.application } returns application
      every { AppDependencies.databaseObserver } returns observer
      observer.registerConversationListObserver { notifications++ }
      observer.flush()

      db.execSQL(ThreadTable.CREATE_TABLE)
      db.execSQL(MessageTable.CREATE_TABLE)
      MessageTable.CREATE_INDEXS.forEach { db.execSQL(it) }
      db.execSQL("INSERT INTO thread (_id, recipient_id, expires_in, snippet_message_id) VALUES (10, 1, 0, 100)")

      fun snippetMessageId(): Long = db.rawQuery("SELECT snippet_message_id FROM thread WHERE _id = 10", null).use {
        check(it.moveToFirst())
        it.getLong(0)
      }

      fun rewritePreview(commit: Boolean) {
        db.beginTransaction()
        try {
          owner.threadTable.rewritePreviewsOfDeletedMessages()
          assertEquals(0L, snippetMessageId())
          observer.flush()
          assertEquals("Notification before the owning transaction ended", 0, notifications)
          if (commit) db.setTransactionSuccessful()
        } finally {
          db.endTransaction()
        }
        observer.flush()
      }

      rewritePreview(commit = false)
      assertEquals(100L, snippetMessageId())
      assertEquals(0, notifications)

      rewritePreview(commit = true)
      assertEquals(0L, snippetMessageId())
      assertEquals(1, notifications)
    } finally {
      instanceField.set(null, previous)
      unmockkStatic(AppDependencies::class)
      owner.close()
      global.close()
    }
  }

  @Test
  fun ownerBoundReadsAndQueuedTrimUseTheOriginatingConnection() {
    val first = createDatabase(SignalDatabase.DATABASE_NAME)
    val second = createDatabase(SignalDatabase.DATABASE_NAME)
    val instanceField = SignalDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }
    val previous = instanceField.get(null)
    val tasks = mutableListOf<Runnable>()
    try {
      for ((helper, target) in listOf(first to 2, second to 3)) {
        val db = helper.signalWritableDatabase
        db.execSQL("CREATE TABLE recipient (_id INTEGER PRIMARY KEY)")
        db.execSQL("CREATE TABLE thread (_id INTEGER PRIMARY KEY)")
        RemappedRecordTables.CREATE_TABLE.forEach { db.execSQL(it) }
        db.execSQL("INSERT INTO recipient VALUES (1)")
        db.execSQL("INSERT INTO thread VALUES (1)")
        db.execSQL("INSERT INTO remapped_recipients (old_id, new_id) VALUES (1, $target)")
        db.execSQL("INSERT INTO remapped_threads (old_id, new_id) VALUES (1, $target)")
      }
      SignalDatabase.setSignalDatabaseInstanceForTesting(second)
      val resolver = RemappedRecords(first, { tasks.add(it) }, null)
      val transaction = first.signalWritableDatabase
      transaction.beginTransaction()
      try {
        assertEquals(2L, resolver.getThread(1).get())
        assertTrue(tasks.isEmpty())
      } finally { transaction.endTransaction() }
      assertEquals(RecipientId.from(2), resolver.getRecipient(RecipientId.from(1)).get())
      assertEquals(2L, resolver.getThread(1).get())
      assertTrue(resolver.areAnyRemapped(listOf(RecipientId.from(1))))
      assertEquals("${RecipientId.from(1)} -> ${RecipientId.from(2)} ", resolver.buildRemapDescription(listOf(RecipientId.from(1))))
      assertEquals(1, tasks.size)
      tasks.single().run()
      assertEquals(null, first.remappedRecordTables.getThreadMapping(1))
      assertEquals(3L, second.remappedRecordTables.getThreadMapping(1))
      assertEquals(RecipientId.from(3), second.remappedRecordTables.getRecipientMapping(RecipientId.from(1)))
      val db = first.signalWritableDatabase
      db.beginTransaction()
      try {
        resolver.addThread(first, 9, 10)
        assertEquals(10L, resolver.getThread(9).get())
      } finally { db.endTransaction() }
      assertTrue(!resolver.getThread(9).isPresent)
    } finally {
      instanceField.set(null, previous)
      first.close()
      second.close()
    }
  }

  private class TestReference(helper: SignalDatabase) : DatabaseTable(ApplicationProvider.getApplicationContext(), helper), RecipientIdDatabaseReference, ThreadIdDatabaseReference {
    override fun remapRecipient(fromId: RecipientId, toId: RecipientId) {
      writableDatabase.execSQL("UPDATE dependent SET recipient = ${toId.toLong()} WHERE recipient = ${fromId.toLong()}")
    }

    override fun remapThread(fromId: Long, toId: Long) {
      writableDatabase.execSQL("UPDATE dependent SET thread = $toId WHERE thread = $fromId")
    }

    override fun onDeletedRecipient(recipientId: RecipientId) = Unit
    override fun onDeletedGroupThread(threadId: Long) = Unit
  }

  private fun createDatabase(name: String): TestSignalDatabase {
    val db = JdbcSqliteDatabase.createInMemory()
    return TestSignalDatabase(ApplicationProvider.getApplicationContext(), db, db, name)
  }
}
