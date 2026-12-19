/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DeletedMessageCleanupIntegrationTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 1, networkEnabled = false)

  @Test
  fun localAndSyncedDeletesMarkEachCommitAndKeepLiveSearchResults() {
    val author = harness.others.single()
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(author))
    val db = SignalDatabase.writableDatabase
    val timestamp = System.currentTimeMillis() - 10
    val suffix = UUID.randomUUID().toString().replace("-", "")
    val local = "localdelete$suffix"
    val syncedA = "syncadelete$suffix"
    val syncedB = "syncbdelete$suffix"
    val survivor = "keepmessage$suffix"
    val inserted = mutableListOf<Long>()

    fun insert(body: String, offset: Long): Long {
      val time = timestamp + offset
      return SignalDatabase.messages.insertMessageInbox(
        IncomingMessage(
          type = MessageType.NORMAL,
          from = author,
          sentTimeMillis = time,
          serverTimeMillis = time,
          receivedTimeMillis = time,
          body = body
        ),
        threadId
      ).get().messageId.also { inserted += it }
    }

    val previous = SignalStore.settings.deletedMessageCleanupEnabled
    try {
      assertFalse("The synthetic account must be unlocked", KeyCachingService.isLocked())
      assertNull(CollieDeleteSanitizer.pendingGeneration(db))
      val localId = insert(local, 0)
      val syncAId = insert(syncedA, 1)
      val syncBId = insert(syncedB, 2)
      val survivorId = insert(survivor, 3)
      assertEquals(listOf(localId), search(db, local))
      assertEquals(listOf(syncAId), search(db, syncedA))
      assertEquals(listOf(syncBId), search(db, syncedB))
      assertEquals(listOf(survivorId), search(db, survivor))

      // Set the stored preference even in Stable to verify the runtime edition gate.
      SignalStore.settings.deletedMessageCleanupEnabled = true
      // Read the raw generation: the cleanup worker may acknowledge a marker before it is checked here.
      val before = generation(db)
      val marks = if (CollieFlags.deletedMessageCleanup) 1L else 0L

      SignalDatabase.runInTransaction {
        SignalDatabase.messages.deleteMessage(localId)
        // Nothing is recorded while the delete is uncommitted.
        assertEquals(before, generation(db))
      }
      // The delete and its thread rewrite shared that commit, so they share one marker.
      assertEquals(before + marks, generation(db))

      val unhandled = SignalDatabase.messages.deleteMessages(
        listOf(MessageTable.SyncMessageId(author, timestamp + 1), MessageTable.SyncMessageId(author, timestamp + 2))
      )
      assertTrue(unhandled.isEmpty())
      // One marker for the batch of deletes, one for the thread rewrite that follows it.
      assertEquals(before + marks * 3, generation(db))

      if (CollieFlags.deletedMessageCleanup) {
        // Only the real post-commit worker can acknowledge the generation.
        val deadline = SystemClock.elapsedRealtime() + 40_000
        while (CollieDeleteSanitizer.pendingGeneration(db) != null && SystemClock.elapsedRealtime() < deadline) {
          SystemClock.sleep(100)
        }
        assertNull("Cleanup did not acknowledge the committed deletes", CollieDeleteSanitizer.pendingGeneration(db))
      }
      for ((id, token) in listOf(localId to local, syncAId to syncedA, syncBId to syncedB)) {
        assertFalse(rowExists(db, id))
        assertTrue(search(db, token).isEmpty())
      }
      assertTrue(rowExists(db, survivorId))
      assertEquals(listOf(survivorId), search(db, survivor))
    } finally {
      SignalStore.settings.deletedMessageCleanupEnabled = false
      CollieDeleteSanitizer.onPreferenceChanged(false)
      inserted.filter { rowExists(db, it) }.forEach { SignalDatabase.messages.deleteMessage(it) }
      SignalStore.settings.deletedMessageCleanupEnabled = previous
      CollieDeleteSanitizer.onPreferenceChanged(previous)
    }
  }

  @Test
  fun remoteDeleteAndExpiryPreserveUntouchedMessages() {
    val author = harness.others.single()
    val db = SignalDatabase.writableDatabase
    val recipient = Recipient.resolved(author)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(recipient)
    val expiration = AppDependencies.expiringMessageManager
    val timestamp = System.currentTimeMillis() - 10_000
    val suffix = UUID.randomUUID().toString().replace("-", "")
    val remoteBody = "remotedelete$suffix"
    val expiryBody = "expiringmessage$suffix"
    val keepBody = "untouchedmessage$suffix"
    val ids = mutableListOf<Long>()
    val previous = SignalStore.settings.deletedMessageCleanupEnabled

    fun insert(body: String, offset: Long, expiresIn: Long = 0): Long =
      MessageTestHelper.insert(recipient, body, timestamp + offset, expiresIn = expiresIn, threadId = threadId)
        .also { ids += it }

    try {
      assertNull(CollieDeleteSanitizer.pendingGeneration(db))
      val before = generation(db)
      val remote = insert(remoteBody, 0)
      val expires = insert(expiryBody, 1, expiresIn = 1_000)
      val keep = insert(keepBody, 2)
      assertEquals(listOf(remote), search(db, remoteBody))
      assertEquals(listOf(expires), search(db, expiryBody))
      SignalStore.settings.deletedMessageCleanupEnabled = true

      SignalDatabase.messages.markAsRemoteDelete(SignalDatabase.messages.getMessageRecord(remote), harness.self.id)
      assertTrue(rowExists(db, remote))
      assertTrue(search(db, remoteBody).isEmpty())

      SignalDatabase.messages.markExpireStarted(expires, timestamp)
      expiration.scheduleDeletion(expires, true, timestamp, 1_000)
      val deadline = SystemClock.elapsedRealtime() + 40_000
      while ((rowExists(db, expires) || CollieDeleteSanitizer.pendingGeneration(db) != null) && SystemClock.elapsedRealtime() < deadline) {
        SystemClock.sleep(100)
      }
      assertFalse("The expiration manager did not delete the fixture message", rowExists(db, expires))
      assertNull(CollieDeleteSanitizer.pendingGeneration(db))
      // The remote delete marks once. Expiry marks the delete and then the thread rewrite.
      assertEquals(before + if (CollieFlags.deletedMessageCleanup) 3L else 0L, generation(db))
      assertTrue(search(db, expiryBody).isEmpty())
      assertEquals(listOf(keep), search(db, keepBody))
      assertEquals(keepBody, SignalDatabase.messages.getMessageRecord(keep).body)
    } finally {
      SignalStore.settings.deletedMessageCleanupEnabled = false
      CollieDeleteSanitizer.onPreferenceChanged(false)
      ids.filter { rowExists(db, it) }.forEach { SignalDatabase.messages.deleteMessage(it) }
      SignalStore.settings.deletedMessageCleanupEnabled = previous
      CollieDeleteSanitizer.onPreferenceChanged(previous)
    }
  }

  private fun generation(db: SQLiteDatabase): Long =
    db.query("SELECT generation FROM ${CollieDeleteSanitizer.TABLE_NAME} WHERE id=1").use {
      if (it.moveToFirst()) it.getLong(0) else 0
    }

  private fun rowExists(db: SQLiteDatabase, id: Long): Boolean =
    db.query("SELECT _id FROM message WHERE _id = ?", arrayOf(id)).use { it.moveToFirst() }

  private fun search(db: SQLiteDatabase, term: String): List<Long> =
    db.query("SELECT rowid FROM message_fts WHERE message_fts MATCH ?", arrayOf(term)).use { cursor ->
      buildList {
        while (cursor.moveToNext()) add(cursor.getLong(0))
      }
    }
}
