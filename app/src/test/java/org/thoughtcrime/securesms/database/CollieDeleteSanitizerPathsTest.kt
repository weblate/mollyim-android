/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.contacts.management.ContactsManagementRepository
import org.thoughtcrime.securesms.database.model.ParentStoryId
import org.thoughtcrime.securesms.database.model.StoryType
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobs.ContactDeleteJob
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.testutil.RecipientTestRule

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

    CollieDeleteSanitizer.createTable(db)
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
