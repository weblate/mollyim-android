/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import org.signal.core.models.database.AttachmentId
import org.thoughtcrime.securesms.attachments.DatabaseAttachment
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.withAttachments
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import java.io.InputStream

/** Identity is rechecked against the database before use and before rendering. */
internal data class VoiceNoteSource(
  val messageId: Long,
  val threadId: Long,
  val revision: Long,
  val attachmentId: AttachmentId,
  val dataHash: String?,
  val size: Long,
  val mimeType: String
) {
  fun isCurrent(): Boolean = SignalDatabase.messages.getMessageRecordOrNull(messageId)?.withAttachments()?.let(::from) == this

  fun open(): InputStream {
    check(isCurrent()) { "Voice note is no longer eligible" }
    return SignalDatabase.attachments.getAttachmentStream(attachmentId, 0)
  }

  companion object {
    fun from(record: MessageRecord): VoiceNoteSource? {
      if (record !is MmsMessageRecord || !record.isPush || !record.isSecure || record.isUpdate ||
        record.isRemoteDelete || record.expiresIn != 0L || record.expireStarted != 0L || record.isViewOnce ||
        !record.isLatestRevision || record.isInMemoryMessageRecord || record.isMmsNotification || record.parentStoryId != null || record.storyType.isStory
      ) return null
      val attachment = record.slideDeck.audioSlide?.asAttachment() as? DatabaseAttachment ?: return null
      if (!attachment.voiceNote || !attachment.hasData || attachment.isLocallyRemoved || attachment.size <= 0 || attachment.size > 32L * 1024 * 1024) return null
      val mime = attachment.contentType?.lowercase() ?: return null
      if (mime !in setOf("audio/aac", "audio/mp4")) return null
      return VoiceNoteSource(record.id, record.threadId, record.dateSent, attachment.attachmentId, attachment.dataHash, attachment.size, mime)
    }
  }
}
