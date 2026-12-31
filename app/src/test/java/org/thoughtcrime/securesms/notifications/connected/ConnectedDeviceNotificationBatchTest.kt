/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.connected

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.notifications.connected.ConnectedDeviceNotificationBatch.Post
import org.thoughtcrime.securesms.notifications.connected.ConnectedDeviceNotificationBridge.ConfigurationSnapshot
import org.thoughtcrime.securesms.notifications.v2.MessageNotification
import org.thoughtcrime.securesms.notifications.v2.NotificationConversation
import org.thoughtcrime.securesms.notifications.v2.NotificationFactory
import org.thoughtcrime.securesms.notifications.v2.NotificationState
import org.thoughtcrime.securesms.notifications.v2.ReactionNotification
import org.thoughtcrime.securesms.util.BubbleUtil
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread

class ConnectedDeviceNotificationBatchTest {
  @Test
  fun staleUpdateReturnsBeforeRenderingAndRestoresThePreviousScope() {
    val stale = mockk<ConfigurationSnapshot> { every { isCurrent() } returns false }
    val state = mockk<NotificationState> { every { isEmpty } returns false }
    val batch = ConnectedDeviceNotificationBatch
    batch.withPost(Post<Unit>(replyToken = "outer")) {
      val result = NotificationFactory.notify(
        context = mockk(),
        state = state,
        visibleThread = null,
        targetThread = null,
        defaultBubbleState = BubbleUtil.BubbleState.HIDDEN,
        lastAudibleNotification = 0L,
        notificationConfigurationChanged = true,
        alertOverrides = emptySet(),
        previousState = NotificationState.EMPTY,
        lastThreadNotification = mutableMapOf(),
        configuration = stale
      )

      assertEquals(NotificationFactory.Result(emptySet(), false), result)
      assertTrue(batch.isCurrentBatchValid())
      assertEquals("outer", batch.currentReplyToken())
    }
  }

  @Test
  fun nestedUpdateRestoresTheOuterSnapshotAndActionsEvenAfterFailure() {
    val context = mockk<Context>()
    val outer = mockk<ConfigurationSnapshot> { every { isCurrent() } returns false }
    val inner = mockk<ConfigurationSnapshot> { every { isCurrent() } returns true }
    val batch = ConnectedDeviceNotificationBatch
    batch.withBatch(context, outer) {
      batch.withPost(Post<Unit>(markReadToken = "read", replyToken = "reply")) {
        assertFalse(batch.isCurrentBatchValid())
        val otherThread = FutureTask {
          batch.isCurrentBatchValid() && batch.currentMarkReadToken() == null && batch.currentReplyToken() == null
        }
        thread { otherThread.run() }
        assertTrue(otherThread.get())
        val interrupted = IllegalStateException()
        val failure = runCatching {
          batch.withBatch(context, inner) {
            assertTrue(batch.isCurrentBatchValid())
            assertNull(batch.currentMarkReadToken())
            assertNull(batch.currentReplyToken())
            throw interrupted
          }
        }.exceptionOrNull()
        assertSame(interrupted, failure)
        assertFalse(batch.isCurrentBatchValid())
        assertEquals("read", batch.currentMarkReadToken())
        assertEquals("reply", batch.currentReplyToken())
      }
    }
    assertTrue(batch.isCurrentBatchValid())
    assertNull(batch.currentMarkReadToken())
    assertNull(batch.currentReplyToken())
  }

  @Test
  fun reactionOccupiesADisplaySlotWithoutGrantingAReadForAnOlderMessage() {
    val messages = (1L..25L).map { messageId -> mockk<MessageNotification> { every { id } returns messageId } }
    val reaction = mockk<ReactionNotification>()
    val conversation = mockk<NotificationConversation> {
      every { notificationItems } returns messages + reaction
    }

    assertEquals((2L..25L).toList(), ConnectedDeviceNotificationBatch.displayedMessageIds(conversation))
  }
}
