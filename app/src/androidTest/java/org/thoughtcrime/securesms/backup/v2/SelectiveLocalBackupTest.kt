/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2

import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.archive.proto.ChatItem
import org.signal.archive.stream.EncryptedBackupReader
import org.signal.core.models.backup.MediaName
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.Base64.decodeBase64OrThrow
import org.signal.core.util.Result
import org.signal.core.util.Stopwatch
import org.signal.core.util.androidx.DocumentFileInfo
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.signal.storage.keyvalue.KeyValueDatabase
import org.thoughtcrime.securesms.attachments.DatabaseAttachment
import org.thoughtcrime.securesms.attachments.PointerAttachment
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupArchive
import org.thoughtcrime.securesms.backup.v2.local.ArchiveFileSystem
import org.thoughtcrime.securesms.backup.v2.local.BackupMediaSelection
import org.thoughtcrime.securesms.backup.v2.local.LocalArchiver
import org.thoughtcrime.securesms.backup.v2.local.SnapshotFileSystem
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.IncomingSticker
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobs.RestoreLocalAttachmentJob
import org.thoughtcrime.securesms.jobs.protos.RestoreLocalAttachmentJobData
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.stickers.StickerLocator
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.whispersystems.signalservice.api.messages.SignalServiceAttachmentPointer
import org.whispersystems.signalservice.api.messages.SignalServiceAttachmentRemoteId
import java.io.File
import java.nio.file.Files
import java.util.Optional
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SelectiveLocalBackupTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 1, networkEnabled = false)

  @Test
  fun mixedBackupRestoresTextCaptionsAndOnlySelectedBytes() = runBlocking {
    roundTrip(harness.context.cacheDir, keepArchive = false, includePhotos = true, export = ::exportLocal)
  }

  @Test
  fun allCategoriesUncheckedPreservesTextAndSentStickers() = runBlocking {
    roundTrip(harness.context.cacheDir, keepArchive = false, includePhotos = false, export = ::exportLocal)
  }

  @Test
  fun genericVoiceNoteFollowsAudioRatherThanOtherFiles() = runBlocking {
    val voiceAt = System.currentTimeMillis() - 2
    val fileAt = voiceAt + 1
    val voice = SelectiveBackupMedia("application/octet-stream", "voice.bin", byteArrayOf(41, 42, 43), voiceNote = true)
    val file = SelectiveBackupMedia("application/pdf", "file.pdf", byteArrayOf(44, 45, 46))
    val recipient = harness.others.single()
    val voiceId = seedSelectiveBackupMessage(recipient, voiceAt, null, listOf(voice))
    seedSelectiveBackupMessage(recipient, fileAt, "Document", listOf(file))
    val original = SignalDatabase.attachments.getAttachmentsForMessage(voiceId).single()
    assertEquals(voice.type, original.contentType)
    assertTrue(original.voiceNote)

    val directory = Files.createTempDirectory(harness.context.cacheDir.toPath(), "selective-voice").toFile()
    try {
      val categories = listOf(BackupMediaSelection.Category.AUDIO, BackupMediaSelection.Category.FILES)
      val archives = categories.associateWith { category ->
        val selection = BackupMediaSelection.fromMask(0).toggle(category)
        exportLocal(File(directory, category.name).apply { mkdir() }, selection)
      }
      val self = selfData()
      val key = SignalStore.backup.messageBackupKey
      for ((category, archive) in archives) {
        assertEquals(1, archive.files.size)
        val restore = LocalArchiver.import(archive.snapshot, self, key) { it() }
        assertTrue("V2 restore failed for $category: $restore", restore is Result.Success)
        val voiceMessage = SignalDatabase.messages.getMessagesBySentTimestamp(voiceAt).single()
        val fileMessage = SignalDatabase.messages.getMessagesBySentTimestamp(fileAt).single()
        val voiceAttachment = SignalDatabase.attachments.getAttachmentsForMessage(voiceMessage.id).single()
        val fileAttachment = SignalDatabase.attachments.getAttachmentsForMessage(fileMessage.id).single()
        assertTrue(voiceAttachment.voiceNote)
        assertEquals(voice.caption, voiceAttachment.caption)
        assertEquals(file.caption, fileAttachment.caption)
        assertEquals("Document", fileMessage.body)

        if (category == BackupMediaSelection.Category.AUDIO) {
          restoreBytes(voiceMessage.id, voiceAttachment, voice, archive.files)
          assertUnavailable(fileAttachment)
        } else {
          assertUnavailable(voiceAttachment)
          restoreBytes(fileMessage.id, fileAttachment, file, archive.files)
        }
      }
    } finally {
      directory.deleteRecursively()
    }
  }

  @Test
  fun selectionKeepsFullBackupExpiryAndViewOnceRules() = runBlocking {
    val now = System.currentTimeMillis()
    val duration = TimeUnit.DAYS.toMillis(2)
    val keptStart = now - TimeUnit.HOURS.toMillis(12)
    val cutoffStart = now - TimeUnit.HOURS.toMillis(36)
    val keptSent = keptStart - 1
    val cutoffSent = cutoffStart - 1
    val viewOnceSent = now - 1
    val recipient = harness.others.single()

    val kept = seedSelectiveBackupMessage(
      recipient, keptSent, "Deadline retained",
      listOf(SelectiveBackupMedia("image/jpeg", "kept.jpg", byteArrayOf(31, 32, 33))),
      expiresIn = duration
    )
    val cutoff = seedSelectiveBackupMessage(
      recipient, cutoffSent, "Deadline too close",
      listOf(SelectiveBackupMedia("video/mp4", "cutoff.mp4", byteArrayOf(34, 35, 36))),
      expiresIn = duration
    )
    seedSelectiveBackupMessage(
      recipient, viewOnceSent, null,
      listOf(SelectiveBackupMedia("image/jpeg", "view-once.jpg", byteArrayOf(37, 38, 39))),
      isViewOnce = true
    )
    SignalDatabase.messages.markExpireStarted(kept, keptStart)
    SignalDatabase.messages.markExpireStarted(cutoff, cutoffStart)

    // Ordinary full backups backfill these keys before export. Seed once so both
    // exports use the same media names and their payload sets are comparable.
    SignalDatabase.attachments.createRemoteKeyForAttachmentsThatNeedArchiveUpload()
    SignalDatabase.attachmentMetadata.insertNewKeysForExistingAttachments()

    val directory = Files.createTempDirectory(harness.context.cacheDir.toPath(), "selective-expiry").toFile()
    try {
      val full = exportLocal(File(directory, "full").apply { mkdir() }, BackupMediaSelection.ALL)
      val photos = BackupMediaSelection.fromMask(0).toggle(BackupMediaSelection.Category.PHOTOS)
      val selective = exportLocal(File(directory, "selective").apply { mkdir() }, photos)
      val timestamps = setOf(keptSent, cutoffSent, viewOnceSent)
      val fullItems = chatItems(full.snapshot, timestamps)
      val selectedItems = chatItems(selective.snapshot, timestamps)

      assertEquals(setOf(keptSent, viewOnceSent), fullItems.keys)
      assertEquals(fullItems, selectedItems)
      val keptItem = selectedItems.getValue(keptSent)
      assertEquals(keptStart, keptItem.expireStartDate)
      assertEquals(duration, keptItem.expiresInMs)
      checkNotNull(keptItem.standardMessage?.attachments?.singleOrNull()?.pointer?.locatorInfo?.plaintextHash)
      assertNull(checkNotNull(selectedItems.getValue(viewOnceSent).viewOnceMessage).attachment)
      assertTrue(full.files.keys.containsAll(selective.files.keys))

      val restore = LocalArchiver.import(selective.snapshot, selfData(), SignalStore.backup.messageBackupKey) { it() }
      assertTrue("V2 restore failed: $restore", restore is Result.Success)
      val restored = SignalDatabase.messages.getMessagesBySentTimestamp(keptSent).single()
      assertEquals(keptStart, restored.expireStarted)
      assertEquals(duration, restored.expiresIn)
      assertTrue(SignalDatabase.messages.getMessagesBySentTimestamp(cutoffSent).isEmpty())
      val viewOnce = SignalDatabase.messages.getMessagesBySentTimestamp(viewOnceSent).single()
      assertTrue(SignalDatabase.attachments.getAttachmentsForMessage(viewOnce.id).isEmpty())
    } finally {
      directory.deleteRecursively()
    }
  }

  @Test
  fun changesLeftInTheLogByABlockedCheckpointAreBackedUp() = runBlocking {
    val recipient = harness.others.single()
    val messages = SignalDatabase.rawDatabase
    val settings = KeyValueDatabase.getInstance(harness.application).writableDatabase
    val sentAt = System.currentTimeMillis() - 2
    seedSelectiveBackupMessage(recipient, sentAt, "Before the reader", emptyList())
    SignalStore.settings.isLinkPreviewsEnabled = true
    SignalStore.blockUntilAllWritesFinished()

    val directory = Files.createTempDirectory(harness.context.cacheDir.toPath(), "blocked-checkpoint").toFile()
    try {
      val archive = withOpenReaders(messages, settings) {
        seedSelectiveBackupMessage(recipient, sentAt + 1, "Only in the log", emptyList())
        SignalStore.settings.isLinkPreviewsEnabled = false
        SignalStore.blockUntilAllWritesFinished()
        assertCheckpointBlocked(messages)
        assertCheckpointBlocked(settings)
        exportLocal(directory, BackupMediaSelection.ALL)
      }

      // Change the live data again, so that only a real restore can bring back the backed-up state.
      seedSelectiveBackupMessage(recipient, sentAt + 2, "After the backup", emptyList())
      SignalStore.settings.isLinkPreviewsEnabled = true

      val restore = LocalArchiver.import(archive.snapshot, selfData(), SignalStore.backup.messageBackupKey) { it() }
      assertTrue("V2 restore failed: $restore", restore is Result.Success)
      assertEquals("Before the reader", SignalDatabase.messages.getMessagesBySentTimestamp(sentAt).single().body)
      assertEquals("Only in the log", SignalDatabase.messages.getMessagesBySentTimestamp(sentAt + 1).single().body)
      assertTrue(SignalDatabase.messages.getMessagesBySentTimestamp(sentAt + 2).isEmpty())
      assertFalse(SignalStore.settings.isLinkPreviewsEnabled)
    } finally {
      directory.deleteRecursively()
    }
  }

  /** Runs [block] while another thread holds a read transaction on each database, which stops checkpoints from finishing. */
  private fun <T> withOpenReaders(vararg databases: SQLiteDatabase, block: () -> T): T {
    val executor = Executors.newSingleThreadExecutor()
    val release = CountDownLatch(1)
    val ready = CountDownLatch(1)
    // An idle pool lends its only write connection to a reader, which would then block every write. Holding that connection
    // until the readers have started makes the pool open a separate one for them.
    val writing = databases.onEach { it.beginTransaction() }.toMutableList()
    val readers = executor.submit {
      val open = mutableListOf<SQLiteDatabase>()
      try {
        databases.forEach { database ->
          database.beginTransactionReadOnly()
          open += database
          database.query("SELECT COUNT(*) FROM sqlite_master").use { it.moveToFirst() }
        }
        ready.countDown()
        release.await()
      } finally {
        open.forEach { it.endTransaction() }
      }
    }
    try {
      assertTrue("The readers did not start", ready.await(30, TimeUnit.SECONDS))
      writing.forEach { it.endTransaction() }
      writing.clear()
      return block()
    } finally {
      writing.forEach { it.endTransaction() }
      release.countDown()
      executor.shutdown()
      readers.get(30, TimeUnit.SECONDS)
    }
  }

  private fun assertCheckpointBlocked(database: SQLiteDatabase) {
    database.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
      assertTrue(cursor.moveToFirst())
      val (busy, logged, moved) = List(3) { cursor.getInt(it) }
      assertEquals("The checkpoint was not blocked", 1, busy)
      assertTrue("No change was left in the log: $moved of $logged pages moved", moved < logged)
    }
  }

  private fun chatItems(snapshot: SnapshotFileSystem, timestamps: Set<Long>): Map<Long, ChatItem> {
    return EncryptedBackupReader.createForLocalOrLinking(
      SignalStore.backup.messageBackupKey,
      SignalStore.account.requireAci(),
      checkNotNull(snapshot.mainLength())
    ) { checkNotNull(snapshot.mainInputStream()) }.use { reader ->
      reader.asSequence().mapNotNull { it.chatItem }.filter { it.dateSent in timestamps }.associateBy { it.dateSent }
    }
  }

  private fun exportLocal(directory: File, selection: BackupMediaSelection): ExportedArchive {
    val archive = ArchiveFileSystem.fromFile(harness.context, directory)
    val snapshot = checkNotNull(archive.createSnapshot())
    val result = LocalArchiver.export(snapshot, archive.filesFileSystem, Stopwatch("selective-round-trip"), selection)
    assertTrue("V2 export failed: $result", result is Result.Success)

    // The local test uses RawDocumentFile instead of a SAF tree. RawDocumentFile
    // appends the MIME extension even when given the archive's exact file name.
    val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType("application/octet-stream")
    if (extension != null) {
      directory.walkTopDown().filter { it.isFile && it.extension == extension }.toList().forEach { file ->
        val target = File(file.parentFile, file.nameWithoutExtension)
        assertTrue("Unable to normalize fixture file ${file.name}", file.renameTo(target))
      }
    }
    checkNotNull(snapshot.mainLength()) { "The fixture has no canonical main member" }
    return ExportedArchive(snapshot, archive.filesFileSystem.allFiles())
  }

  @Test
  fun barkupStagingRestoresTheSameSelection() = runBlocking {
    val keepArchive = InstrumentationRegistry.getArguments().getString("retainSelectiveBarkupFixture") == "true"
    val parent = if (keepArchive) checkNotNull(harness.context.getExternalFilesDir(null)) else harness.context.cacheDir
    roundTrip(parent, keepArchive, includePhotos = true) { directory, selection ->
      val archive = BarkupArchive(directory)
      archive.prepare("selective-device-proof", "synthetic-enrollment", emptyMap(), selection) {}
      assertTrue(BarkupArchive(directory).hasPending("selective-device-proof"))
      val pending = File(directory, "pending")
      val snapshot = SnapshotFileSystem(harness.context, DocumentFile.fromFile(pending))
      val files = checkNotNull(File(pending, "media").listFiles()).associate { file ->
        file.name to DocumentFileInfo(DocumentFile.fromFile(file), file.name, file.length())
      }
      ExportedArchive(snapshot, files)
    }
  }

  private suspend fun roundTrip(
    parent: File,
    keepArchive: Boolean,
    includePhotos: Boolean,
    export: (File, BackupMediaSelection) -> ExportedArchive
  ) {
    val fixtures = listOf(
      SelectiveBackupMedia("image/jpeg", "photo.jpg", byteArrayOf(1, 2, 3)),
      SelectiveBackupMedia("video/mp4", "video.mp4", byteArrayOf(4, 5, 6)),
      SelectiveBackupMedia("audio/ogg", "audio.ogg", byteArrayOf(7, 8, 9)),
      SelectiveBackupMedia("application/pdf", "file.pdf", byteArrayOf(10, 11, 12))
    )
    val voice = SelectiveBackupMedia("audio/ogg", "voice.ogg", byteArrayOf(13, 14, 15), voiceNote = true)
    val sticker = StickerLocator("01".repeat(16), "02".repeat(32), 9, "🌟")
    val sentSticker = SelectiveBackupMedia("image/webp", "sticker.webp", byteArrayOf(16, 17, 18), sticker = sticker)
    SignalDatabase.stickers.insertSticker(
      IncomingSticker(sticker.packId, sticker.packKey, "Synthetic pack", "Example", sticker.stickerId, sticker.emoji, "image/webp", true, true),
      byteArrayOf(19, 20, 21).inputStream(),
      notify = false
    )
    checkNotNull(SignalDatabase.stickers.getSticker(sticker.packId, sticker.stickerId, isCover = true))
    val timestamp = System.currentTimeMillis() - 3
    val mixedMessageId = seedSelectiveBackupMessage(harness.others.single(), timestamp, "Mixed media message", fixtures)
    val voiceMessageId = seedSelectiveBackupMessage(harness.others.single(), timestamp + 1, null, listOf(voice))
    val stickerMessageId = seedSelectiveBackupMessage(harness.others.single(), timestamp + 2, null, listOf(sentSticker))

    val directory = Files.createTempDirectory(parent.toPath(), "selective-backup").toFile()
    var restoredSuccessfully = false
    try {
      val emptySelection = BackupMediaSelection.fromMask(0)
      val selection = if (includePhotos) emptySelection.toggle(BackupMediaSelection.Category.PHOTOS) else emptySelection
      val (snapshot, files) = export(directory, selection)
      assertEquals(if (includePhotos) 2 else 1, files.size)

      assertLiveAttachments(mixedMessageId, fixtures)
      assertLiveAttachments(voiceMessageId, listOf(voice))
      assertLiveAttachments(stickerMessageId, listOf(sentSticker))

      val key = SignalStore.backup.messageBackupKey
      val restore = LocalArchiver.import(snapshot, selfData(), key) { it() }
      assertTrue("V2 restore failed: $restore", restore is Result.Success)
      val message = SignalDatabase.messages.getMessagesBySentTimestamp(timestamp).single()
      assertEquals("Mixed media message", message.body)
      val restored = SignalDatabase.attachments.getAttachmentsForMessage(message.id)
      assertEquals(fixtures.size, restored.size)
      fixtures.forEach { fixture ->
        val attachment = restored.single { it.fileName == fixture.name }
        assertEquals(fixture.caption, attachment.caption)
        if (includePhotos && fixture.type == "image/jpeg") {
          restoreBytes(message.id, attachment, fixture, files)
        } else {
          assertUnavailable(attachment)
        }
      }
      val restoredVoice = SignalDatabase.messages.getMessagesBySentTimestamp(timestamp + 1).single()
      val voiceAttachment = SignalDatabase.attachments.getAttachmentsForMessage(restoredVoice.id).single()
      assertTrue(voiceAttachment.voiceNote)
      assertEquals(voice.caption, voiceAttachment.caption)
      assertUnavailable(voiceAttachment)

      val restoredSticker = SignalDatabase.messages.getMessagesBySentTimestamp(timestamp + 2).single()
      val stickerAttachment = SignalDatabase.attachments.getAttachmentsForMessage(restoredSticker.id).single()
      assertEquals(sticker.packId, stickerAttachment.stickerLocator?.packId)
      assertEquals(sticker.stickerId, stickerAttachment.stickerLocator?.stickerId)
      restoreBytes(restoredSticker.id, stickerAttachment, sentSticker, files)

      val restoredPack = checkNotNull(SignalDatabase.stickers.getStickerPack(sticker.packId))
      assertTrue(restoredPack.isInstalled)
      assertEquals(sticker.packKey, restoredPack.packKey)
      assertNull(SignalDatabase.stickers.getSticker(sticker.packId, sticker.stickerId, isCover = true))
      restoredSuccessfully = true
    } finally {
      if (!keepArchive || !restoredSuccessfully) directory.deleteRecursively()
    }
  }

  private fun selfData(): BackupRepository.SelfData = BackupRepository.SelfData(
    SignalStore.account.requireAci(),
    SignalStore.account.requirePni(),
    SignalStore.account.e164,
    ProfileKey(checkNotNull(harness.self.profileKey))
  )

  private fun assertLiveAttachments(messageId: Long, fixtures: List<SelectiveBackupMedia>) {
    val attachments = SignalDatabase.attachments.getAttachmentsForMessage(messageId)
    assertEquals(fixtures.size, attachments.size)
    fixtures.forEach { fixture ->
      val attachment = attachments.single { it.fileName == fixture.name }
      assertFalse(attachment.isLocallyRemoved)
      SignalDatabase.attachments.getAttachmentStream(attachment.attachmentId, 0).use {
        assertArrayEquals(fixture.bytes, it.readBytes())
      }
    }
  }

  private fun assertUnavailable(attachment: DatabaseAttachment) {
    assertEquals(AttachmentTable.TRANSFER_PROGRESS_PERMANENT_FAILURE, attachment.transferState)
    assertFalse(attachment.hasData)
    assertNull(attachment.remoteKey)
  }

  private fun restoreBytes(messageId: Long, attachment: DatabaseAttachment, fixture: SelectiveBackupMedia, files: Map<String, DocumentFileInfo>) {
    val withMetadata = checkNotNull(SignalDatabase.attachments.getAttachmentWithMetadata(attachment.attachmentId))
    val localKey = checkNotNull(withMetadata.metadata?.localBackupKey)
    val hash = checkNotNull(withMetadata.dataHash).decodeBase64OrThrow()
    val file = files.getValue(MediaName.forLocalBackupFilename(hash, localKey.key).name)
    val state = RestoreLocalAttachmentJobData(
      attachmentId = attachment.attachmentId.id,
      messageId = messageId,
      fileUri = file.documentFile.uri.toString(),
      fileSize = file.size
    )
    val restore = RestoreLocalAttachmentJob.Factory().create(Job.Parameters.Builder().build(), state.encode())
    restore.setContext(harness.context)
    assertTrue(restore.run().isSuccess)
    SignalDatabase.attachments.getAttachmentStream(attachment.attachmentId, 0).use {
      assertArrayEquals(fixture.bytes, it.readBytes())
    }
  }

  private data class ExportedArchive(val snapshot: SnapshotFileSystem, val files: Map<String, DocumentFileInfo>)
}

internal fun seedSelectiveBackupMessage(
  recipient: RecipientId,
  timestamp: Long,
  body: String?,
  fixtures: List<SelectiveBackupMedia>,
  expiresIn: Long = 0,
  isViewOnce: Boolean = false
): Long {
  val pointers = fixtures.map { it.pointer() }
  val inserted = SignalDatabase.messages.insertMessageInbox(
    IncomingMessage(
      type = MessageType.NORMAL,
      from = recipient,
      sentTimeMillis = timestamp,
      serverTimeMillis = timestamp,
      receivedTimeMillis = timestamp,
      body = body,
      expiresIn = expiresIn,
      isViewOnce = isViewOnce,
      attachments = pointers
    )
  ).get()
  pointers.zip(fixtures).forEach { (pointer, fixture) ->
    val attachmentId = inserted.insertedAttachments!![pointer]!!
    SignalDatabase.attachments.setTransferState(inserted.messageId, attachmentId, AttachmentTable.TRANSFER_PROGRESS_STARTED)
    SignalDatabase.attachments.finalizeAttachmentAfterDownload(inserted.messageId, attachmentId, fixture.bytes.inputStream())
  }
  return inserted.messageId
}

internal data class SelectiveBackupMedia(
  val type: String,
  val name: String,
  val bytes: ByteArray,
  val voiceNote: Boolean = false,
  val sticker: StickerLocator? = null
) {
  val caption = "Caption for $name"

  fun pointer() = PointerAttachment.forPointer(
    Optional.of(
      SignalServiceAttachmentPointer(
        cdnNumber = 3,
        remoteId = SignalServiceAttachmentRemoteId.V4(name),
        contentType = type,
        key = ByteArray(64) { 1 },
        size = Optional.of(bytes.size),
        preview = Optional.empty(),
        width = 0,
        height = 0,
        digest = Optional.empty(),
        incrementalDigest = Optional.empty(),
        incrementalMacChunkSize = 0,
        fileName = Optional.of(name),
        voiceNote = voiceNote,
        isBorderless = false,
        isGif = false,
        caption = Optional.of(caption),
        blurHash = Optional.empty(),
        uploadTimestamp = 0,
        uuid = null
      )
    ),
    stickerLocator = sticker
  ).get()
}
