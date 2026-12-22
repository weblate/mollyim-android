/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.model.StoryType
import org.thoughtcrime.securesms.database.model.databaseprotos.BodyRangeList
import org.thoughtcrime.securesms.mms.DocumentSlide
import org.thoughtcrime.securesms.mms.ImageSlide
import org.thoughtcrime.securesms.mms.Slide
import org.thoughtcrime.securesms.mms.SlideDeck
import org.thoughtcrime.securesms.mms.VideoSlide

class InlineTranslationMessageTest {
  @Test
  fun ordinaryIncomingTextKeepsTheOriginalBodyAndLocalRevision() {
    val record = incoming()
    assertEquals(InlineTranslationMessage(17L, 3L, 8L, "Hola. <b>¿Cómo estás?</b>"), InlineTranslationMessage.from(record))
  }

  @Test
  fun disappearingViewOnceAndDeletedRecordsAreIneligible() {
    assertNull(InlineTranslationMessage.from(incoming().also { every { it.expiresIn } returns 1000L }))
    assertNull(InlineTranslationMessage.from(incoming().also { every { it.expireStarted } returns 1000L }))
    assertNull(InlineTranslationMessage.from(incoming().also { every { it.isViewOnce } returns true }))
    assertNull(InlineTranslationMessage.from(incoming().also { every { it.isRemoteDelete } returns true }))
  }

  @Test
  fun outgoingObsoleteSpecialAndAmbiguousContentIsIneligible() {
    assertNull(InlineTranslationMessage.from(incoming().also { every { it.isOutgoing } returns true }))
    assertNull(InlineTranslationMessage.from(incoming().also { every { it.isLatestRevision } returns false }))
    assertNull(InlineTranslationMessage.from(incoming().also { every { it.isUpdate } returns true }))
    assertNull(InlineTranslationMessage.from(incoming().also { every { it.body } returns "\uFFFC" }))
    assertNull(InlineTranslationMessage.from(incoming().also { every { it.body } returns "a".repeat(8193) }))
  }

  @Test
  fun repliesLinkPreviewsCaptionsAndPlainStylesAreEligible() {
    fun styled(range: BodyRangeList.BodyRange) = incoming().also { every { it.messageRanges } returns BodyRangeList(listOf(range)) }
    fun slides(vararg items: Slide) = incoming().also { record ->
      every { record.slideDeck } returns SlideDeck().apply { items.forEach(::addSlide) }
    }
    assertNotNull(InlineTranslationMessage.from(incoming().also { every { it.quote } returns mockk() }))
    assertNotNull(InlineTranslationMessage.from(incoming().also { every { it.linkPreviews } returns listOf(mockk()) }))
    assertNotNull(InlineTranslationMessage.from(slides(mockk<ImageSlide>(), mockk<VideoSlide>())))
    assertNull(InlineTranslationMessage.from(slides(mockk<DocumentSlide>())))
    assertNotNull(InlineTranslationMessage.from(styled(BodyRangeList.BodyRange(length = 4, style = BodyRangeList.BodyRange.Style.BOLD))))
    assertNull(InlineTranslationMessage.from(styled(BodyRangeList.BodyRange(length = 4, style = BodyRangeList.BodyRange.Style.SPOILER))))
    assertNull(InlineTranslationMessage.from(styled(BodyRangeList.BodyRange(length = 1, mentionUuid = "someone"))))
  }

  private fun incoming(): MmsMessageRecord = mockk(relaxed = true) {
    every { isPush } returns true
    every { isSecure } returns true
    every { isLatestRevision } returns true
    every { slideDeck } returns SlideDeck()
    every { quote } returns null
    every { sharedContacts } returns emptyList()
    every { linkPreviews } returns emptyList()
    every { messageRanges } returns null
    every { parentStoryId } returns null
    every { storyType } returns StoryType.NONE
    every { giftBadge } returns null
    every { payment } returns null
    every { call } returns null
    every { poll } returns null
    every { body } returns "Hola. <b>¿Cómo estás?</b>"
    every { id } returns 17L
    every { threadId } returns 3L
    every { dateSent } returns 8L
  }
}
