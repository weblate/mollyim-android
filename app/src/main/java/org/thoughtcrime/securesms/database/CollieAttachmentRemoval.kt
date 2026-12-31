/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database

import androidx.annotation.WorkerThread
import androidx.sqlite.db.SupportSQLiteDatabase
import org.signal.core.database.exists
import org.signal.core.database.select
import org.signal.core.database.update
import org.signal.core.database.withinTransaction
import org.signal.core.models.database.AttachmentId
import org.signal.core.util.logging.Log
import org.signal.core.util.readToSingleObject
import org.signal.core.util.requireLong
import org.signal.core.util.requireLongOrNull
import org.signal.core.util.requireString
import org.thoughtcrime.securesms.attachments.Cdn
import org.thoughtcrime.securesms.attachments.DatabaseAttachment
import org.thoughtcrime.securesms.database.AttachmentTable.ArchiveTransferState
import org.thoughtcrime.securesms.database.AttachmentTable.ThumbnailRestoreState
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobs.AttachmentBackfill
import org.thoughtcrime.securesms.jobs.AttachmentDownloadJob
import org.thoughtcrime.securesms.jobs.RestoreAttachmentJob
import org.thoughtcrime.securesms.jobs.RestoreAttachmentThumbnailJob
import org.thoughtcrime.securesms.util.MediaUtil
import java.io.File
import java.io.IOException

internal object CollieAttachmentRemoval {

  /**
   * Whether this exact attachment may be removed locally. The mutation rechecks this under its
   * writer transaction; a selection made before an edit or send cannot authorize newer state.
   */
  @WorkerThread
  fun isLocallyRemovable(
    table: AttachmentTable,
    id: AttachmentId,
    readAttachmentWithDataFile: (SupportSQLiteDatabase, AttachmentId) -> Pair<DatabaseAttachment, String?>?
  ): Boolean = table.readableDatabase.withinTransaction { db ->
    locallyRemovableAttachment(db, id, readAttachmentWithDataFile) != null
  }

  /**
   * Removes this attachment's bytes and retrieval credentials, preserving the parent message and
   * a terminal attachment row. Other messages and edit revisions that use the same file remain
   * untouched. Does not enqueue any linked-device or remote-message deletion.
   *
   * @return true only when this call changed an eligible attachment; repeated/stale requests are no-ops.
   */
  @WorkerThread
  fun removeLocally(
    table: AttachmentTable,
    id: AttachmentId,
    readAttachmentWithDataFile: (SupportSQLiteDatabase, AttachmentId) -> Pair<DatabaseAttachment, String?>?,
    deleteDataFiles: (Set<String>, Set<String>) -> Boolean
  ): Boolean {
    if (!CollieFlags.attachmentRemoval) return false

    val paths = mutableSetOf<String>()
    val contentTypes = mutableSetOf<String>()
    var messageId = -1L
    var threadId = -1L

    val removed = table.writableDatabase.withinTransaction { db ->
      val attachment = locallyRemovableAttachment(db, id, readAttachmentWithDataFile) ?: return@withinTransaction false
      messageId = attachment.mmsId
      threadId = SignalDatabase.messages.getThreadIdForMessage(messageId)
      attachment.contentType?.let { contentTypes += it }

      val metadataId = db.select(
        AttachmentTable.DATA_FILE,
        AttachmentTable.THUMBNAIL_FILE,
        AttachmentTable.TRANSFER_FILE,
        AttachmentTable.METADATA_ID
      )
        .from(AttachmentTable.TABLE_NAME)
        .where("${AttachmentTable.ID} = ?", id.id)
        .run()
        .readToSingleObject { cursor ->
          listOf(
            AttachmentTable.DATA_FILE,
            AttachmentTable.THUMBNAIL_FILE,
            AttachmentTable.TRANSFER_FILE
          ).mapNotNullTo(paths) { cursor.requireString(it) }
          cursor.requireLongOrNull(AttachmentTable.METADATA_ID)
        }

      // Keep the end hash and remote digest for linked deletion requests that lack this row's UUID.
      db.update(AttachmentTable.TABLE_NAME)
        .values(
          AttachmentTable.TRANSFER_STATE to AttachmentTable.TRANSFER_REMOVED_LOCALLY,
          AttachmentTable.DATA_FILE to null,
          AttachmentTable.DATA_RANDOM to null,
          AttachmentTable.DATA_HASH_START to null,
          AttachmentTable.DATA_SIZE to 0,
          AttachmentTable.THUMBNAIL_FILE to null,
          AttachmentTable.THUMBNAIL_RANDOM to null,
          AttachmentTable.TRANSFER_FILE to null,
          AttachmentTable.REMOTE_KEY to null,
          AttachmentTable.REMOTE_LOCATION to null,
          AttachmentTable.REMOTE_INCREMENTAL_DIGEST to null,
          AttachmentTable.REMOTE_INCREMENTAL_DIGEST_CHUNK_SIZE to 0,
          AttachmentTable.CDN_NUMBER to Cdn.CDN_0.serialize(),
          AttachmentTable.ARCHIVE_CDN to null,
          AttachmentTable.ARCHIVE_TRANSFER_STATE to ArchiveTransferState.PERMANENT_FAILURE.value,
          AttachmentTable.ARCHIVE_THUMBNAIL_TRANSFER_STATE to ArchiveTransferState.PERMANENT_FAILURE.value,
          AttachmentTable.THUMBNAIL_RESTORE_STATE to ThumbnailRestoreState.PERMANENT_FAILURE.value,
          AttachmentTable.UPLOAD_TIMESTAMP to 0,
          AttachmentTable.OFFLOAD_RESTORED_AT to 0,
          AttachmentTable.FAST_PREFLIGHT_ID to null,
          AttachmentTable.BLUR_HASH to null,
          AttachmentTable.TRANSFORM_PROPERTIES to null,
          AttachmentTable.METADATA_ID to null
        )
        .where("${AttachmentTable.ID} = ?", id.id)
        .run()

      SignalDatabase.attachmentMetadata.cleanupById(listOfNotNull(metadataId))

      // Test all path columns: a thumbnail or an edited/forwarded copy can share a file.
      paths.removeAll { path ->
        db.exists(AttachmentTable.TABLE_NAME)
          .where(
            "${AttachmentTable.DATA_FILE} = ? OR ${AttachmentTable.THUMBNAIL_FILE} = ? OR ${AttachmentTable.TRANSFER_FILE} = ?",
            path,
            path,
            path
          )
          .run()
      }
      true
    }

    if (!removed) return false

    // Cancellation is best-effort. The terminal-state checks at every publication point in
    // AttachmentTable are what prevent a download/restore already in flight from bringing this row back.
    try {
      val jobManager = AppDependencies.jobManager
      jobManager.cancelAllInQueue(AttachmentDownloadJob.constructQueueString(id))
      jobManager.find { RestoreAttachmentJob.jobSpecMatchesAttachmentId(it, id) || RestoreAttachmentThumbnailJob.jobSpecMatchesAttachmentId(it, id) }
        .forEach { jobManager.cancel(it.id) }
    } catch (e: Exception) {
      Log.w(AttachmentTable.TAG, "Could not cancel all jobs for locally removed attachment $id. Terminal publication guards remain active.", e)
    }
    try {
      AttachmentBackfill.onAttachmentTerminal(id, messageId)
    } catch (e: Exception) {
      Log.w(AttachmentTable.TAG, "Could not clear backfill presentation state for locally removed attachment $id.", e)
    }

    val unlinked = deleteDataFiles(paths, contentTypes)
    SignalDatabase.threads.update(threadId, unarchive = false, allowDeletion = false, syncThreadDelete = false)
    AppDependencies.databaseObserver.notifyMessageUpdateObservers(MessageId(messageId))
    AppDependencies.databaseObserver.notifyAttachmentDeletedObservers()
    AppDependencies.databaseObserver.notifyAttachmentUpdatedObservers()
    AppDependencies.databaseObserver.notifyConversationListeners(threadId)
    AppDependencies.databaseObserver.notifyConversationListListeners()
    if (!unlinked) throw IOException("Unable to unlink all local files for attachment $id")
    return true
  }

  private fun locallyRemovableAttachment(
    db: SupportSQLiteDatabase,
    id: AttachmentId,
    readAttachmentWithDataFile: (SupportSQLiteDatabase, AttachmentId) -> Pair<DatabaseAttachment, String?>?
  ): DatabaseAttachment? {
    val (attachment, path) = readAttachmentWithDataFile(db, id) ?: return null
    if (path == null || !File(path).isFile) return null
    val contentType = attachment.contentType ?: return null
    if (attachment.transferState != AttachmentTable.TRANSFER_PROGRESS_DONE || attachment.quote || attachment.isSticker) return null
    if (MediaUtil.isLongTextType(contentType) || contentType == MediaUtil.VIEW_ONCE) return null
    if (!MediaUtil.isImageType(contentType) && !MediaUtil.isVideoType(contentType) && !MediaUtil.isAudioType(contentType) && !MediaUtil.isDocumentType(contentType)) return null

    val eligible = db.select(MessageTable.TYPE)
      .from(MessageTable.TABLE_NAME)
      .where(
        "${MessageTable.ID} = ? AND ${MessageTable.VIEW_ONCE} = 0 AND ${MessageTable.STORY_TYPE} = 0 AND " +
          "${MessageTable.PARENT_STORY_ID} <= 0 AND ${MessageTable.SCHEDULED_DATE} = -1 AND ${MessageTable.LATEST_REVISION_ID} IS NULL AND " +
          "${MessageTable.DELETED_BY} IS NULL AND ${MessageTable.LINK_PREVIEWS} IS NULL AND ${MessageTable.SHARED_CONTACTS} IS NULL",
        attachment.mmsId
      )
      .run()
      .readToSingleObject { cursor ->
        val type = cursor.requireLong(MessageTable.TYPE)
        MessageTypes.isInboxType(type) || MessageTypes.isSentType(type)
      } ?: false
    return attachment.takeIf { eligible }
  }
}
