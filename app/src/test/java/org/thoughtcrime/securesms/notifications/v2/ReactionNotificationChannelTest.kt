package org.thoughtcrime.securesms.notifications.v2

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.provider.Settings
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.reactions.ReactionDeliveryTier
import org.thoughtcrime.securesms.recipients.Recipient

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [35])
class ReactionNotificationChannelTest {

  private val recipient = mockk<Recipient> {
    every { isGroup } returns false
    every { notificationChannel } returns null
  }
  private val thread = ConversationId.forConversation(10)

  @Test
  fun `missing silent channel never falls back to audible reactions`() {
    val noisy = NotificationChannel(NotificationChannels.REACTIONS, "Reactions", NotificationManager.IMPORTANCE_DEFAULT)
    val channels = ReactionChannelLookup { id -> noisy.takeIf { id == NotificationChannels.REACTIONS } }

    assertSame(noisy, channels[ReactionDeliveryTier.NOISY])
    assertNull(channels[ReactionDeliveryTier.SILENT])
    assertNull(channels[ReactionDeliveryTier.OFF])
  }

  @Test
  fun `a newer reaction only changes the channel after the last message is removed`() {
    val message = message(new = false)
    val reaction = reaction()
    val reactionOnly = conversation(reaction)
    val mixed = conversation(message, reaction)

    assertTrue(reactionOnly.isReactionOnly)
    assertFalse(mixed.isReactionOnly)
    assertEquals(NotificationChannels.REACTIONS, reactionOnly.getChannelId())
    assertEquals(mixed.notificationId, reactionOnly.notificationId)
    assertFalse(mixed.hasSameContent(reactionOnly))
    assertFalse(reactionOnly.hasSameContent(mixed))
  }

  @Test
  fun `reaction only keeps explicit contact channels`() {
    every { recipient.notificationChannel } returns "custom_messages"

    assertEquals("custom_messages", conversation(reaction()).getChannelId())
  }

  @Test
  fun `summary moves to reactions only if every conversation contains reactions alone`() {
    val reactionOnly = conversation(reaction())
    val secondReactionOnly = reactionOnly.copy(thread = ConversationId.forConversation(11))
    val mixed = secondReactionOnly.copy(notificationItems = listOf(message(new = false), reaction()))

    mockkStatic(NotificationChannels::class) {
      val channels = mockk<NotificationChannels> {
        every { messagesChannel } returns "messages_1"
      }
      every { NotificationChannels.getInstance() } returns channels

      assertEquals(NotificationChannels.REACTIONS, NotificationState.EMPTY.copy(conversations = listOf(reactionOnly, secondReactionOnly)).getSummaryChannelId())
      assertEquals("messages_1", NotificationState.EMPTY.copy(conversations = listOf(reactionOnly, mixed)).getSummaryChannelId())
      assertEquals("messages_1", mixed.getChannelId())
    }
  }

  @Test
  fun `silent reaction does not alert when the ordinary message is old`() {
    val message = message(new = false)
    val mixed = conversation(message, reaction(), canAlertForReactions = false)

    assertTrue(mixed.hasNewNotifications())
    assertNull(mixed.getAlertItem())
    assertSame(message, mixed.getAlertItem(alertOverride = true))
  }

  @Test
  fun `fresh ordinary message can alert when a newer reaction is silent`() {
    val message = message(new = true)
    val mixed = conversation(message, reaction(), canAlertForReactions = false)

    assertSame(message, mixed.getAlertItem())
  }

  @Test
  fun `reaction still alerts with default channel importance`() {
    val reaction = reaction()

    assertSame(reaction, conversation(reaction).getAlertItem())
    assertNull(conversation(reaction, canAlertForReactions = false).getAlertItem())
  }

  @Test
  fun `open chat can use the reaction sound when a message-channel vibration would be suppressed`() {
    val message = message(new = true)
    val reaction = reaction()
    val mixed = conversation(message, reaction, canAlertForReactions = false)

    assertSame(message, mixed.getAlertItem())
    assertSame(reaction, mixed.getAlertItem(allowReactions = true))
  }

  @Test
  fun `sound and vibration restrictions apply when reactions use a message channel`() {
    val reactions = NotificationChannel("reactions", "Reactions", NotificationManager.IMPORTANCE_DEFAULT)
    val messages = NotificationChannel("messages", "Messages", NotificationManager.IMPORTANCE_HIGH)
    messages.setSound(Settings.System.DEFAULT_NOTIFICATION_URI, null)
    messages.enableVibration(true)

    reactions.setSound(null, null)
    assertFalse(NotificationStateProvider.canAlertForReaction(reactions, messages))
    reactions.vibrationPattern = longArrayOf(0)
    assertFalse(NotificationStateProvider.canAlertForReaction(reactions, null))
    reactions.vibrationPattern = null
    reactions.enableVibration(true)
    assertTrue(NotificationStateProvider.canAlertForReaction(reactions, null))
    assertFalse(NotificationStateProvider.canAlertForReaction(reactions, messages))

    reactions.setSound(Settings.System.DEFAULT_NOTIFICATION_URI, null)
    assertTrue(NotificationStateProvider.canAlertForReaction(reactions, messages))
    reactions.importance = NotificationManager.IMPORTANCE_LOW
    assertFalse(NotificationStateProvider.canAlertForReaction(reactions, null))
    reactions.importance = NotificationManager.IMPORTANCE_DEFAULT
    reactions.enableVibration(false)
    assertFalse(NotificationStateProvider.canAlertForReaction(reactions, messages))
  }

  @Test
  fun `silent reaction channel routes reaction-only threads and summary cleanly`() {
    val silentOnly = conversation(reaction(), canAlertForReactions = false, reactionChannelId = NotificationChannels.REACTIONS_SILENT)
    val secondSilentOnly = silentOnly.copy(thread = ConversationId.forConversation(12))
    val noisyOnly = conversation(reaction(), canAlertForReactions = true, reactionChannelId = NotificationChannels.REACTIONS)

    assertEquals(NotificationChannels.REACTIONS_SILENT, silentOnly.getChannelId())
    assertFalse(silentOnly.hasSameContent(noisyOnly))

    mockkStatic(NotificationChannels::class) {
      val channels = mockk<NotificationChannels> {
        every { messagesChannel } returns "messages_1"
      }
      every { NotificationChannels.getInstance() } returns channels

      assertEquals(
        NotificationChannels.REACTIONS_SILENT,
        NotificationState.EMPTY.copy(conversations = listOf(silentOnly, secondSilentOnly)).getSummaryChannelId()
      )
      assertEquals(
        NotificationChannels.REACTIONS,
        NotificationState.EMPTY.copy(conversations = listOf(silentOnly, noisyOnly)).getSummaryChannelId()
      )
    }
  }

  private fun conversation(
    vararg items: NotificationItem,
    canAlertForReactions: Boolean = true,
    reactionChannelId: String = NotificationChannels.REACTIONS
  ): NotificationConversation = NotificationConversation(recipient, thread, items.toList(), canAlertForReactions, reactionChannelId)

  private fun message(new: Boolean): MessageNotification = mockk {
    every { isNewNotification } returns new
    every { timestamp } returns 1L
  }

  private fun reaction(): ReactionNotification = mockk {
    every { isNewNotification } returns true
    every { timestamp } returns 2L
    every { isJoined } returns false
  }
}
