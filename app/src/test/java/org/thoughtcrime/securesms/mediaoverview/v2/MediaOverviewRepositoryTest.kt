/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.mediaoverview.v2

import android.content.Context
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.signal.core.models.database.AttachmentId
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.logging.Log
import org.signal.mediaoverview.MediaOverviewItem
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.MediaTable
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobs.MultiDeviceDeleteSyncJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.CoroutineDispatcherRule
import org.thoughtcrime.securesms.testutil.SystemOutLogger
import org.thoughtcrime.securesms.util.AttachmentUtil
import org.thoughtcrime.securesms.util.DateUtils

@OptIn(ExperimentalCoroutinesApi::class)
class MediaOverviewRepositoryTest {

  companion object {
    private val RECIPIENT_ID = RecipientId.from(1)
  }

  private val testDispatcher = UnconfinedTestDispatcher()

  @get:Rule
  val dispatcherRule = CoroutineDispatcherRule(testDispatcher)

  private val context = mockk<Context>(relaxed = true)
  private val attachments = mockk<AttachmentTable>()
  private val messages = mockk<MessageTable>()
  private lateinit var repository: MediaOverviewRepository

  @Before
  fun setUp() {
    Log.initialize(SystemOutLogger())
    mockkObject(CollieFlags)
    every { CollieFlags.attachmentRemoval } returns true
    mockkObject(SignalDatabase.Companion)
    every { SignalDatabase.instance } returns mockk {
      every { attachmentTable } returns attachments
      every { messageTable } returns messages
    }
    mockkStatic(AttachmentUtil::class)
    mockkObject(MultiDeviceDeleteSyncJob.Companion)
    every { MultiDeviceDeleteSyncJob.enqueueMessageDeletes(any()) } just Runs
    every { MultiDeviceDeleteSyncJob.enqueueAttachmentDelete(any(), any()) } just Runs

    repository = MediaOverviewRepository(context)
  }

  @After
  fun tearDown() {
    unmockkAll()
  }

  @Test
  fun `removeAttachments calls removeAttachmentLocally only, skips Key Message, and continues past per-item exceptions`() = runTest(testDispatcher) {
    val first = MediaOverviewItem.Key.Attachment(AttachmentId(1))
    val alreadyRemoved = MediaOverviewItem.Key.Attachment(AttachmentId(2))
    val linkOnly = MediaOverviewItem.Key.Message(3)
    val failing = MediaOverviewItem.Key.Attachment(AttachmentId(4))
    val last = MediaOverviewItem.Key.Attachment(AttachmentId(5))

    every { attachments.removeAttachmentLocally(AttachmentId(1)) } returns true
    every { attachments.removeAttachmentLocally(AttachmentId(2)) } returns false
    every { attachments.removeAttachmentLocally(AttachmentId(4)) } throws IllegalStateException("storage error")
    every { attachments.removeAttachmentLocally(AttachmentId(5)) } returns true

    val progress = mutableListOf<Int>()
    val summary = repository.removeAttachments(
      listOf(first, first, alreadyRemoved, linkOnly, failing, last)
    ) { processed ->
      progress += processed
    }

    assertThat(summary).isEqualTo(
      MediaOverviewRepository.RemovalSummary(
        total = 5,
        removed = 2,
        skipped = 2,
        failed = 1
      )
    )
    assertThat(progress).containsExactly(1, 2, 3, 4, 5)
    verify(exactly = 1) { attachments.removeAttachmentLocally(AttachmentId(1)) }
    verify(exactly = 1) { attachments.removeAttachmentLocally(AttachmentId(2)) }
    verify(exactly = 1) { attachments.removeAttachmentLocally(AttachmentId(4)) }
    verify(exactly = 1) { attachments.removeAttachmentLocally(AttachmentId(5)) }
    verify(exactly = 0) { AttachmentUtil.deleteAttachments(any(), any()) }
    verify(exactly = 0) { MultiDeviceDeleteSyncJob.enqueueMessageDeletes(any()) }
    verify(exactly = 0) { MultiDeviceDeleteSyncJob.enqueueAttachmentDelete(any(), any()) }
    verify(exactly = 0) { messages.deleteMessage(any()) }
  }

  @Test
  fun `removeAttachments rethrows CancellationException without counting it as failed`() = runTest(testDispatcher) {
    val first = MediaOverviewItem.Key.Attachment(AttachmentId(1))
    val second = MediaOverviewItem.Key.Attachment(AttachmentId(2))
    every { attachments.removeAttachmentLocally(AttachmentId(1)) } throws CancellationException("cancelled")

    var caught: CancellationException? = null
    try {
      repository.removeAttachments(listOf(first, second)) {}
    } catch (e: CancellationException) {
      caught = e
    }

    assertThat(caught?.message).isEqualTo("cancelled")
    verify(exactly = 1) { attachments.removeAttachmentLocally(AttachmentId(1)) }
    verify(exactly = 0) { attachments.removeAttachmentLocally(AttachmentId(2)) }
  }

  @Test
  fun `removeAttachments skips all keys without touching database when attachmentRemoval flag is false`() = runTest(testDispatcher) {
    every { CollieFlags.attachmentRemoval } returns false
    val first = MediaOverviewItem.Key.Attachment(AttachmentId(1))
    val second = MediaOverviewItem.Key.Attachment(AttachmentId(2))
    val progress = mutableListOf<Int>()

    val summary = repository.removeAttachments(listOf(first, first, second)) { processed ->
      progress += processed
    }

    assertThat(summary).isEqualTo(
      MediaOverviewRepository.RemovalSummary(
        total = 2,
        removed = 0,
        skipped = 2,
        failed = 0
      )
    )
    assertThat(progress).isEqualTo(emptyList())
    verify(exactly = 0) { attachments.removeAttachmentLocally(any()) }
    verify(exactly = 0) { AttachmentUtil.deleteAttachments(any(), any()) }
    verify(exactly = 0) { MultiDeviceDeleteSyncJob.enqueueMessageDeletes(any()) }
  }

  @Test
  fun `a link without a stored preview opens the address from the message`() = runTest(testDispatcher) {
    val item = toItem(linkRecord(linkUrl = "https://signal.org/body-only"))

    assertThat(item.kind).isEqualTo(MediaOverviewItem.Kind.LINK)
    assertThat(item.linkUrl).isEqualTo("https://signal.org/body-only")
  }

  @Test
  fun `a link with a stored preview keeps the preview address and title`() = runTest(testDispatcher) {
    val preview = """[{"url":"https://signal.org","title":"Signal","description":"","date":0,"attachmentId":null}]"""

    val item = toItem(linkRecord(linkUrl = "https://signal.org", linkPreviewJson = preview))

    assertThat(item.kind).isEqualTo(MediaOverviewItem.Kind.LINK)
    assertThat(item.linkUrl).isEqualTo("https://signal.org")
    assertThat(item.linkTitle).isEqualTo("Signal")
  }

  private suspend fun toItem(record: MediaTable.MediaRecord): MediaOverviewItem {
    mockkObject(SignalStore)
    every { SignalStore.internal } returns mockk { every { showArchiveStateHint } returns false }
    mockkStatic(DateUtils::class)
    every { DateUtils.formatDateWithoutDayOfWeek(any(), any()) } returns ""

    return repository.toItems(listOf(record), mapOf(RECIPIENT_ID to mockk<Recipient>(relaxed = true))).single()
  }

  private fun linkRecord(linkUrl: String, linkPreviewJson: String? = null): MediaTable.MediaRecord {
    return MediaTable.MediaRecord(
      attachment = null,
      recipientId = RECIPIENT_ID,
      threadRecipientId = RECIPIENT_ID,
      threadId = 1,
      messageId = 1,
      date = 0,
      isOutgoing = false,
      linkPreviewJson = linkPreviewJson,
      linkUrl = linkUrl
    )
  }
}
