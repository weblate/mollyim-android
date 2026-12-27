/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.database.MessageTypes
import org.thoughtcrime.securesms.database.model.StoryType

class LocalDisappearingMessagesTest {

  @Test
  fun localDurationMillisForNewMessage_shortensSharedOrAppliesWhenSharedOff() {
    assertEquals(300_000L, LocalDisappearingMessages.localDurationMillisForNewMessage(sharedExpiresInMillis = 0L, localCapSeconds = 300, enabled = true))
    assertEquals(86_400_000L, LocalDisappearingMessages.localDurationMillisForNewMessage(sharedExpiresInMillis = 7 * 86_400_000L, localCapSeconds = 86_400, enabled = true))
    assertEquals(0L, LocalDisappearingMessages.localDurationMillisForNewMessage(sharedExpiresInMillis = 300_000L, localCapSeconds = 86_400, enabled = true))
    assertEquals(0L, LocalDisappearingMessages.localDurationMillisForNewMessage(sharedExpiresInMillis = 300_000L, localCapSeconds = 300, enabled = true))
    assertEquals(0L, LocalDisappearingMessages.localDurationMillisForNewMessage(sharedExpiresInMillis = 0L, localCapSeconds = 0, enabled = true))
    assertEquals(0L, LocalDisappearingMessages.localDurationMillisForNewMessage(sharedExpiresInMillis = 0L, localCapSeconds = 300, enabled = false))
  }

  @Test
  fun effectiveTimerSeconds_and_isLocalCapActive() {
    assertEquals(300, LocalDisappearingMessages.effectiveTimerSeconds(sharedSeconds = 0, localCapSeconds = 300, enabled = true))
    assertTrue(LocalDisappearingMessages.isLocalCapActive(sharedSeconds = 0, localCapSeconds = 300, enabled = true))

    assertEquals(300, LocalDisappearingMessages.effectiveTimerSeconds(sharedSeconds = 86_400, localCapSeconds = 300, enabled = true))
    assertTrue(LocalDisappearingMessages.isLocalCapActive(sharedSeconds = 86_400, localCapSeconds = 300, enabled = true))

    assertEquals(300, LocalDisappearingMessages.effectiveTimerSeconds(sharedSeconds = 300, localCapSeconds = 86_400, enabled = true))
    assertFalse(LocalDisappearingMessages.isLocalCapActive(sharedSeconds = 300, localCapSeconds = 86_400, enabled = true))

    assertEquals(86_400, LocalDisappearingMessages.effectiveTimerSeconds(sharedSeconds = 86_400, localCapSeconds = 300, enabled = false))
    assertFalse(LocalDisappearingMessages.isLocalCapActive(sharedSeconds = 86_400, localCapSeconds = 300, enabled = false))
  }

  @Test
  fun effectiveExpiresAtMillis_picksEarliestActiveDeadline() {
    assertEquals(
      1_300_000L,
      LocalDisappearingMessages.effectiveExpiresAtMillis(
        sharedExpiresInMillis = 86_400_000L,
        sharedExpireStartedMillis = 1_000_000L,
        localExpiresInMillis = 300_000L,
        localExpireStartedMillis = 1_000_000L,
        enabled = true
      )
    )
    assertEquals(
      1_300_000L,
      LocalDisappearingMessages.effectiveExpiresAtMillis(
        sharedExpiresInMillis = 0L,
        sharedExpireStartedMillis = 0L,
        localExpiresInMillis = 300_000L,
        localExpireStartedMillis = 1_000_000L,
        enabled = true
      )
    )
    assertEquals(
      0L,
      LocalDisappearingMessages.effectiveExpiresAtMillis(
        sharedExpiresInMillis = 0L,
        sharedExpireStartedMillis = 0L,
        localExpiresInMillis = 300_000L,
        localExpireStartedMillis = 0L,
        enabled = true
      )
    )
    assertEquals(
      87_400_000L,
      LocalDisappearingMessages.effectiveExpiresAtMillis(
        sharedExpiresInMillis = 86_400_000L,
        sharedExpireStartedMillis = 1_000_000L,
        localExpiresInMillis = 300_000L,
        localExpireStartedMillis = 1_000_000L,
        enabled = false
      )
    )
  }

  @Test
  fun isEligibleMessageType_excludesStoriesAndSystemUpdates() {
    assertTrue(LocalDisappearingMessages.isEligibleMessageType(MessageTypes.BASE_INBOX_TYPE or MessageTypes.SECURE_MESSAGE_BIT, StoryType.NONE))
    assertTrue(LocalDisappearingMessages.isEligibleMessageType(MessageTypes.BASE_SENT_TYPE or MessageTypes.SECURE_MESSAGE_BIT, StoryType.NONE))
    assertFalse(LocalDisappearingMessages.isEligibleMessageType(MessageTypes.BASE_INBOX_TYPE, StoryType.STORY_WITH_REPLIES))
    assertFalse(LocalDisappearingMessages.isEligibleMessageType(MessageTypes.BASE_INBOX_TYPE or MessageTypes.SECURE_MESSAGE_BIT, StoryType.NONE, hasParentStory = true))
    assertFalse(LocalDisappearingMessages.isEligibleMessageType(MessageTypes.BASE_INBOX_TYPE or MessageTypes.EXPIRATION_TIMER_UPDATE_BIT, StoryType.NONE))
    assertFalse(LocalDisappearingMessages.isEligibleMessageType(MessageTypes.BASE_INBOX_TYPE or MessageTypes.GROUP_UPDATE_BIT, StoryType.NONE))
    assertFalse(LocalDisappearingMessages.isEligibleMessageType(MessageTypes.BASE_INBOX_TYPE or MessageTypes.SPECIAL_TYPE_POLL_TERMINATE, StoryType.NONE))
    assertFalse(LocalDisappearingMessages.isEligibleMessageType(MessageTypes.BASE_INBOX_TYPE or MessageTypes.SPECIAL_TYPE_PINNED_MESSAGE, StoryType.NONE))
    assertFalse(LocalDisappearingMessages.isEligibleMessageType(MessageTypes.INCOMING_AUDIO_CALL_TYPE, StoryType.NONE))
  }
}
