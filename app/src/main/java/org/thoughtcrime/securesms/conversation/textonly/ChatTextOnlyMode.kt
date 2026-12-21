/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.textonly

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.util.MediaUtil
import org.thoughtcrime.securesms.util.MessageUtil

/**
 * Device-local per-chat text-only / media-restriction policy.
 *
 * When enabled for a chat, Collie:
 * - Blocks all automatic incoming media downloads (including small stickers and voice notes),
 *   while still permitting Signal long-text attachments within [MessageUtil.MAX_TOTAL_BODY_SIZE_BYTES].
 * - Suppresses zero-click notification thumbnails and outgoing link-preview fetches.
 * - Requires explicit user confirmation before manually downloading or opening media in that chat.
 * - Hides outgoing attachment, camera, voice-note, and sticker/GIF composer controls.
 */
object ChatTextOnlyMode {

  private val changesFlow = MutableStateFlow(0L)

  @JvmStatic
  val changes: StateFlow<Long> = changesFlow

  @JvmStatic
  fun isAvailable(): Boolean = CollieFlags.textOnlyMode

  @JvmStatic
  fun isEnabled(recipientId: RecipientId?): Boolean {
    if (recipientId == null || recipientId.isUnknown) return false
    return isEnabled(recipientId.toLong())
  }

  @JvmStatic
  fun isEnabled(recipientId: Long): Boolean {
    if (!isAvailable() || recipientId <= 0L) return false
    return SignalStore.settings.isChatTextOnlyModeEnabled(recipientId)
  }

  @JvmStatic
  fun setEnabled(recipientId: Long, enabled: Boolean) {
    if (!isAvailable() || recipientId <= 0L) return
    SignalStore.settings.setChatTextOnlyModeEnabled(recipientId, enabled)
    changesFlow.update { it + 1L }
  }

  /**
   * Returns true if an automatic attachment download is permitted under text-only mode.
   * Only long-text attachments (which carry Signal message bodies > 2 KiB) are permitted.
   */
  @JvmStatic
  fun isAutoDownloadAllowedInTextOnlyMode(contentType: String?, size: Long): Boolean {
    return MediaUtil.isLongTextType(contentType) && size <= MessageUtil.MAX_TOTAL_BODY_SIZE_BYTES
  }

  /**
   * Returns true if a non-user-initiated download job (e.g. background or sync auto-fetch)
   * must be refused for [recipientId] and [contentType].
   */
  @JvmStatic
  fun shouldBlockAutoDownload(recipientId: RecipientId?, contentType: String?, size: Long): Boolean {
    if (!isEnabled(recipientId)) return false
    return !isAutoDownloadAllowedInTextOnlyMode(contentType, size)
  }

  /**
   * Returns true if notification thumbnails, large icons, and big-picture previews must be
   * suppressed for [recipientId].
   */
  @JvmStatic
  fun shouldSuppressNotificationThumbnail(recipientId: RecipientId?): Boolean {
    return isEnabled(recipientId)
  }

  /**
   * Returns false in text-only chats so confirming one voice note does not automatically
   * decode and play subsequent voice notes in the conversation.
   */
  @JvmStatic
  fun shouldAllowConsecutiveVoiceNotePlayback(recipientId: RecipientId?): Boolean {
    return !isEnabled(recipientId)
  }
}
