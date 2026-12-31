/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.SQLException
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.json.JSONArray
import org.json.JSONObject
import org.signal.core.database.exists
import org.signal.core.database.select
import org.signal.core.database.update
import org.signal.core.models.database.AttachmentId
import org.signal.core.models.media.TransformProperties
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.Base64
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.attachments.Cdn
import org.thoughtcrime.securesms.attachments.DatabaseAttachment
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobs.AttachmentDownloadJob
import org.thoughtcrime.securesms.mms.MediaStream
import org.thoughtcrime.securesms.testutil.RecipientTestRule
import org.thoughtcrime.securesms.testutil.SystemOutLogger
import org.thoughtcrime.securesms.util.MediaUtil
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

@Suppress("ClassName")
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class AttachmentTableTest_removeLocally {

  @get:Rule val recipients = RecipientTestRule()
  @get:Rule val files = TemporaryFolder()

  private val db get() = SignalDatabase.writableDatabase
  private val attachments get() = SignalDatabase.attachments
  private lateinit var sender: RecipientId
  private var threadId = -1L

  companion object {
    @BeforeClass
    @JvmStatic
    fun initializeLog() = Log.initialize(SystemOutLogger())
  }

  @Before
  fun setUp() {
    mockkObject(CollieFlags)
    every { CollieFlags.attachmentRemoval } returns true
    sender = recipients.createRecipient("Attachment sender")
    threadId = SignalDatabase.threads.getOrCreateThreadIdFor(sender, false)
    every { AppDependencies.jobManager.find(any()) } returns emptyList()
  }

  @After
  fun restoreEditionFlag() = unmockkObject(CollieFlags)

  @Test
  fun `disabled attachmentRemoval flag rejects local removal without changing the row`() {
    every { CollieFlags.attachmentRemoval } returns false
    val id = attachment(message())
    val before = row(AttachmentTable.TABLE_NAME, id.id)

    assertFalse(remove(id))
    assertEquals(before, row(AttachmentTable.TABLE_NAME, id.id))
  }

  @Test
  fun `removal preserves message and attachment identity but clears every source of bytes`() {
    val messageId = message("Keep this caption")
    val data = file()
    val thumbnail = file()
    val transfer = file()
    val metadataId = SignalDatabase.attachmentMetadata.insert("metadata-hash", ByteArray(32) { 7 })
    val id = attachment(messageId, data = data, thumbnail = thumbnail, transfer = transfer, metadataId = metadataId)
    val beforeMessage = row(MessageTable.TABLE_NAME, messageId)
    val original = attachments.getAttachment(id)!!
    val jobManager = AppDependencies.jobManager
    clearMocks(jobManager, answers = false)

    assertTrue(remove(id))

    assertEquals(beforeMessage, row(MessageTable.TABLE_NAME, messageId))
    val removed = attachments.getAttachment(id)!!
    assertTrue(removed.isLocallyRemoved)
    assertTrue(removed.isPermanentlyFailed)
    assertFalse(removed.isInProgress)
    assertFalse(removed.hasData)
    assertNull(removed.uri)
    assertNull(removed.thumbnailUri)
    assertEquals(original.mmsId, removed.mmsId)
    assertEquals(original.contentType, removed.contentType)
    assertEquals(original.fileName, removed.fileName)
    assertEquals(original.caption, removed.caption)
    assertEquals(original.uuid, removed.uuid)
    assertEquals(0L, removed.size)
    assertEquals(AttachmentTable.ArchiveTransferState.PERMANENT_FAILURE, removed.archiveTransferState)
    val stored = row(AttachmentTable.TABLE_NAME, id.id)!!
    listOf(
      AttachmentTable.DATA_FILE, AttachmentTable.DATA_RANDOM, AttachmentTable.DATA_HASH_START,
      AttachmentTable.THUMBNAIL_FILE, AttachmentTable.THUMBNAIL_RANDOM, AttachmentTable.TRANSFER_FILE,
      AttachmentTable.REMOTE_KEY, AttachmentTable.REMOTE_LOCATION, AttachmentTable.REMOTE_INCREMENTAL_DIGEST,
      AttachmentTable.ARCHIVE_CDN, AttachmentTable.BLUR_HASH, AttachmentTable.METADATA_ID
    ).forEach { assertNull(it, stored[it]) }
    assertNull(removed.remoteDigest)
    assertNull(removed.dataHash)
    assertFalse(data.exists())
    assertFalse(thumbnail.exists())
    assertFalse(transfer.exists())
    assertFalse(db.exists(AttachmentMetadataTable.TABLE_NAME).where("${AttachmentMetadataTable.ID} = ?", metadataId).run())
    verify { jobManager.cancelAllInQueue(AttachmentDownloadJob.constructQueueString(id)) }
    verify(exactly = 0) { jobManager.add(any<org.thoughtcrime.securesms.jobmanager.Job>()) }
  }

  @Test
  fun `legacy removed attachments still match linked deletion by digest and plaintext hash`() {
    assertLinkedDeletionMatchesRemovedAttachment(hasUuid = false)
  }

  @Test
  fun `removed attachments with a UUID still match linked deletion by digest and plaintext hash`() {
    assertLinkedDeletionMatchesRemovedAttachment(hasUuid = true)
  }

  private fun assertLinkedDeletionMatchesRemovedAttachment(hasUuid: Boolean) {
    listOf(true, false).forEach { matchDigest ->
      val messageId = message()
      val id = attachment(messageId)
      val sibling = attachment(messageId)
      if (!hasUuid) {
        db.update(AttachmentTable.TABLE_NAME).values(AttachmentTable.ATTACHMENT_UUID to null).where("${AttachmentTable.ID} = ?", id.id).run()
      }
      db.update(AttachmentTable.TABLE_NAME)
        .values(AttachmentTable.REMOTE_DIGEST to ByteArray(32) { 12 }, AttachmentTable.DATA_HASH_END to "sibling-hash")
        .where("${AttachmentTable.ID} = ?", sibling.id)
        .run()
      val original = attachments.getAttachment(id)!!
      assertEquals(hasUuid, original.uuid != null)
      val sentTime = row(MessageTable.TABLE_NAME, messageId)!![MessageTable.DATE_SENT] as Long
      val request = AttachmentTable.SyncAttachmentId(
        MessageTable.SyncMessageId(sender, sentTime),
        uuid = null,
        digest = original.remoteDigest.takeIf { matchDigest },
        plaintextHash = original.dataHash.takeUnless { matchDigest }
      )

      assertTrue(remove(id))
      val tombstone = attachments.getAttachment(id)!!
      assertNull(tombstone.remoteKey)
      assertNull(tombstone.remoteDigest)
      assertNull(tombstone.dataHash)
      assertTrue(attachments.deleteAttachments(listOf(request)).isEmpty())
      assertNull(attachments.getAttachment(id))
      assertNotNull(attachments.getAttachment(sibling))
      assertNotNull(row(MessageTable.TABLE_NAME, messageId))
    }
  }

  @Test
  fun `local removal keeps offloaded attachments and their restore identity`() {
    val id = attachment(message(), data = null)
    db.update(AttachmentTable.TABLE_NAME)
      .values(AttachmentTable.TRANSFER_STATE to AttachmentTable.TRANSFER_RESTORE_OFFLOADED)
      .where("${AttachmentTable.ID} = ?", id.id)
      .run()
    val before = row(AttachmentTable.TABLE_NAME, id.id)

    assertFalse(attachments.isAttachmentLocallyRemovable(id))
    assertFalse(remove(id))
    assertEquals(before, row(AttachmentTable.TABLE_NAME, id.id))
  }

  @Test
  fun `removal reports a failed last-reference unlink after retaining the terminal state`() {
    val blockedPath = files.newFolder().apply { resolve("existing").writeText("bytes") }
    val id = attachment(message(), transfer = blockedPath)

    assertThrows(IOException::class.java) { remove(id) }
    assertTrue(attachments.getAttachment(id)!!.isLocallyRemoved)
    assertTrue(blockedPath.exists())
  }

  @Test
  fun `direct story replies in the conversation can remove downloaded attachments`() {
    val parentReply = message()
    val id = attachment(parentReply)
    db.update(MessageTable.TABLE_NAME).values(MessageTable.PARENT_STORY_ID to -3).where("${MessageTable.ID} = ?", parentReply).run()

    assertTrue(attachments.isAttachmentLocallyRemovable(id))
    assertTrue(remove(id))
    assertNotNull(row(MessageTable.TABLE_NAME, parentReply))
  }

  @Test
  fun `media-only message retains a terminal part instead of an empty message`() {
    val messageId = message("")
    val id = attachment(messageId)

    assertTrue(remove(id))

    assertNotNull(row(MessageTable.TABLE_NAME, messageId))
    assertEquals("", row(MessageTable.TABLE_NAME, messageId)!![MessageTable.BODY])
    assertEquals(listOf(id), attachments.getAttachmentsForMessage(messageId).map { it.attachmentId })
    assertTrue(attachments.getAttachment(id)!!.isLocallyRemoved)
  }

  @Test
  fun `selected album part is removed without touching another part or message copy`() {
    val sharedData = file()
    val messageId = message("Album")
    val first = attachment(messageId, data = sharedData)
    val second = attachment(messageId, data = sharedData)
    val copy = attachment(message("Forwarded copy"), data = sharedData)
    val beforeSecond = row(AttachmentTable.TABLE_NAME, second.id)
    val beforeCopy = row(AttachmentTable.TABLE_NAME, copy.id)

    assertTrue(remove(first))

    assertTrue(sharedData.exists())
    assertEquals(beforeSecond, row(AttachmentTable.TABLE_NAME, second.id))
    assertEquals(beforeCopy, row(AttachmentTable.TABLE_NAME, copy.id))
    assertTrue(remove(second))
    assertTrue(sharedData.exists())
    assertTrue(remove(copy))
    assertFalse(sharedData.exists())
  }

  @Test
  fun `a file still used as another thumbnail is retained`() {
    val shared = file()
    val selected = attachment(message(), data = shared)
    val other = attachment(message(), thumbnail = shared)

    assertTrue(remove(selected))

    assertTrue(shared.exists())
    assertEquals(shared.absolutePath, row(AttachmentTable.TABLE_NAME, other.id)!![AttachmentTable.THUMBNAIL_FILE])
  }

  @Test
  fun `missing and repeated selections are no-ops`() {
    val id = attachment(message())
    assertFalse(remove(AttachmentId(Long.MAX_VALUE)))
    assertTrue(remove(id))
    val after = row(AttachmentTable.TABLE_NAME, id.id)
    assertFalse(remove(id))
    assertFalse(attachments.isAttachmentLocallyRemovable(id))
    assertEquals(after, row(AttachmentTable.TABLE_NAME, id.id))
  }

  @Test
  fun `quote sticker and long-text parts are ineligible`() {
    val longText = attachment(message(), contentType = MediaUtil.LONG_TEXT)
    val quote = attachment(message())
    val sticker = attachment(message(), contentType = "image/webp")
    db.update(AttachmentTable.TABLE_NAME).values(AttachmentTable.QUOTE to 1).where("${AttachmentTable.ID} = ?", quote.id).run()
    db.update(AttachmentTable.TABLE_NAME)
      .values(AttachmentTable.STICKER_PACK_ID to "pack", AttachmentTable.STICKER_PACK_KEY to "key", AttachmentTable.STICKER_ID to 1)
      .where("${AttachmentTable.ID} = ?", sticker.id).run()

    listOf(longText, quote, sticker).forEach { id ->
      val before = row(AttachmentTable.TABLE_NAME, id.id)
      assertFalse(remove(id))
      assertEquals(before, row(AttachmentTable.TABLE_NAME, id.id))
    }
  }

  @Test
  fun `view-once story scheduled preview and contact messages are ineligible`() {
    val cases = listOf(
      MessageTable.VIEW_ONCE to 1,
      MessageTable.STORY_TYPE to 1,
      MessageTable.PARENT_STORY_ID to 3,
      MessageTable.SCHEDULED_DATE to 1234,
      MessageTable.LINK_PREVIEWS to "[]",
      MessageTable.SHARED_CONTACTS to "[]"
    )
    cases.forEach { (column, value) ->
      val messageId = message()
      val id = attachment(messageId)
      db.update(MessageTable.TABLE_NAME).values(column to value).where("${MessageTable.ID} = ?", messageId).run()
      assertFalse("Unexpected eligibility for $column", attachments.isAttachmentLocallyRemovable(id))
      assertFalse(remove(id))
    }
  }

  @Test
  fun `pending and failed outgoing messages cannot lose sendable data`() {
    listOf(MessageTypes.BASE_OUTBOX_TYPE, MessageTypes.BASE_SENDING_TYPE, MessageTypes.BASE_SENT_FAILED_TYPE).forEach { type ->
      val id = attachment(message(type = type))
      assertFalse(remove(id))
    }
    assertTrue(remove(attachment(message(type = MessageTypes.BASE_SENT_TYPE))))
  }

  @Test
  fun `a stale selection cannot mutate an earlier revision`() {
    val original = message()
    val selected = attachment(original)
    assertTrue(attachments.isAttachmentLocallyRemovable(selected))
    val latest = message("Edited")
    db.update(MessageTable.TABLE_NAME).values(MessageTable.LATEST_REVISION_ID to latest).where("${MessageTable.ID} = ?", original).run()

    assertFalse(remove(selected))
    assertFalse(attachments.getAttachment(selected)!!.isLocallyRemoved)
  }

  @Test
  fun `shared metadata survives until its final reference is removed`() {
    val metadataId = SignalDatabase.attachmentMetadata.insert("shared", ByteArray(32) { 9 })
    val first = attachment(message(), metadataId = metadataId)
    val second = attachment(message(), metadataId = metadataId)
    assertTrue(remove(first))
    assertTrue(db.exists(AttachmentMetadataTable.TABLE_NAME).where("${AttachmentMetadataTable.ID} = ?", metadataId).run())
    assertTrue(remove(second))
    assertFalse(db.exists(AttachmentMetadataTable.TABLE_NAME).where("${AttachmentMetadataTable.ID} = ?", metadataId).run())
  }

  @Test
  fun `queued state changes and backfill cannot re-arm locally removed data`() {
    val messageId = message()
    val id = attachment(messageId)
    val old = attachments.getAttachment(id)!!
    assertTrue(remove(id))

    attachments.setTransferState(messageId, id, AttachmentTable.TRANSFER_PROGRESS_STARTED)
    attachments.setTransferProgressPermanentFailure(id, messageId)
    attachments.setRestoreTransferState(id, AttachmentTable.TRANSFER_NEEDS_RESTORE)
    attachments.setRestoreTransferState(id, AttachmentTable.TRANSFER_PROGRESS_PERMANENT_FAILURE)
    attachments.setThumbnailRestoreState(id, AttachmentTable.ThumbnailRestoreState.NEEDS_RESTORE)
    attachments.markAttachmentUploaded(messageId, old)
    assertFalse(attachments.updatePointerFromBackfill(id, old))
    assertNull(attachments.getUploadCandidate(id))
    assertNull(AttachmentDownloadJob.downloadAttachmentIfNeeded(attachments.getAttachment(id)!!))
    assertThrows(IOException::class.java) { attachments.getOrCreateTransferFile(id) }
    assertTrue(attachments.getAttachment(id)!!.isLocallyRemoved)
    assertNull(attachments.getAttachment(id)!!.remoteKey)
    assertEquals(AttachmentTable.ThumbnailRestoreState.PERMANENT_FAILURE, attachments.getAttachment(id)!!.thumbnailRestoreState)
  }

  @Test
  fun `removal invalidates captured archive v2 ownership before stale completion`() {
    val id = attachment(message(), data = file())
    db.update(AttachmentTable.TABLE_NAME)
      .values(AttachmentTable.ARCHIVE_TRANSFER_STATE to AttachmentTable.ArchiveTransferState.NONE.value)
      .where("${AttachmentTable.ID} = ?", id.id)
      .run()
    val owner = attachments.archiveOwnerToken(attachments.getUploadCandidate(id)!!)
    assertTrue(attachments.markArchivePendingIfOwnerMatches(id, owner, AttachmentTable.ArchiveTransferState.UPLOAD_IN_PROGRESS))

    assertTrue(remove(id))

    assertNull(attachments.getArchiveCandidateIfOwnerMatches(id, owner))
    assertFalse(attachments.markArchivePendingIfOwnerMatches(id, owner, AttachmentTable.ArchiveTransferState.COPY_PENDING))
    assertEquals(AttachmentTable.ArchiveTransferState.PERMANENT_FAILURE, attachments.getArchiveTransferState(id))
  }

  @Test
  fun `download that completes after removal cannot publish bytes or leave its output file`() {
    val messageId = message()
    val id = attachment(messageId)
    val beforeFiles = partFiles()
    val input = object : ByteArrayInputStream(ByteArray(128) { 13 }) {
      private var removed = false
      override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (!removed) {
          removed = true
          assertTrue(remove(id))
        }
        return super.read(buffer, offset, length)
      }
    }

    attachments.finalizeAttachmentAfterDownload(messageId, id, input)

    assertTrue(attachments.getAttachment(id)!!.isLocallyRemoved)
    assertNull(attachments.getDataFileInfo(id))
    assertEquals(beforeFiles, partFiles())
  }

  @Test
  fun `stale thumbnail completion discards unreferenced output and transfer files`() {
    val id = attachment(message())
    val old = attachments.getAttachment(id)!!
    assertTrue(remove(id))
    val beforeFiles = partFiles()
    val transfer = file()

    attachments.finalizeAttachmentThumbnailAfterDownload(id, old.dataHash, old.remoteKey, ByteArrayInputStream(byteArrayOf(1, 2, 3)), transfer)
    attachments.finalizeAttachmentThumbnailAfterUpload(id, old.dataHash, old.remoteKey, byteArrayOf(4, 5, 6))

    assertFalse(transfer.exists())
    assertEquals(beforeFiles, partFiles())
    assertNull(attachments.getThumbnailFileInfo(id))
    assertTrue(attachments.getAttachment(id)!!.isLocallyRemoved)
  }

  @Test
  fun `thumbnail publication skips a matching terminal row but updates its live alias`() {
    val terminal = attachment(message())
    val alias = attachment(message())
    val original = attachments.getAttachment(terminal)!!
    db.update(AttachmentTable.TABLE_NAME)
      .values(AttachmentTable.TRANSFER_STATE to AttachmentTable.TRANSFER_REMOVED_LOCALLY)
      .where("${AttachmentTable.ID} = ?", terminal.id)
      .run()

    val received = file()
    attachments.finalizeAttachmentThumbnailAfterDownload(terminal, original.dataHash, original.remoteKey, ByteArrayInputStream(byteArrayOf(1, 2, 3)), received)
    assertFalse(received.exists())
    assertNull(row(AttachmentTable.TABLE_NAME, terminal.id)!![AttachmentTable.THUMBNAIL_FILE])
    assertNotNull(attachments.getThumbnailFileInfo(alias))

    attachments.finalizeAttachmentThumbnailAfterUpload(terminal, original.dataHash, original.remoteKey, byteArrayOf(4, 5, 6))
    assertNull(row(AttachmentTable.TABLE_NAME, terminal.id)!![AttachmentTable.THUMBNAIL_FILE])
    assertNotNull(attachments.getThumbnailFileInfo(alias))
  }

  @Test
  fun `copying another attachment cannot fill a removed destination`() {
    val source = attachment(message(), data = file())
    val destination = attachment(message())
    assertTrue(remove(destination))

    attachments.copyAttachmentData(source, destination)

    assertTrue(attachments.getAttachment(destination)!!.isLocallyRemoved)
    assertNull(attachments.getDataFileInfo(destination))
  }

  @Test
  fun `key preparation cannot copy a thumbnail removed after duplicate selection`() {
    val sharedData = file()
    val thumbnail = file()
    val source = attachment(message(), data = sharedData, thumbnail = thumbnail)
    val target = keyPreparationTarget(sharedData)
    val sourceKey = attachments.getAttachment(source)!!.remoteKey

    removeAfterDuplicateSelection("Found duplicate with full remote data.", source) {
      attachments.createRemoteKeyIfNecessary(target)
    }

    assertTrue(sharedData.exists())
    assertFalse(thumbnail.exists())
    assertTrue(attachments.getAttachment(source)!!.isLocallyRemoved)
    assertEquals(sourceKey, attachments.getAttachment(target)!!.remoteKey)
    assertNull(attachments.getThumbnailFileInfo(target))
    assertEquals(AttachmentTable.ThumbnailRestoreState.NONE, attachments.getAttachment(target)!!.thumbnailRestoreState)
  }

  @Test
  fun `archive key preparation cannot copy a thumbnail removed after duplicate selection`() {
    val sharedData = file()
    val thumbnail = file()
    val source = attachment(message(), data = sharedData, thumbnail = thumbnail)
    val target = keyPreparationTarget(sharedData)
    val sourceKey = attachments.getAttachment(source)!!.remoteKey

    removeAfterDuplicateSelection("Missing key but found same data file", source) {
      assertEquals(1, attachments.createRemoteKeyForAttachmentsThatNeedArchiveUpload().totalCount)
    }

    assertTrue(sharedData.exists())
    assertFalse(thumbnail.exists())
    assertTrue(attachments.getAttachment(source)!!.isLocallyRemoved)
    assertEquals(sourceKey, attachments.getAttachment(target)!!.remoteKey)
    assertNull(attachments.getThumbnailFileInfo(target))
    assertEquals(AttachmentTable.ThumbnailRestoreState.NONE, attachments.getAttachment(target)!!.thumbnailRestoreState)
  }

  @Test
  fun `thumbnail copied before removal stays available to the other attachment`() {
    for (archivePreparation in listOf(false, true)) {
      val sharedData = file()
      val thumbnail = file()
      val source = attachment(message(), data = sharedData, thumbnail = thumbnail)
      val target = keyPreparationTarget(sharedData)
      if (archivePreparation) {
        assertEquals(1, attachments.createRemoteKeyForAttachmentsThatNeedArchiveUpload().totalCount)
      } else {
        attachments.createRemoteKeyIfNecessary(target)
      }
      assertEquals(thumbnail.absolutePath, attachments.getThumbnailFileInfo(target)!!.file.absolutePath)

      assertTrue(remove(source))

      assertTrue(sharedData.exists())
      assertTrue(thumbnail.exists())
      assertEquals(thumbnail.absolutePath, attachments.getThumbnailFileInfo(target)!!.file.absolutePath)
      assertEquals(AttachmentTable.ThumbnailRestoreState.FINISHED, attachments.getAttachment(target)!!.thumbnailRestoreState)
    }
  }

  @Test
  fun `key preparation respects disabled thumbnail copying`() {
    val sharedData = file()
    val source = attachment(message(), data = sharedData, thumbnail = file())
    val target = keyPreparationTarget(sharedData)

    attachments.createRemoteKeyIfNecessary(target, copyThumbnailInfo = false)

    assertEquals(attachments.getAttachment(source)!!.remoteKey, attachments.getAttachment(target)!!.remoteKey)
    assertNull(attachments.getThumbnailFileInfo(target))
    assertEquals(AttachmentTable.ThumbnailRestoreState.NONE, attachments.getAttachment(target)!!.thumbnailRestoreState)
  }

  @Test
  fun `cancellation failure does not prevent committed removal cleanup or refresh`() {
    val data = file()
    val messageId = message("Retained text")
    val id = attachment(messageId, data = data)
    every { AppDependencies.jobManager.find(any()) } throws IllegalStateException("Queue unavailable")

    assertTrue(remove(id))

    assertTrue(attachments.getAttachment(id)!!.isLocallyRemoved)
    assertFalse(data.exists())
    assertEquals(messageId, SignalDatabase.threads.getThreadRecord(threadId)!!.snippetMessageId)
    assertNull(SignalDatabase.threads.getThreadRecord(threadId)!!.snippetUri)
  }

  @Test
  fun `terminal rows never expose data or thumbnail URIs even if stale flags remain`() {
    val id = attachment(message(), contentType = "image/jpeg", data = file(), thumbnail = file())
    db.update(AttachmentTable.TABLE_NAME).values(AttachmentTable.TRANSFER_STATE to AttachmentTable.TRANSFER_REMOVED_LOCALLY)
      .where("${AttachmentTable.ID} = ?", id.id).run()

    val removed = attachments.getAttachment(id)!!

    assertTrue(removed.hasData)
    assertNull(removed.uri)
    assertNull(removed.publicUri)
    assertNull(removed.thumbnailUri)
    assertNull(removed.displayUri)
    assertFalse(removed.isMediaNoLongerAvailableForDownload)
  }

  @Test
  fun `transformation finishing after removal cannot publish a replacement file`() {
    val id = attachment(message(), data = file())
    val original = attachments.getAttachment(id)!!
    val beforeFiles = partFiles()

    attachments.updateAttachmentDataForTest(original, MediaStream(ByteArrayInputStream(byteArrayOf(1, 2, 3)), "application/pdf", 0, 0)) {
      assertTrue(remove(id))
    }

    assertTrue(attachments.getAttachment(id)!!.isLocallyRemoved)
    assertNull(attachments.getDataFileInfo(id))
    assertEquals(beforeFiles, partFiles())
  }

  @Test
  fun `removal writes exact literal tombstone columns and preserves linked-deletion digests`() {
    val data = file()
    val thumbnail = file()
    val transfer = file()
    val metadataId = SignalDatabase.attachmentMetadata.insert("golden-metadata-hash", ByteArray(32) { 11 })
    val digestBytes = ByteArray(32) { 8 }
    val id = attachment(message("Golden tombstone"), data = data, thumbnail = thumbnail, transfer = transfer, metadataId = metadataId)
    db.update(AttachmentTable.TABLE_NAME)
      .values(
        AttachmentTable.REMOTE_INCREMENTAL_DIGEST_CHUNK_SIZE to 65_536,
        AttachmentTable.CDN_NUMBER to Cdn.CDN_2.serialize(),
        AttachmentTable.UPLOAD_TIMESTAMP to 1_700_000_000_000L,
        AttachmentTable.OFFLOAD_RESTORED_AT to 1_700_000_000_123L,
        AttachmentTable.FAST_PREFLIGHT_ID to "preflight-golden",
        AttachmentTable.BLUR_HASH to "L6PZfSi_.AyE_3t7t7R**0o#DgR4",
        AttachmentTable.TRANSFORM_PROPERTIES to TransformProperties.forSkipTransform().serialize(),
        AttachmentTable.DATA_HASH_END to "end-hash-golden",
        AttachmentTable.REMOTE_DIGEST to digestBytes
      )
      .where("${AttachmentTable.ID} = ?", id.id)
      .run()

    val beforeRow = row(AttachmentTable.TABLE_NAME, id.id)!!
    val expectedOverlay = mapOf<String, Any?>(
      AttachmentTable.TRANSFER_STATE to 8L,
      AttachmentTable.DATA_FILE to null,
      AttachmentTable.DATA_RANDOM to null,
      AttachmentTable.DATA_HASH_START to null,
      AttachmentTable.DATA_SIZE to 0L,
      AttachmentTable.THUMBNAIL_FILE to null,
      AttachmentTable.THUMBNAIL_RANDOM to null,
      AttachmentTable.TRANSFER_FILE to null,
      AttachmentTable.REMOTE_KEY to null,
      AttachmentTable.REMOTE_LOCATION to null,
      AttachmentTable.REMOTE_INCREMENTAL_DIGEST to null,
      AttachmentTable.REMOTE_INCREMENTAL_DIGEST_CHUNK_SIZE to 0L,
      AttachmentTable.CDN_NUMBER to 0L,
      AttachmentTable.ARCHIVE_CDN to null,
      AttachmentTable.ARCHIVE_TRANSFER_STATE to 4L,
      AttachmentTable.ARCHIVE_THUMBNAIL_TRANSFER_STATE to 4L,
      AttachmentTable.THUMBNAIL_RESTORE_STATE to 4L,
      AttachmentTable.UPLOAD_TIMESTAMP to 0L,
      AttachmentTable.OFFLOAD_RESTORED_AT to 0L,
      AttachmentTable.FAST_PREFLIGHT_ID to null,
      AttachmentTable.BLUR_HASH to null,
      AttachmentTable.TRANSFORM_PROPERTIES to null,
      AttachmentTable.METADATA_ID to null
    )
    expectedOverlay.forEach { (column, expected) ->
      assertNotEquals("Expected non-tombstone precondition for $column", expected, beforeRow[column])
    }

    assertTrue(remove(id))

    val afterRow = row(AttachmentTable.TABLE_NAME, id.id)!!
    assertEquals(beforeRow + expectedOverlay, afterRow)
    assertEquals("end-hash-golden", afterRow[AttachmentTable.DATA_HASH_END])
    assertEquals(digestBytes.toList(), afterRow[AttachmentTable.REMOTE_DIGEST])
    assertFalse(db.exists(AttachmentMetadataTable.TABLE_NAME).where("${AttachmentMetadataTable.ID} = ?", metadataId).run())
  }

  @Test
  fun `malformed cdn_number throws without writing tombstone or unlinking files`() {
    val data = file()
    val thumbnail = file()
    val transfer = file()
    val metadataId = SignalDatabase.attachmentMetadata.insert("malformed-cdn-hash", ByteArray(32) { 15 })
    val id = attachment(message("Malformed CDN"), data = data, thumbnail = thumbnail, transfer = transfer, metadataId = metadataId)
    db.update(AttachmentTable.TABLE_NAME)
      .values(AttachmentTable.CDN_NUMBER to 99)
      .where("${AttachmentTable.ID} = ?", id.id)
      .run()
    val before = row(AttachmentTable.TABLE_NAME, id.id)!!

    assertThrows(NoSuchElementException::class.java) { attachments.isAttachmentLocallyRemovable(id) }
    assertThrows(NoSuchElementException::class.java) { remove(id) }

    assertEquals(before, row(AttachmentTable.TABLE_NAME, id.id))
    assertTrue(db.exists(AttachmentMetadataTable.TABLE_NAME).where("${AttachmentMetadataTable.ID} = ?", metadataId).run())
    assertTrue(data.exists())
    assertTrue(thumbnail.exists())
    assertTrue(transfer.exists())
  }

  @Test
  fun `malformed sticker metadata with nonnegative sticker_id throws without writing tombstone or unlinking files`() {
    val cases = listOf(
      Triple(0, null, "key"),
      Triple(1, "pack", null),
      Triple(0, null, null)
    )
    cases.forEachIndexed { index, (stickerId, packId, packKey) ->
      val data = file()
      val metadataId = SignalDatabase.attachmentMetadata.insert("malformed-sticker-$index", ByteArray(32) { (16 + index).toByte() })
      val id = attachment(message("Malformed sticker $index"), contentType = "image/webp", data = data, metadataId = metadataId)
      db.update(AttachmentTable.TABLE_NAME)
        .values(
          AttachmentTable.STICKER_ID to stickerId,
          AttachmentTable.STICKER_PACK_ID to packId,
          AttachmentTable.STICKER_PACK_KEY to packKey
        )
        .where("${AttachmentTable.ID} = ?", id.id)
        .run()
      val before = row(AttachmentTable.TABLE_NAME, id.id)!!

      assertThrows(NullPointerException::class.java) { attachments.isAttachmentLocallyRemovable(id) }
      assertThrows(NullPointerException::class.java) { remove(id) }

      assertEquals(before, row(AttachmentTable.TABLE_NAME, id.id))
      assertTrue(db.exists(AttachmentMetadataTable.TABLE_NAME).where("${AttachmentMetadataTable.ID} = ?", metadataId).run())
      assertTrue(data.exists())
    }
  }

  @Test
  fun `removal invalidates literal persisted archive-owner-v2 and archive-owner-v1 tokens`() {
    val fixedUuid = UUID.fromString("00000000-0000-4000-8000-000000000001")
    val randomBytes = ByteArray(32) { 5 }
    val thumbRandomBytes = ByteArray(32) { 6 }
    val remoteKey = Base64.encodeWithPadding(ByteArray(64) { 7 })
    val remoteDigest = ByteArray(32) { 8 }
    val incrementalDigest = ByteArray(32) { 9 }
    val canonicalAttachment = DatabaseAttachment(
      attachmentId = AttachmentId(1L),
      mmsId = 10L,
      hasData = true,
      hasThumbnail = false,
      contentType = "application/pdf",
      transferProgress = AttachmentTable.TRANSFER_PROGRESS_DONE,
      size = 128L,
      fileName = "document.pdf",
      cdn = Cdn.CDN_0,
      location = "remote-object",
      key = remoteKey,
      digest = remoteDigest,
      incrementalDigest = incrementalDigest,
      incrementalMacChunkSize = 0,
      fastPreflightId = null,
      voiceNote = false,
      borderless = false,
      videoGif = false,
      width = 0,
      height = 0,
      quote = false,
      caption = "Attachment caption",
      stickerLocator = null,
      blurHash = null,
      audioHash = null,
      transformProperties = null,
      displayOrder = 0,
      uploadTimestamp = 0L,
      dataHash = "end-hash-golden",
      archiveCdn = 3,
      thumbnailRestoreState = AttachmentTable.ThumbnailRestoreState.FINISHED,
      archiveTransferState = AttachmentTable.ArchiveTransferState.NONE,
      archiveThumbnailTransferState = AttachmentTable.ArchiveTransferState.FINISHED,
      uuid = fixedUuid,
      quoteTargetContentType = null,
      metadata = null
    )
    val canonicalCandidate = AttachmentTable.UploadCandidate(
      attachment = canonicalAttachment,
      info = AttachmentTable.DataFileInfo(
        id = AttachmentId(1L),
        file = File("part-golden-1.mms"),
        length = 128L,
        random = randomBytes,
        hashStart = "hash",
        hashEnd = "end-hash-golden",
        transformProperties = TransformProperties.empty(),
        uploadTimestamp = 0L,
        archiveCdn = 3,
        archiveTransferState = AttachmentTable.ArchiveTransferState.NONE.value,
        thumbnailFile = "thumb-golden-1.mms",
        thumbnailRandom = thumbRandomBytes,
        thumbnailRestoreState = AttachmentTable.ThumbnailRestoreState.FINISHED.value,
        metadataId = 42L
      ),
      filePath = "part-golden-1.mms",
      random = randomBytes
    )
    assertEquals("archive-owner-v2:IWQQv7Lgju05SJVNSngJUGF4Va1+sBR6O9wImY8zdsk=", attachments.archiveOwnerToken(canonicalCandidate))
    assertEquals("archive-owner-v1:QYLgXZze2lTdyzkraY5NavZTIok4Zqri5keRLOIAcMU=", attachments.archiveOwnerTokenV1(canonicalCandidate))

    val data = file()
    val thumbnail = file()
    val metadataId = SignalDatabase.attachmentMetadata.insert("owner-token-hash", ByteArray(32) { 10 })
    val id = attachment(message(), data = data, thumbnail = thumbnail, metadataId = metadataId)
    db.update(AttachmentTable.TABLE_NAME)
      .values(
        AttachmentTable.ATTACHMENT_UUID to fixedUuid.toString(),
        AttachmentTable.DATA_HASH_END to "end-hash-golden",
        AttachmentTable.ARCHIVE_TRANSFER_STATE to AttachmentTable.ArchiveTransferState.NONE.value
      )
      .where("${AttachmentTable.ID} = ?", id.id)
      .run()

    fun sha256Owner(prefix: String, fields: List<Any?>): String {
      val json = JSONArray().put(prefix)
      fields.forEach { json.put(it ?: JSONObject.NULL) }
      return "$prefix:" + Base64.encodeWithPadding(MessageDigest.getInstance("SHA-256").digest(json.toString().toByteArray(Charsets.UTF_8)))
    }

    val emptyTransform = TransformProperties.empty().serialize()
    val expectedV2 = sha256Owner(
      "archive-owner-v2",
      listOf(
        data.absolutePath, Base64.encodeWithPadding(randomBytes), "remote-object", remoteKey, "end-hash-golden",
        Base64.encodeWithPadding(remoteDigest), Base64.encodeWithPadding(incrementalDigest), 0, 0L, 0,
        128L, AttachmentTable.TRANSFER_PROGRESS_DONE, null, 3,
        "application/pdf", "document.pdf", "Attachment caption", fixedUuid.toString(), 0, 0,
        false, false, false, emptyTransform, metadataId
      )
    )
    val expectedV1 = sha256Owner(
      "archive-owner-v1",
      listOf(
        data.absolutePath, Base64.encodeWithPadding(randomBytes), "remote-object", remoteKey, "end-hash-golden",
        Base64.encodeWithPadding(remoteDigest), Base64.encodeWithPadding(incrementalDigest), 0, 0L, 0,
        128L, null, 3, AttachmentTable.ArchiveTransferState.FINISHED.value,
        "application/pdf", "document.pdf", "Attachment caption", fixedUuid.toString(), 0, 0,
        false, false, false, emptyTransform,
        thumbnail.absolutePath, Base64.encodeWithPadding(thumbRandomBytes), AttachmentTable.ThumbnailRestoreState.FINISHED.value,
        metadataId
      )
    )

    assertNotNull(attachments.getArchiveCandidateIfOwnerMatches(id, expectedV2))
    assertNotNull(attachments.getArchiveCandidateIfOwnerMatches(id, expectedV1))
    assertTrue(attachments.markArchivePendingIfOwnerMatches(id, expectedV2, AttachmentTable.ArchiveTransferState.UPLOAD_IN_PROGRESS))

    assertTrue(remove(id))

    assertNull(attachments.getArchiveCandidateIfOwnerMatches(id, expectedV2))
    assertNull(attachments.getArchiveCandidateIfOwnerMatches(id, expectedV1))
    assertFalse(attachments.markArchivePendingIfOwnerMatches(id, expectedV2, AttachmentTable.ArchiveTransferState.COPY_PENDING))
    assertFalse(attachments.markArchivePendingIfOwnerMatches(id, expectedV1, AttachmentTable.ArchiveTransferState.COPY_PENDING))
    assertEquals(AttachmentTable.ArchiveTransferState.PERMANENT_FAILURE, attachments.getArchiveTransferState(id))
  }

  @Test
  fun `eligibility matrix rejects all non-done transfer states missing files invalid content types and stickers`() {
    listOf(
      AttachmentTable.TRANSFER_PROGRESS_STARTED,
      AttachmentTable.TRANSFER_PROGRESS_PENDING,
      AttachmentTable.TRANSFER_PROGRESS_FAILED,
      AttachmentTable.TRANSFER_PROGRESS_PERMANENT_FAILURE,
      AttachmentTable.TRANSFER_NEEDS_RESTORE,
      AttachmentTable.TRANSFER_RESTORE_IN_PROGRESS,
      AttachmentTable.TRANSFER_RESTORE_OFFLOADED,
      AttachmentTable.TRANSFER_REMOVED_LOCALLY
    ).forEach { state ->
      val data = file()
      val id = attachment(message(), data = data)
      db.update(AttachmentTable.TABLE_NAME)
        .values(AttachmentTable.TRANSFER_STATE to state)
        .where("${AttachmentTable.ID} = ?", id.id)
        .run()
      val before = row(AttachmentTable.TABLE_NAME, id.id)
      assertFalse("Expected transfer_state=$state to be ineligible", attachments.isAttachmentLocallyRemovable(id))
      assertFalse("Expected transfer_state=$state removal to fail", remove(id))
      assertEquals(before, row(AttachmentTable.TABLE_NAME, id.id))
      assertTrue(data.exists())
    }

    val nullData = attachment(message(), data = null)
    val missingData = attachment(message(), data = File(files.root, "does-not-exist.bin"))
    val dirData = attachment(message(), data = files.newFolder("not-a-regular-file"))
    listOf(nullData, missingData, dirData).forEach { id ->
      val before = row(AttachmentTable.TABLE_NAME, id.id)
      assertFalse(attachments.isAttachmentLocallyRemovable(id))
      assertFalse(remove(id))
      assertEquals(before, row(AttachmentTable.TABLE_NAME, id.id))
    }

    listOf(null, MediaUtil.LONG_TEXT, MediaUtil.VIEW_ONCE, " image/gif ").forEach { invalidType ->
      val id = attachment(message(), data = file())
      db.update(AttachmentTable.TABLE_NAME)
        .values(AttachmentTable.CONTENT_TYPE to invalidType)
        .where("${AttachmentTable.ID} = ?", id.id)
        .run()
      val before = row(AttachmentTable.TABLE_NAME, id.id)
      assertFalse("Expected content_type=$invalidType to be ineligible", attachments.isAttachmentLocallyRemovable(id))
      assertFalse(remove(id))
      assertEquals(before, row(AttachmentTable.TABLE_NAME, id.id))
    }

    listOf("image/jpeg", "video/mp4", "audio/aac", "application/pdf", "image/webp").forEach { eligibleType ->
      val id = attachment(message(), contentType = eligibleType, data = file())
      assertTrue("Expected content_type=$eligibleType to be eligible", attachments.isAttachmentLocallyRemovable(id))
    }

    listOf(0, 1).forEach { stickerId ->
      val id = attachment(message(), contentType = "image/webp", data = file())
      db.update(AttachmentTable.TABLE_NAME)
        .values(
          AttachmentTable.STICKER_PACK_ID to "pack",
          AttachmentTable.STICKER_PACK_KEY to "key",
          AttachmentTable.STICKER_ID to stickerId
        )
        .where("${AttachmentTable.ID} = ?", id.id)
        .run()
      val before = row(AttachmentTable.TABLE_NAME, id.id)
      assertFalse("Expected sticker_id=$stickerId to be ineligible", attachments.isAttachmentLocallyRemovable(id))
      assertFalse(remove(id))
      assertEquals(before, row(AttachmentTable.TABLE_NAME, id.id))
    }
  }

  @Test
  fun `writer transaction rechecks eligibility atomically without partial writes or metadata cleanup on TOCTOU`() {
    listOf("latest_revision_id", "transfer_state").forEach { mutation ->
      val messageId = message("Original")
      val data = file()
      val thumbnail = file()
      val transfer = file()
      val metadataId = SignalDatabase.attachmentMetadata.insert("toctou-$mutation", ByteArray(32) { 14 })
      val id = attachment(messageId, data = data, thumbnail = thumbnail, transfer = transfer, metadataId = metadataId)

      assertTrue(attachments.isAttachmentLocallyRemovable(id))

      when (mutation) {
        "latest_revision_id" -> {
          val newer = message("Edited")
          db.update(MessageTable.TABLE_NAME)
            .values(MessageTable.LATEST_REVISION_ID to newer)
            .where("${MessageTable.ID} = ?", messageId)
            .run()
        }
        "transfer_state" -> {
          db.update(AttachmentTable.TABLE_NAME)
            .values(AttachmentTable.TRANSFER_STATE to AttachmentTable.TRANSFER_PROGRESS_STARTED)
            .where("${AttachmentTable.ID} = ?", id.id)
            .run()
        }
      }

      val beforeRow = row(AttachmentTable.TABLE_NAME, id.id)
      assertFalse("Expected TOCTOU rejection after $mutation mutation", remove(id))
      assertEquals(beforeRow, row(AttachmentTable.TABLE_NAME, id.id))
      assertTrue(db.exists(AttachmentMetadataTable.TABLE_NAME).where("${AttachmentMetadataTable.ID} = ?", metadataId).run())
      assertTrue(data.exists())
      assertTrue(thumbnail.exists())
      assertTrue(transfer.exists())
    }
  }

  @Test
  fun `eligibility check executes inside SQLite writer transaction before tombstone update`() {
    val id = attachment(message("In-transaction check"), data = file())
    val observedInTransaction = mutableListOf<Boolean>()
    val observedTransferState = mutableListOf<Long?>()
    mockkStatic(MediaUtil::class)
    try {
      every { MediaUtil.isLongTextType(any()) } answers {
        observedInTransaction += db.inTransaction()
        observedTransferState += row(AttachmentTable.TABLE_NAME, id.id)?.get(AttachmentTable.TRANSFER_STATE) as Long?
        callOriginal()
      }
      assertTrue(remove(id))
    } finally {
      unmockkStatic(MediaUtil::class)
    }

    assertTrue("Expected eligibility check to invoke MediaUtil.isLongTextType", observedInTransaction.isNotEmpty())
    assertTrue("Expected eligibility check to run inside SQLite writer transaction", observedInTransaction.first())
    assertEquals(AttachmentTable.TRANSFER_PROGRESS_DONE.toLong(), observedTransferState.first())
  }

  @Test
  fun `metadata cleanup failure after tombstone update rolls back row and suppresses post-write effects`() {
    val messageId = message("Rollback on metadata failure")
    val data = file()
    val thumbnail = file()
    val transfer = file()
    val metadataId = SignalDatabase.attachmentMetadata.insert("rollback-metadata-hash", ByteArray(32) { 19 })
    val id = attachment(messageId, data = data, thumbnail = thumbnail, transfer = transfer, metadataId = metadataId)
    val beforeRow = row(AttachmentTable.TABLE_NAME, id.id)!!
    val beforeMessage = row(MessageTable.TABLE_NAME, messageId)!!
    val jobManager = AppDependencies.jobManager
    val databaseObserver = AppDependencies.databaseObserver
    clearMocks(jobManager, databaseObserver, answers = false)

    val triggerName = "test_abort_attachment_metadata_delete"
    db.execSQL(
      """
      CREATE TEMP TRIGGER $triggerName
      BEFORE DELETE ON ${AttachmentMetadataTable.TABLE_NAME}
      WHEN (SELECT ${AttachmentTable.TRANSFER_STATE} FROM ${AttachmentTable.TABLE_NAME} WHERE ${AttachmentTable.ID} = ${id.id}) = 8
      BEGIN
        SELECT RAISE(ABORT, 'injected metadata cleanup failure');
      END
      """.trimIndent()
    )
    try {
      val thrown = assertThrows(SQLException::class.java) { remove(id) }
      assertTrue("Unexpected SQLite failure: ${thrown.message}", thrown.message?.contains("injected metadata cleanup failure") == true)
    } finally {
      db.execSQL("DROP TRIGGER IF EXISTS $triggerName")
    }

    assertEquals(beforeRow, row(AttachmentTable.TABLE_NAME, id.id))
    assertEquals(beforeMessage, row(MessageTable.TABLE_NAME, messageId))
    assertTrue(db.exists(AttachmentMetadataTable.TABLE_NAME).where("${AttachmentMetadataTable.ID} = ?", metadataId).run())
    assertTrue(data.exists())
    assertTrue(thumbnail.exists())
    assertTrue(transfer.exists())
    verify(exactly = 0) { jobManager.cancelAllInQueue(any()) }
    verify(exactly = 0) { jobManager.find(any()) }
    verify(exactly = 0) { databaseObserver.notifyMessageUpdateObservers(any()) }
    verify(exactly = 0) { databaseObserver.notifyAttachmentDeletedObservers() }
    verify(exactly = 0) { databaseObserver.notifyAttachmentUpdatedObservers() }
    verify(exactly = 0) { databaseObserver.notifyConversationListeners(any<Long>()) }
    verify(exactly = 0) { databaseObserver.notifyConversationListListeners() }
  }

  @Test
  fun `CollieAttachmentRemoval runs reader inside transaction and deletes files only after commit`() {
    val data = file()
    val id = attachment(message("Direct transaction boundary"), data = data)
    val loaded = attachments.getAttachment(id)!!

    var checkReaderInTx = false
    val checkResult = CollieAttachmentRemoval.isLocallyRemovable(attachments, id) { txDb, attachmentId ->
      assertEquals(id, attachmentId)
      checkReaderInTx = txDb.inTransaction()
      loaded to data.absolutePath
    }
    assertTrue(checkResult)
    assertTrue("Expected isLocallyRemovable reader to run inside SQLite transaction", checkReaderInTx)

    var removeReaderInTx = false
    var deleteFilesCalled = false
    var deleteFilesInTx = true
    var transferStateDuringDelete: Long? = null
    val removeResult = runBlocking(Dispatchers.IO) {
      CollieAttachmentRemoval.removeLocally(
        table = attachments,
        id = id,
        readAttachmentWithDataFile = { txDb, attachmentId ->
          assertEquals(id, attachmentId)
          removeReaderInTx = txDb.inTransaction()
          loaded to data.absolutePath
        },
        deleteDataFiles = { paths, _ ->
          deleteFilesCalled = true
          deleteFilesInTx = db.inTransaction()
          transferStateDuringDelete = row(AttachmentTable.TABLE_NAME, id.id)?.get(AttachmentTable.TRANSFER_STATE) as Long?
          assertEquals(setOf(data.absolutePath), paths)
          true
        }
      )
    }

    assertTrue(removeResult)
    assertTrue("Expected removeLocally reader to run inside SQLite writer transaction", removeReaderInTx)
    assertTrue("Expected deleteDataFiles callback to run after commit", deleteFilesCalled)
    assertFalse("Expected deleteDataFiles to run outside SQLite writer transaction", deleteFilesInTx)
    assertEquals(8L, transferStateDuringDelete)
  }

  @Test
  fun `eligibility marker write rolls back with tombstone when metadata cleanup fails`() {
    val messageId = message("Same transaction eligibility rollback")
    val data = file()
    val thumbnail = file()
    val transfer = file()
    val metadataId = SignalDatabase.attachmentMetadata.insert("eligibility-rollback-metadata-hash", ByteArray(32) { 23 })
    val id = attachment(messageId, data = data, thumbnail = thumbnail, transfer = transfer, metadataId = metadataId)
    val loaded = attachments.getAttachment(id)!!
    val beforeRow = row(AttachmentTable.TABLE_NAME, id.id)!!
    val beforeMessage = row(MessageTable.TABLE_NAME, messageId)!!
    val markerTable = "_test_eligibility_tx_marker"
    val triggerName = "test_abort_eligibility_tx_metadata_delete"
    var readerCalled = false
    var readerInTx = false
    var deleteCalled = false

    db.execSQL("CREATE TABLE IF NOT EXISTS $markerTable (marker INTEGER NOT NULL)")
    try {
      db.execSQL(
        """
        CREATE TEMP TRIGGER $triggerName
        BEFORE DELETE ON ${AttachmentMetadataTable.TABLE_NAME}
        WHEN (SELECT ${AttachmentTable.TRANSFER_STATE} FROM ${AttachmentTable.TABLE_NAME} WHERE ${AttachmentTable.ID} = ${id.id}) = 8
        BEGIN
          SELECT RAISE(ABORT, 'injected metadata cleanup failure');
        END
        """.trimIndent()
      )
      try {
        val thrown = assertThrows(SQLiteException::class.java) {
          runBlocking(Dispatchers.IO) {
            CollieAttachmentRemoval.removeLocally(
              table = attachments,
              id = id,
              readAttachmentWithDataFile = { txDb, attachmentId ->
                assertEquals(id, attachmentId)
                readerCalled = true
                readerInTx = txDb.inTransaction()
                assertTrue("Expected eligibility reader to run inside SQLite writer transaction", readerInTx)
                txDb.execSQL("INSERT INTO $markerTable (marker) VALUES (1)")
                loaded to data.absolutePath
              },
              deleteDataFiles = { _, _ ->
                deleteCalled = true
                true
              }
            )
          }
        }
        assertTrue("Unexpected SQLite failure: ${thrown.message}", thrown.message?.contains("injected metadata cleanup failure") == true)
      } finally {
        db.execSQL("DROP TRIGGER IF EXISTS $triggerName")
      }

      val markerCount = db.query("SELECT COUNT(*) FROM $markerTable").use { cursor ->
        assertTrue(cursor.moveToFirst())
        cursor.getLong(0)
      }
      assertTrue("Expected eligibility reader to be invoked", readerCalled)
      assertTrue("Expected eligibility reader to observe active SQLite writer transaction", readerInTx)
      assertEquals(
        "Expected marker written during eligibility check to roll back with metadata cleanup failure",
        0L,
        markerCount
      )
      assertFalse("Expected deleteDataFiles not to run after transaction rollback", deleteCalled)
      assertEquals(beforeRow, row(AttachmentTable.TABLE_NAME, id.id))
      assertEquals(beforeMessage, row(MessageTable.TABLE_NAME, messageId))
      assertTrue(db.exists(AttachmentMetadataTable.TABLE_NAME).where("${AttachmentMetadataTable.ID} = ?", metadataId).run())
      assertTrue(data.exists())
      assertTrue(thumbnail.exists())
      assertTrue(transfer.exists())
    } finally {
      db.execSQL("DROP TABLE IF EXISTS $markerTable")
    }
  }

  private fun message(body: String = "Message text", type: Long = MessageTypes.BASE_INBOX_TYPE): Long = MessageRowTestHelper.insert(
    db = db,
    from = sender,
    threadId = threadId,
    body = body,
    expiresInMillis = 60_000,
    type = type
  )

  private fun attachment(
    messageId: Long,
    contentType: String = "application/pdf",
    data: File? = file(),
    thumbnail: File? = null,
    transfer: File? = null,
    metadataId: Long? = null
  ): AttachmentId = AttachmentId(db.insert(AttachmentTable.TABLE_NAME, null, ContentValues().apply {
    put(AttachmentTable.MESSAGE_ID, messageId)
    put(AttachmentTable.CONTENT_TYPE, contentType)
    put(AttachmentTable.TRANSFER_STATE, AttachmentTable.TRANSFER_PROGRESS_DONE)
    put(AttachmentTable.DATA_SIZE, 128L)
    put(AttachmentTable.DATA_FILE, data?.absolutePath)
    put(AttachmentTable.DATA_RANDOM, ByteArray(32) { 5 })
    put(AttachmentTable.THUMBNAIL_FILE, thumbnail?.absolutePath)
    put(AttachmentTable.THUMBNAIL_RANDOM, ByteArray(32) { 6 })
    put(AttachmentTable.TRANSFER_FILE, transfer?.absolutePath)
    put(AttachmentTable.FILE_NAME, "document.pdf")
    put(AttachmentTable.CAPTION, "Attachment caption")
    put(AttachmentTable.ATTACHMENT_UUID, UUID.randomUUID().toString())
    put(AttachmentTable.REMOTE_LOCATION, "remote-object")
    put(AttachmentTable.REMOTE_KEY, Base64.encodeWithPadding(ByteArray(64) { 7 }))
    put(AttachmentTable.REMOTE_DIGEST, ByteArray(32) { 8 })
    put(AttachmentTable.REMOTE_INCREMENTAL_DIGEST, ByteArray(32) { 9 })
    put(AttachmentTable.DATA_HASH_START, "hash")
    put(AttachmentTable.DATA_HASH_END, "hash")
    put(AttachmentTable.ARCHIVE_CDN, 3)
    put(AttachmentTable.ARCHIVE_TRANSFER_STATE, AttachmentTable.ArchiveTransferState.FINISHED.value)
    put(AttachmentTable.ARCHIVE_THUMBNAIL_TRANSFER_STATE, AttachmentTable.ArchiveTransferState.FINISHED.value)
    put(AttachmentTable.THUMBNAIL_RESTORE_STATE, AttachmentTable.ThumbnailRestoreState.FINISHED.value)
    if (metadataId != null) put(AttachmentTable.METADATA_ID, metadataId)
  }))

  private fun remove(id: AttachmentId): Boolean = runBlocking(Dispatchers.IO) { attachments.removeAttachmentLocally(id) }

  private fun keyPreparationTarget(data: File): AttachmentId = attachment(message(), data = data).also { id ->
    db.update(AttachmentTable.TABLE_NAME)
      .values(
        AttachmentTable.REMOTE_KEY to null,
        AttachmentTable.REMOTE_LOCATION to null,
        AttachmentTable.REMOTE_DIGEST to null,
        AttachmentTable.ARCHIVE_CDN to null,
        AttachmentTable.ARCHIVE_TRANSFER_STATE to AttachmentTable.ArchiveTransferState.NONE.value,
        AttachmentTable.ARCHIVE_THUMBNAIL_TRANSFER_STATE to AttachmentTable.ArchiveTransferState.NONE.value,
        AttachmentTable.THUMBNAIL_RANDOM to null,
        AttachmentTable.THUMBNAIL_RESTORE_STATE to AttachmentTable.ThumbnailRestoreState.NONE.value
      )
      .where("${AttachmentTable.ID} = ?", id.id)
      .run()
  }

  private fun removeAfterDuplicateSelection(message: String, source: AttachmentId, action: () -> Unit) {
    // The same pre-write diagnostic hook used by the key-preparation tests makes this race deterministic.
    var removed = false
    mockkStatic(Log::class)
    try {
      every { Log.w(any<String>(), match<String> { it.contains(message) }) } answers {
        if (!removed) {
          removed = true
          assertTrue(remove(source))
        }
        Unit
      }
      action()
      assertTrue("Expected to remove the source between selection and publication", removed)
    } finally {
      unmockkStatic(Log::class)
    }
  }

  private fun file(): File = files.newFile().apply { writeBytes(ByteArray(128) { 1 }) }

  private fun partFiles(): Set<String> = ApplicationProvider.getApplicationContext<Context>().getDir("parts", Context.MODE_PRIVATE)
    .listFiles().orEmpty().map { it.absolutePath }.toSet()

  private fun row(table: String, id: Long): Map<String, Any?>? = db.select().from(table).where("_id = ?", id).run().use { cursor ->
    if (!cursor.moveToFirst()) return@use null
    cursor.columnNames.mapIndexed { index, name ->
      name to when (cursor.getType(index)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
        Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(index).toList()
        else -> cursor.getString(index)
      }
    }.toMap()
  }
}
