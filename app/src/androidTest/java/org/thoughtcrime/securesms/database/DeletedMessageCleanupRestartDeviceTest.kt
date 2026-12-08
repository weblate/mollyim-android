/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database

import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.database.model.ReactionRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.security.MessageDigest

/** Only invoked by the two-process, offline API 35 runner after a fresh package-data reset. */
@RunWith(AndroidJUnit4::class)
class DeletedMessageCleanupRestartDeviceTest {

  @Test
  fun commitWithCleanupPendingAndWaitForForceStop() {
    requireRunner()
    val registration = SignalActivityRule(othersCount = 2, networkEnabled = false)
    // Keep the registration rule local to phase one; phase two must reuse the installed data.
    registration.apply(
      object : org.junit.runners.model.Statement() {
        override fun evaluate() = seedAndWait(registration)
      },
      org.junit.runner.Description.createTestDescription(javaClass, "commitWithCleanupPendingAndWaitForForceStop")
    ).evaluate()
  }

  private fun seedAndWait(registration: SignalActivityRule) {
    val db = SignalDatabase.writableDatabase
    assertFalse(stateFile().exists())
    assertNull(CollieDeleteSanitizer.pendingGeneration(db))
    val contacts = registration.others.map { Recipient.resolved(it) }
    val existingFk = rows(db, "PRAGMA foreign_key_check")
    val stamp = System.currentTimeMillis() - 10_000
    val token = "colliewalfixture"
    val deleted = mutableListOf<Long>()
    val survivors = mutableListOf<Long>()
    val ready = stateFile()

    SignalDatabase.runInTransaction {
      contacts.forEachIndexed { index, recipient ->
        val thread = SignalDatabase.threads.getOrCreateThreadIdFor(recipient)
        repeat(if (index == 0) 1050 else 150) { offset ->
          val ts = stamp + index * 2000 + offset
          val id = MmsHelper.insert(recipient, "$token body-$index-$offset", ts, threadId = thread)
          if (index == 0) deleted += id else survivors += id
        }
        val payload = "attachment belonging to thread $index".toByteArray()
        val uri = AppDependencies.blobs.forData(payload).withMimeType("text/plain").createForSingleSessionInMemory()
        val attachment = UriAttachmentBuilder.build(
          id = index.toLong(),
          uri = uri,
          contentType = "text/plain",
          transferState = AttachmentTable.TRANSFER_PROGRESS_DONE,
          size = payload.size.toLong(),
          fileName = "fixture-$index.txt"
        )
        val id = MmsHelper.insert(
          OutgoingMessage(
            threadRecipient = recipient,
            sentTimeMillis = stamp + index * 2000 + 1500,
            body = "$token caption-$index",
            isSecure = true,
            attachments = listOf(attachment)
          ),
          thread
        )
        SignalDatabase.reactions.addReaction(MessageId(id), ReactionRecord("👍", registration.self.id, stamp, stamp))
        if (index == 0) deleted += id else survivors += id
      }
    }

    assertEquals(1051, deleted.size)
    assertEquals(151, survivors.size)
    assertEquals(1202, rows(db, "SELECT rowid FROM message_fts WHERE message_fts MATCH '$token'").length())
    val expected = inventory(db, survivors)
    assertTrue(SignalDatabase.attachments.getAttachmentsForMessage(survivors.last()).isNotEmpty())
    assertTrue(SignalDatabase.reactions.getReactions(MessageId(survivors.last())).isNotEmpty())

    val targetThread = SignalDatabase.messages.getThreadIdForMessage(deleted.first())
    SignalStore.settings.deletedMessageCleanupEnabled = true
    val started = SystemClock.elapsedRealtime()
    SignalDatabase.runInTransaction {
      assertEquals(1051, SignalDatabase.messages.deleteMessagesInThread(listOf(targetThread)))
      assertNotNull(CollieDeleteSanitizer.pendingGeneration(db))
      // Prevent the post-commit callback from starting the worker before the host force-stop.
      SignalStore.settings.deletedMessageCleanupEnabled = false
    }
    val deleteMs = SystemClock.elapsedRealtime() - started
    val pending = checkNotNull(CollieDeleteSanitizer.pendingGeneration(db))
    // Persist the user's enabled preference, but intentionally do not invoke the UI callback.
    SignalStore.settings.deletedMessageCleanupEnabled = true
    SignalStore.blockUntilAllWritesFinished()

    val state = JSONObject()
      .put("pid", Process.myPid())
      .put("generation", pending)
      .put("deleteMs", deleteMs)
      .put("deleted", JSONArray(deleted))
      .put("survivors", JSONArray(survivors))
      .put("inventory", expected)
      .put("foreignKeys", existingFk)

    val partial = File(ready.parentFile, "${ready.name}.partial")
    partial.writeText(state.toString())
    assertTrue(partial.renameTo(ready))
    repeat(120) {
      assertEquals("Pending generation must survive until the process is stopped", pending, CollieDeleteSanitizer.pendingGeneration(db))
      SystemClock.sleep(500)
    }
    error("Host did not force-stop the pending cleanup fixture")
  }

  @Test
  fun restartResumesCleanupAndPreservesUntouchedHistory() {
    requireRunner()
    val state = JSONObject(stateFile().readText())
    assertNotEquals("Verification must run in a new app process", state.getInt("pid"), Process.myPid())
    assertTrue(SignalStore.settings.deletedMessageCleanupEnabled)
    val db = SignalDatabase.writableDatabase
    val pending = state.getLong("generation")
    // The real ApplicationContext unlock on process creation must resume the persisted work.
    // Do not call the sanitizer or open an activity that could mask a missed startup resume.
    val deadline = SystemClock.elapsedRealtime() + 40_000
    while (CollieDeleteSanitizer.pendingGeneration(db) != null && SystemClock.elapsedRealtime() < deadline) {
      SystemClock.sleep(100)
    }
    assertNull(CollieDeleteSanitizer.pendingGeneration(db))
    assertEquals(
      pending.toString(),
      rows(db, "SELECT cleaned_generation FROM ${CollieDeleteSanitizer.TABLE_NAME} WHERE id=1").getJSONArray(0).getString(0)
    )

    val survivors = state.getJSONArray("survivors").longs()
    val deleted = state.getJSONArray("deleted").longs()
    assertEquals(state.getJSONObject("inventory").toString(), inventory(db, survivors).toString())
    assertEquals(0, rows(db, "SELECT _id FROM message WHERE _id IN (${deleted.joinToString()})").length())
    assertTrue(deleted.all { SignalDatabase.attachments.getAttachmentsForMessage(it).isEmpty() && SignalDatabase.reactions.getReactions(MessageId(it)).isEmpty() })
    assertEquals(
      survivors.sorted(),
      rows(db, "SELECT rowid FROM message_fts WHERE message_fts MATCH 'colliewalfixture' ORDER BY rowid")
        .let { rows -> List(rows.length()) { rows.getJSONArray(it).getString(0).toLong() } }
    )
    assertEquals("[[\"ok\"]]", rows(db, "PRAGMA integrity_check").toString())
    assertEquals(state.getJSONArray("foreignKeys").toString(), rows(db, "PRAGMA foreign_key_check").toString())
    db.execSQL("INSERT INTO message_fts(message_fts,rank) VALUES('integrity-check',1)")
    android.util.Log.i("CollieWalRestartTest", "Preserved ${survivors.size} messages, attachment bytes and reactions after restart; bulk delete took ${state.getLong("deleteMs")} ms")
  }

  private fun requireRunner() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("collieWalRestart") == "true")
    check(CollieFlags.deletedMessageCleanup)
  }

  private fun stateFile(): File = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "collie-wal-restart-fixture.json")

  private fun rows(db: SQLiteDatabase, query: String): JSONArray = db.query(query).use { cursor ->
    JSONArray().apply {
      while (cursor.moveToNext()) {
        put(JSONArray().apply {
          repeat(cursor.columnCount) { put(if (cursor.isNull(it)) JSONObject.NULL else cursor.getString(it)) }
        })
      }
    }
  }

  private fun JSONArray.longs() = List(length()) { getLong(it) }

  private fun inventory(db: SQLiteDatabase, ids: List<Long>): JSONObject {
    val bodies = rows(db, """
      SELECT _id, thread_id, body, date_sent, date_received, original_message_id, latest_revision_id
      FROM message WHERE _id IN (${ids.joinToString()}) ORDER BY _id
    """.trimIndent())
    val details = JSONArray()
    ids.forEach { id ->
      val attachments = JSONArray()
      SignalDatabase.attachments.getAttachmentsForMessage(id).sortedBy { it.attachmentId.id }.forEach { attachment ->
        val digest = SignalDatabase.attachments.getAttachmentStream(attachment.attachmentId, 0).use {
          MessageDigest.getInstance("SHA-256").digest(it.readBytes()).joinToString("") { byte -> "%02x".format(byte) }
        }
        attachments.put(JSONArray(listOf(attachment.attachmentId.id, attachment.fileName, attachment.size, digest)))
      }
      val reactions = JSONArray()
      SignalDatabase.reactions.getReactions(MessageId(id)).sortedBy { it.author.serialize() }.forEach {
        reactions.put(JSONArray(listOf(it.emoji, it.author.serialize(), it.dateSent, it.dateReceived)))
      }
      details.put(JSONObject().put("id", id).put("attachments", attachments).put("reactions", reactions))
    }
    return JSONObject().put("bodies", bodies).put("details", details)
  }
}
