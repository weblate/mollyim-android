/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.database

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.thoughtcrime.securesms.database.helpers.SignalDatabaseMigrations
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.database.model.ReactionRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.security.MessageDigest

/** This one source file compiles against both the pinned old Beta and the candidate. */
@RunWith(AndroidJUnit4::class)
class DeletedMessageCleanupUpgradeDeviceTest {
  @Test
  fun seedPublishedBeta335() {
    assumeUpgradeRunner()
    val registration = SignalActivityRule(othersCount = 2, networkEnabled = false)
    registration.apply(
      object : Statement() {
        override fun evaluate() = seed(registration)
      },
      Description.createTestDescription(javaClass, "seedPublishedBeta335")
    ).evaluate()
  }

  // The published Beta and the candidate have different message test helpers.
  private fun insert(message: OutgoingMessage, threadId: Long): Long {
    return SignalDatabase.messages.insertMessageOutbox(message, threadId, false, GroupReceiptTable.STATUS_UNKNOWN, null).messageId
  }

  private fun seed(registration: SignalActivityRule) {
    val db = SignalDatabase.writableDatabase
    assertFalse(stateFile().exists())
    assertEquals("335", scalar(db, "PRAGMA user_version"))
    assertEquals("0", scalar(db, "SELECT count(*) FROM sqlite_schema WHERE name='collie_schema_meta'"))
    val ids = mutableListOf<Long>()
    val now = System.currentTimeMillis() - 10_000
    SignalDatabase.runInTransaction {
      registration.others.forEachIndexed { index, contact ->
        val recipient = Recipient.resolved(contact)
        val thread = SignalDatabase.threads.getOrCreateThreadIdFor(recipient)
        repeat(40) { offset ->
          ids += insert(
            OutgoingMessage(
              threadRecipient = recipient,
              sentTimeMillis = now + index * 100 + offset,
              body = "collieupgradefixture body-$index-$offset",
              isSecure = true
            ),
            thread
          )
        }
        val payload = "attachment for upgrade fixture $index".toByteArray()
        val uri = AppDependencies.blobs.forData(payload).withMimeType("text/plain").createForSingleSessionInMemory()
        val attachment = UriAttachmentBuilder.build(
          id = index.toLong(),
          uri = uri,
          contentType = "text/plain",
          transferState = AttachmentTable.TRANSFER_PROGRESS_DONE,
          size = payload.size.toLong(),
          fileName = "upgrade-$index.txt"
        )
        val id = insert(
          OutgoingMessage(
            threadRecipient = recipient,
            sentTimeMillis = now + index * 100 + 50,
            body = "collieupgradefixture caption-$index",
            isSecure = true,
            attachments = listOf(attachment)
          ),
          thread
        )
        SignalDatabase.reactions.addReaction(MessageId(id), ReactionRecord("👍", registration.self.id, now, now))
        assertEquals(1, SignalDatabase.attachments.getAttachmentsForMessage(id).size)
        assertEquals(1, SignalDatabase.reactions.getReactions(MessageId(id)).size)
        ids += id
      }
    }
    assertEquals(82, ids.size)
    val state = JSONObject()
      .put("ids", JSONArray(ids))
      .put("inventory", inventory(db, ids))
      .put("foreignKeys", rows(db, "PRAGMA foreign_key_check"))
    assertEquals("ok", scalar(db, "PRAGMA integrity_check"))
    checkSearch(db, ids)
    SignalStore.blockUntilAllWritesFinished()
    stateFile().writeText(state.toString())
  }

  @Test
  fun verifyUpgradePreservedPopulatedDatabase() {
    assumeUpgradeRunner()
    val state = JSONObject(stateFile().readText())
    val ids = state.getJSONArray("ids").let { array -> List(array.length()) { array.getLong(it) } }
    assertEquals(82, ids.size)
    val db = SignalDatabase.writableDatabase
    assertEquals(SignalDatabaseMigrations.DATABASE_VERSION.toString(), scalar(db, "PRAGMA user_version"))
    assertEquals("5", scalar(db, "SELECT schema_version FROM collie_schema_meta WHERE id=1"))
    assertEquals("2", scalar(db, "SELECT count(*) FROM sqlite_schema WHERE name IN ('message_shared_link_date_index', 'message_thread_shared_link_date_index')"))
    assertEquals("0", scalar(db, "SELECT count(*) FROM collie_schema_meta_deleted_cleanup"))
    assertEquals(state.getJSONArray("inventory").toString(), inventory(db, ids).toString())
    assertEquals(state.getJSONArray("foreignKeys").toString(), rows(db, "PRAGMA foreign_key_check").toString())
    assertEquals("ok", scalar(db, "PRAGMA integrity_check"))
    checkSearch(db, ids)
    db.execSQL("INSERT INTO message_fts(message_fts,rank) VALUES('integrity-check',1)")
    android.util.Log.i("CollieWalUpgradeTest", "335 upgrade preserved 82 messages, attachment bytes, reactions and search")
  }

  private fun assumeUpgradeRunner() = assumeTrue(InstrumentationRegistry.getArguments().getString("collieWalUpgrade") == "true")

  private fun stateFile(): File = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "collie-wal-upgrade-fixture.json")

  private fun scalar(db: SQLiteDatabase, query: String): String = rows(db, query).getJSONArray(0).getString(0)

  private fun rows(db: SQLiteDatabase, query: String): JSONArray = db.query(query).use { cursor ->
    JSONArray().apply {
      while (cursor.moveToNext()) {
        put(JSONArray().apply {
          repeat(cursor.columnCount) { put(if (cursor.isNull(it)) JSONObject.NULL else cursor.getString(it)) }
        })
      }
    }
  }

  private fun checkSearch(db: SQLiteDatabase, ids: List<Long>) {
    val matches = rows(db, "SELECT rowid FROM message_fts WHERE message_fts MATCH 'collieupgradefixture' ORDER BY rowid")
    assertEquals(ids.sorted(), List(matches.length()) { matches.getJSONArray(it).getString(0).toLong() })
  }

  private fun inventory(db: SQLiteDatabase, ids: List<Long>): JSONArray {
    val messages = rows(db, """
      SELECT _id, thread_id, body, date_sent, date_received, original_message_id, latest_revision_id,
        ${MessageTable.SOURCE_KIND}, ${MessageTable.SOURCE_DEVICE_ID}, ${MessageTable.LOCAL_EVENT_EXPIRES_AT}
      FROM message WHERE _id IN (${ids.joinToString()}) ORDER BY _id
    """.trimIndent())
    assertEquals(ids.size, messages.length())
    return JSONArray().apply {
      put(messages)
      ids.forEach { id ->
        val media = JSONArray()
        SignalDatabase.attachments.getAttachmentsForMessage(id).sortedBy { it.attachmentId.id }.forEach { attachment ->
          val digest = SignalDatabase.attachments.getAttachmentStream(attachment.attachmentId, 0).use {
            MessageDigest.getInstance("SHA-256").digest(it.readBytes()).joinToString("") { byte -> "%02x".format(byte) }
          }
          media.put(JSONArray(listOf(attachment.attachmentId.id, attachment.fileName, attachment.size, digest)))
        }
        val reactions = JSONArray()
        SignalDatabase.reactions.getReactions(MessageId(id)).sortedBy { it.author.serialize() }.forEach {
          reactions.put(JSONArray(listOf(it.emoji, it.author.serialize(), it.dateSent, it.dateReceived)))
        }
        put(JSONArray(listOf(id, media, reactions)))
      }
    }
  }
}
