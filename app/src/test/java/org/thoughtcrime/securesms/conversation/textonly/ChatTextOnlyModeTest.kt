/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.textonly

import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.util.MediaUtil
import org.thoughtcrime.securesms.util.MessageUtil

class ChatTextOnlyModeTest {

  private val chatId = RecipientId.from(42L)
  private val otherChatId = RecipientId.from(99L)

  @Before
  fun setUp() {
    mockkObject(CollieFlags, SignalStore)
    every { CollieFlags.textOnlyMode } returns true
    every { SignalStore.settings.isChatTextOnlyModeEnabled(42L) } returns true
    every { SignalStore.settings.isChatTextOnlyModeEnabled(99L) } returns false
    every { SignalStore.settings.setChatTextOnlyModeEnabled(any(), any()) } returns Unit
  }

  @After
  fun tearDown() {
    clearMocks(CollieFlags, SignalStore)
    unmockkObject(CollieFlags, SignalStore)
  }

  @Test
  fun `disabled globally when TrailBlazer Beta flag is off`() {
    every { CollieFlags.textOnlyMode } returns false

    assertFalse(ChatTextOnlyMode.isAvailable())
    assertFalse(ChatTextOnlyMode.isEnabled(chatId))
    assertFalse(ChatTextOnlyMode.shouldBlockAutoDownload(chatId, "image/jpeg", 1024L))
    assertFalse(ChatTextOnlyMode.shouldSuppressNotificationThumbnail(chatId))
  }

  @Test
  fun `enabled state is scoped per chat recipient`() {
    assertTrue(ChatTextOnlyMode.isEnabled(chatId))
    assertFalse(ChatTextOnlyMode.isEnabled(otherChatId))
    assertFalse(ChatTextOnlyMode.isEnabled(RecipientId.UNKNOWN))
    assertFalse(ChatTextOnlyMode.isEnabled(null))
  }

  @Test
  fun `blocks all non-long-text attachments including small stickers and voice notes`() {
    assertTrue(ChatTextOnlyMode.shouldBlockAutoDownload(chatId, "image/webp", 5_000L))
    assertTrue(ChatTextOnlyMode.shouldBlockAutoDownload(chatId, "audio/aac", 5_000L))
    assertTrue(ChatTextOnlyMode.shouldBlockAutoDownload(chatId, "image/jpeg", 100_000L))
    assertTrue(ChatTextOnlyMode.shouldBlockAutoDownload(chatId, "video/mp4", 500_000L))
    assertTrue(ChatTextOnlyMode.shouldBlockAutoDownload(chatId, "application/pdf", 10_000L))
    assertTrue(ChatTextOnlyMode.shouldBlockAutoDownload(chatId, null, 1_000L))
  }

  @Test
  fun `allows long text attachments within body cap`() {
    assertFalse(
      ChatTextOnlyMode.shouldBlockAutoDownload(
        chatId,
        MediaUtil.LONG_TEXT,
        MessageUtil.MAX_TOTAL_BODY_SIZE_BYTES.toLong()
      )
    )
    assertTrue(
      ChatTextOnlyMode.shouldBlockAutoDownload(
        chatId,
        MediaUtil.LONG_TEXT,
        MessageUtil.MAX_TOTAL_BODY_SIZE_BYTES.toLong() + 1L
      )
    )
  }

  @Test
  fun `does not block downloads or notification thumbnails for normal chats`() {
    assertFalse(ChatTextOnlyMode.shouldBlockAutoDownload(otherChatId, "image/jpeg", 10_000L))
    assertFalse(ChatTextOnlyMode.shouldSuppressNotificationThumbnail(otherChatId))
    assertTrue(ChatTextOnlyMode.shouldSuppressNotificationThumbnail(chatId))
    assertTrue(ChatTextOnlyMode.shouldAllowConsecutiveVoiceNotePlayback(otherChatId))
    assertFalse(ChatTextOnlyMode.shouldAllowConsecutiveVoiceNotePlayback(chatId))
  }

  @Test
  fun `setEnabled writes store and bumps change flow`() {
    val before = ChatTextOnlyMode.changes.value
    ChatTextOnlyMode.setEnabled(42L, false)

    verify { SignalStore.settings.setChatTextOnlyModeEnabled(42L, false) }
    assertTrue(ChatTextOnlyMode.changes.value > before)
  }
}
