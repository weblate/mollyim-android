/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database

import android.app.Application
import androidx.core.content.contentValuesOf
import androidx.test.core.app.ApplicationProvider
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.messageContains
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.database.withinTransaction
import org.thoughtcrime.securesms.contacts.management.ContactsManagementRepository
import org.thoughtcrime.securesms.database.model.ParentStoryId
import org.thoughtcrime.securesms.database.model.StoryType
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobs.ContactDeleteJob
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.testing.TestSignalSQLiteDatabase
import org.thoughtcrime.securesms.testutil.RecipientTestRule
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class CollieDeleteSanitizerPathsTest {

  @get:Rule
  val recipients = RecipientTestRule(mockSignalStoreCompanion = true)

  private val addedJobs = mutableListOf<Job>()

  private val db: SQLiteDatabase
    get() = SignalDatabase.writableDatabase

  @Before
  fun setUp() {
    mockkObject(CollieFlags)
    every { CollieFlags.deletedMessageCleanup } returns true
    every { recipients.signalStore.settings.deletedMessageCleanupEnabled } returns true
    // A locked app never schedules the background checkpoint, so the marker stays put for the assertions.
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns true
    every { AppDependencies.jobManager.add(capture(addedJobs)) } just Runs
    every { AppDependencies.jobManager.cancelAllInQueue(any()) } just Runs

    CollieDeleteSanitizer.createTable(db)
    // Cleanup is recorded after the delete commits, so post-commit tasks must not run inside the transaction here.
    (db as TestSignalSQLiteDatabase).deferPostTransactionTasks = true
  }

  @After
  fun tearDown() {
    unmockkStatic(KeyCachingService::class)
    unmockkObject(CollieFlags)
  }

  @Test
  fun `trimming a pinned chat empty marks cleanup again after clearing its snippet`() {
    val target = recipients.createRecipient("Target Person")
    recipients.insertIncomingMessage(target)
    val threadId = SignalDatabase.threads.getThreadIdFor(target)!!
    // An unpinned chat is deleted once emptied, which marks cleanup itself. A pinned one only has its snippet cleared.
    SignalDatabase.threads.pinConversations(listOf(threadId))
    recordGenerationAtSnippetWrites()

    SignalDatabase.threads.trimThread(threadId = threadId, syncThreadTrimDeletes = false, trimBeforeDate = Long.MAX_VALUE)

    assertMarkedAfterLastSnippetWrite()
  }

  @Test
  fun `deleting a contact's group messages notifies that conversation`() {
    val target = recipients.createRecipient("Target Person")
    val other = recipients.createRecipient("Other Person")
    val group = recipients.createGroup(target, other)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(group.recipientId, true)
    insert(IncomingMessage(type = MessageType.NORMAL, from = target, groupId = group.groupId, body = "goes", sentTimeMillis = 200, serverTimeMillis = 200, receivedTimeMillis = 200), threadId)
    val observer = AppDependencies.databaseObserver
    clearMocks(observer)
    SignalDatabase.messages.deleteMessagesFromRecipient(target, Long.MAX_VALUE)
    verify(exactly = 1) { observer.notifyMessageRemovalListeners(threadId) }
    verify(exactly = 0) { observer.notifyConversationDeleteListeners(threadId) }
  }

  @Test
  fun `finishing a contact delete marks cleanup again after rewriting group snippets`() {
    val repository = ContactsManagementRepository(ApplicationProvider.getApplicationContext())
    val target = recipients.createRecipient("Target Person")
    val other = recipients.createRecipient("Other Person")
    val group = recipients.createGroup(target, other)
    val groupThreadId = SignalDatabase.threads.getOrCreateThreadIdFor(group.recipientId, true)
    insert(IncomingMessage(type = MessageType.NORMAL, from = other, groupId = group.groupId, body = "stays", sentTimeMillis = 100, serverTimeMillis = 100, receivedTimeMillis = 100), groupThreadId)
    insert(IncomingMessage(type = MessageType.NORMAL, from = target, groupId = group.groupId, body = "goes", sentTimeMillis = 200, serverTimeMillis = 200, receivedTimeMillis = 200), groupThreadId)
    SignalDatabase.groups.setMember(group.groupId, false)
    runBlocking { repository.beginContactDelete(target) }
    recordGenerationAtSnippetWrites()

    runBlocking(Dispatchers.Default) {
      addedJobs.filterIsInstance<ContactDeleteJob>().forEach { assertThat(it.run().isSuccess).isEqualTo(true) }
    }

    assertMarkedAfterLastSnippetWrite()
  }

  @Test
  fun `deleting a group's stories removes reply text from the search index`() {
    val member = recipients.createRecipient("Member Person")
    val group = recipients.createGroup(member)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(group.recipientId, true)
    val storyId = insert(IncomingMessage(type = MessageType.NORMAL, from = member, groupId = group.groupId, sentTimeMillis = 100, serverTimeMillis = 100, receivedTimeMillis = 100, storyType = StoryType.STORY_WITH_REPLIES), threadId)
    insert(IncomingMessage(type = MessageType.NORMAL, from = member, groupId = group.groupId, body = "zqxreplyterm", sentTimeMillis = 200, serverTimeMillis = 200, receivedTimeMillis = 200, parentStoryId = ParentStoryId.GroupReply(storyId)), threadId)
    assertThat(indexBlocksContaining("zqxreplyterm")).isGreaterThan(0)

    SignalDatabase.messages.deleteStoriesForRecipient(group.recipientId)

    assertThat(indexBlocksContaining("zqxreplyterm")).isEqualTo(0)
  }

  @Test
  fun `a failed thread rewrite cannot bring back messages whose files are gone`() {
    for (enabled in listOf(false, true)) {
      every { recipients.signalStore.settings.deletedMessageCleanupEnabled } returns enabled
      val author = recipients.createRecipient("Author Person $enabled")
      val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(author, false)
      val single = incoming(author, threadId, "single", 100)
      val synced = incoming(author, threadId, "synced", 200)
      incoming(author, threadId, "stays", 300)
      val singleFile = attachFile(single)
      val syncedFile = attachFile(synced)
      failSnippetWrites()

      assertFailure { SignalDatabase.messages.deleteMessage(single) }.messageContains("thread update failed")
      assertFailure { SignalDatabase.messages.deleteMessages(listOf(MessageTable.SyncMessageId(author, 200))) }.messageContains("thread update failed")

      assertThat(singleFile.exists()).isFalse()
      assertThat(syncedFile.exists()).isFalse()
      assertThat(messageExists(single)).isFalse()
      assertThat(messageExists(synced)).isFalse()
      db.execSQL("DROP TRIGGER fail_snippet")
    }
  }

  @Test
  fun `each delete and each thread rewrite records cleanup in its own commit`() {
    val author = recipients.createRecipient("Author Person")
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(author, false)
    val single = incoming(author, threadId, "single", 100)
    incoming(author, threadId, "synced one", 200)
    incoming(author, threadId, "synced two", 300)
    incoming(author, threadId, "stays", 400)

    SignalDatabase.messages.deleteMessage(single)
    assertThat(generation()).isEqualTo(2L)

    SignalDatabase.messages.deleteMessages(listOf(MessageTable.SyncMessageId(author, 200), MessageTable.SyncMessageId(author, 300)))
    assertThat(generation()).isEqualTo(4L)
  }

  @Test
  fun `cleanup removes index entries superseded by earlier message updates`() {
    val author = recipients.createRecipient("Author Person")
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(author, false)
    incoming(author, threadId, "stays zqxkeptterm", 100)
    val expired = incoming(author, threadId, "zqxexpiredterm", 200)
    val remote = incoming(author, threadId, "zqxremoteterm", 300)
    // Since migration 342 only changes to the body or row ID reindex a message.
    for (id in listOf(expired, remote)) {
      db.update(MessageTable.TABLE_NAME, contentValuesOf(MessageTable.BODY to "edited"), "${MessageTable.ID} = ?", arrayOf(id.toString()))
    }

    SignalDatabase.messages.deleteMessage(expired)
    SignalDatabase.messages.markAsRemoteDelete(SignalDatabase.messages.getMessageRecord(remote), recipients.self)
    assertThat(indexBlocksContaining("zqxexpiredterm")).isGreaterThan(0)
    assertThat(indexBlocksContaining("zqxremoteterm")).isGreaterThan(0)

    runCleanupPass()

    assertThat(indexBlocksContaining("zqxexpiredterm")).isEqualTo(0)
    assertThat(indexBlocksContaining("zqxremoteterm")).isEqualTo(0)
    assertThat(searchHits("zqxkeptterm")).isEqualTo(1)
    db.execSQL("INSERT INTO ${SearchTable.FTS_TABLE_NAME}(${SearchTable.FTS_TABLE_NAME}, rank) VALUES('integrity-check', 1)")
  }

  @Test
  fun `deleting call history by timestamp records cleanup`() {
    val peer = recipients.createRecipient("Peer Person")
    insertCall(peer, callId = 1, timestamp = 100)

    SignalDatabase.calls.deleteNonAdHocCallEventsOnOrBefore(100)

    assertThat(CollieDeleteSanitizer.pendingGeneration(db)).isNotNull()
  }

  @Test
  fun `deleting all call history records cleanup with the delete and with the thread rewrite`() {
    val peer = recipients.createRecipient("Peer Person")
    insertCall(peer, callId = 1, timestamp = 100)
    val threadId = SignalDatabase.threads.getThreadIdFor(peer)!!
    incoming(peer, threadId, "stays", 50)

    SignalDatabase.calls.deleteAllNonAdHocCallEventsExcept(emptySet(), missedOnly = false)

    assertThat(generation()).isEqualTo(2L)
  }

  @Test
  fun `failing to record cleanup never rolls back a delete whose files are gone`() {
    val author = recipients.createRecipient("Author Person")
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(author, false)
    val single = incoming(author, threadId, "single", 100)
    val nested = incoming(author, threadId, "nested", 200)
    incoming(author, threadId, "stays", 300)
    val singleFile = attachFile(single)
    val nestedFile = attachFile(nested)
    failMarkerWrites()

    SignalDatabase.messages.deleteMessage(single)
    // Scheduled and delete-for-everyone paths call this inside their own transaction, which then holds the thread rewrite too.
    db.withinTransaction { SignalDatabase.messages.deleteMessage(nested) }

    assertThat(singleFile.exists()).isFalse()
    assertThat(nestedFile.exists()).isFalse()
    assertThat(messageExists(single)).isFalse()
    assertThat(messageExists(nested)).isFalse()
    assertThat(snippet(threadId)).isEqualTo("stays")
  }

  @Test
  fun `cleanup is recorded only after the delete transaction commits`() {
    val author = recipients.createRecipient("Author Person")
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(author, false)
    val single = incoming(author, threadId, "single", 100)
    incoming(author, threadId, "stays", 200)

    db.withinTransaction {
      SignalDatabase.messages.deleteMessage(single)
      assertThat(generation()).isEqualTo(0L)
    }

    assertThat(generation()).isEqualTo(1L)
  }

  @Test
  fun `finishing an interrupted preview rewrite never deletes the chat or its draft`() {
    val member = recipients.createRecipient("Member Person")
    val group = recipients.createGroup(member)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(group.recipientId, true)
    // A profile change is a row that survives but does not count as a meaningful message.
    SignalDatabase.messages.insertProfileNameChangeMessages(Recipient.resolved(member), "New Name", "Old Name")
    val last = insert(IncomingMessage(type = MessageType.NORMAL, from = member, groupId = group.groupId, body = "deleted text", sentTimeMillis = 100, serverTimeMillis = 100, receivedTimeMillis = 100), threadId)
    SignalDatabase.drafts.replaceDrafts(threadId, listOf(DraftTable.Draft(DraftTable.Draft.TEXT, "unsent draft")))
    SignalDatabase.messages.deleteMessage(last, threadId, notify = false, updateThread = false)
    assertThat(snippet(threadId)).isEqualTo("deleted text")

    runCleanupPass()

    assertThat(snippet(threadId)).isNull()
    assertThat(messageCount(threadId)).isEqualTo(1)
    assertThat(SignalDatabase.drafts.getDrafts(threadId).map { it.value }).containsExactly("unsent draft")
  }

  @Test
  fun `the pass after a restart rewrites a preview that the delete did not get to`() {
    val author = recipients.createRecipient("Author Person")
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(author, false)
    incoming(author, threadId, "stays", 100)
    val newest = incoming(author, threadId, "deleted text", 200)

    // The process dies after the delete commits, before the preview is rewritten.
    SignalDatabase.messages.deleteMessage(newest, threadId, notify = false, updateThread = false)
    assertThat(snippet(threadId)).isEqualTo("deleted text")

    runCleanupPass()

    assertThat(snippet(threadId)).isEqualTo("stays")
  }

  @Test
  fun `the pass after a restart clears the preview of a pinned chat trimmed empty`() {
    val target = recipients.createRecipient("Target Person")
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(target, false)
    incoming(target, threadId, "deleted text", 100)
    SignalDatabase.threads.pinConversations(listOf(threadId))
    // The delete batches commit, then the rewrite never happens.
    failSnippetWrites()
    assertFailure { SignalDatabase.threads.trimThread(threadId = threadId, syncThreadTrimDeletes = false, trimBeforeDate = Long.MAX_VALUE) }
      .messageContains("thread update failed")
    db.execSQL("DROP TRIGGER fail_snippet")
    assertThat(snippet(threadId)).isEqualTo("deleted text")
    val databaseObserver = AppDependencies.databaseObserver
    clearMocks(databaseObserver)
    val owningDatabase = db

    runCleanupPass()

    assertThat(snippet(threadId)).isNull()
    verify(exactly = 1) { databaseObserver.notifyConversationListListeners(refEq(owningDatabase)) }
  }

  @Test
  fun `deletes made while restoring a backup record cleanup once the restore commits`() {
    val author = recipients.createRecipient("Author Person")
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(author, false)
    val expired = insert(IncomingMessage(type = MessageType.NORMAL, from = author, body = "expired", sentTimeMillis = 100, serverTimeMillis = 100, receivedTimeMillis = 100, expiresIn = 1_000), threadId)
    SignalDatabase.messages.markExpireStarted(expired, 1_000)
    val abandoned = incoming(author, threadId, "abandoned", 200)
    db.execSQL("UPDATE ${MessageTable.TABLE_NAME} SET ${MessageTable.THREAD_ID} = ${threadId + 1} WHERE ${MessageTable.ID} = $abandoned")

    // The app restores inside a transaction begun on the raw database, which has no commit listener for post-commit tasks.
    val testDatabase = recipients.signalDatabase.signalDatabase
    val restoreDatabase = mockk<net.zetetic.database.sqlcipher.SQLiteDatabase>(relaxed = true) {
      every { beginTransaction() } answers { testDatabase.supportWritableDatabase.beginTransaction() }
      every { setTransactionSuccessful() } answers { testDatabase.supportWritableDatabase.setTransactionSuccessful() }
      every { endTransaction() } answers { testDatabase.supportWritableDatabase.endTransaction() }
    }
    val restoring = spyk(testDatabase) {
      every { onUpgrade(any(), any(), any()) } just Runs
      every { markCurrent(any()) } just Runs
      every { rawWritableDatabase } returns restoreDatabase
    }
    every { SignalDatabase.instance } returns restoring

    SignalDatabase.runPostBackupRestoreTasks(restoreDatabase)

    assertThat(messageExists(expired)).isFalse()
    assertThat(messageExists(abandoned)).isFalse()
    assertThat(CollieDeleteSanitizer.pendingGeneration(db)).isEqualTo(1L)
  }

  private fun incoming(from: RecipientId, threadId: Long, body: String, time: Long): Long {
    return insert(IncomingMessage(type = MessageType.NORMAL, from = from, body = body, sentTimeMillis = time, serverTimeMillis = time, receivedTimeMillis = time), threadId)
  }

  private fun insertCall(peer: RecipientId, callId: Long, timestamp: Long) {
    SignalDatabase.calls.insertOneToOneCall(callId, timestamp, peer, CallTable.Type.AUDIO_CALL, CallTable.Direction.INCOMING, CallTable.Event.ACCEPTED)
  }

  private fun attachFile(messageId: Long): File {
    val file = File.createTempFile("attachment", ".mms").apply { deleteOnExit() }
    db.insert(
      AttachmentTable.TABLE_NAME,
      null,
      contentValuesOf(
        AttachmentTable.MESSAGE_ID to messageId,
        AttachmentTable.TRANSFER_STATE to AttachmentTable.TRANSFER_PROGRESS_DONE,
        // Not an image or video, which would have the delete clear Glide's cache on this thread.
        AttachmentTable.CONTENT_TYPE to "application/pdf",
        AttachmentTable.DATA_FILE to file.absolutePath
      )
    )
    return file
  }

  private fun failSnippetWrites() {
    db.execSQL(
      """
      CREATE TEMP TRIGGER fail_snippet BEFORE UPDATE OF ${ThreadTable.SNIPPET} ON ${ThreadTable.TABLE_NAME}
      BEGIN
        SELECT RAISE(ABORT, 'thread update failed');
      END
      """.trimIndent()
    )
  }

  /** Aborts the whole transaction, as a full disk or an I/O error does, not only the failed statement. */
  private fun failMarkerWrites() {
    db.execSQL(
      """
      CREATE TEMP TRIGGER fail_mark BEFORE INSERT ON ${CollieDeleteSanitizer.TABLE_NAME}
      BEGIN
        SELECT RAISE(ROLLBACK, 'marker write failed');
      END
      """.trimIndent()
    )
  }

  private fun runCleanupPass() {
    every { KeyCachingService.isLocked() } returns false
    SignalDatabase.instance!!.deleteSanitizer.cleanPending()
    SignalDatabase.instance!!.deleteSanitizer.close()
  }

  private fun messageExists(id: Long): Boolean {
    return db.query("SELECT 1 FROM ${MessageTable.TABLE_NAME} WHERE ${MessageTable.ID} = $id").use { it.moveToFirst() }
  }

  private fun messageCount(threadId: Long): Int {
    return db.query("SELECT COUNT(*) FROM ${MessageTable.TABLE_NAME} WHERE ${MessageTable.THREAD_ID} = $threadId").use {
      it.moveToFirst()
      it.getInt(0)
    }
  }

  private fun generation(): Long {
    return db.query("SELECT generation FROM ${CollieDeleteSanitizer.TABLE_NAME}").use {
      if (it.moveToFirst()) it.getLong(0) else 0
    }
  }

  private fun snippet(threadId: Long): String? {
    return db.query("SELECT ${ThreadTable.SNIPPET} FROM ${ThreadTable.TABLE_NAME} WHERE ${ThreadTable.ID} = $threadId").use {
      check(it.moveToFirst())
      it.getString(0)
    }
  }

  private fun searchHits(term: String): Int {
    return db.query("SELECT COUNT(*) FROM ${SearchTable.FTS_TABLE_NAME} WHERE ${SearchTable.FTS_TABLE_NAME} MATCH '$term'").use {
      it.moveToFirst()
      it.getInt(0)
    }
  }

  private fun insert(message: IncomingMessage, threadId: Long): Long {
    return SignalDatabase.messages.insertMessageInbox(message, threadId).get().messageId
  }

  private fun recordGenerationAtSnippetWrites() {
    db.execSQL("CREATE TEMP TABLE observed_generation (generation INTEGER NOT NULL)")
    db.execSQL(
      """
      CREATE TEMP TRIGGER observe_snippet AFTER UPDATE OF ${ThreadTable.SNIPPET} ON ${ThreadTable.TABLE_NAME}
      BEGIN
        INSERT INTO observed_generation SELECT COALESCE((SELECT generation FROM ${CollieDeleteSanitizer.TABLE_NAME}), 0);
      END
      """.trimIndent()
    )
  }

  private fun assertMarkedAfterLastSnippetWrite() {
    val atLastWrite = db.query("SELECT MAX(generation) FROM observed_generation").use {
      check(it.moveToFirst() && !it.isNull(0)) { "No snippet was rewritten" }
      it.getLong(0)
    }
    assertThat(CollieDeleteSanitizer.pendingGeneration(db)!!).isGreaterThan(atLastWrite)
  }

  private fun indexBlocksContaining(term: String): Int {
    return db.query("SELECT COUNT(*) FROM ${SearchTable.FTS_TABLE_NAME}_data WHERE instr(block, CAST('$term' AS BLOB)) > 0").use {
      it.moveToFirst()
      it.getInt(0)
    }
  }
}
