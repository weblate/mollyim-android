/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.v2

import android.app.Application
import android.text.SpannableString
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.conversation.textonly.ChatTextOnlyMode
import org.thoughtcrime.securesms.database.MentionTable
import org.thoughtcrime.securesms.database.MentionUtil
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.polls.PollVote
import org.thoughtcrime.securesms.preferences.widgets.NotificationPrivacyPreference
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientUtil
import org.thoughtcrime.securesms.service.KeyCachingService

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class NotificationItemPrivacyTest {

  private lateinit var context: Application
  private lateinit var settings: SettingsValues
  private lateinit var author: Recipient
  private lateinit var group: Recipient
  private lateinit var mentionTable: MentionTable

  @Before
  fun setUp() {
    context = RuntimeEnvironment.getApplication()
    settings = mockk(relaxed = true)
    author = mockk(relaxed = true)
    group = mockk(relaxed = true)
    mentionTable = mockk(relaxed = true)

    every { author.id } returns RecipientId.from(2L)
    every { author.isSelf } returns false
    every { author.resolve() } returns author
    every { author.getDisplayName(any()) } returns "Alice"
    every { author.getShortDisplayName(any()) } returns "Alice"
    every { author.getMentionDisplayName(any()) } returns "Alice"

    every { group.id } returns RecipientId.from(3L)
    every { group.isSelf } returns false
    every { group.isGroup } returns true
    every { group.getDisplayName(any()) } returns "Secret Group"

    mockkObject(SignalStore)
    every { SignalStore.settings } returns settings

    mockkObject(CollieFlags)
    every { CollieFlags.notificationMessageOnly } returns true
    every { CollieFlags.textOnlyMode } returns false

    mockkObject(SignalDatabase.Companion)
    every { SignalDatabase.mentions } returns mentionTable
    every { mentionTable.getMentionsForMessage(any()) } returns emptyList()

    mockkStatic(RecipientUtil::class)
    every { RecipientUtil.isMessageRequestAccepted(any<Long>()) } returns true

    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false

    mockkObject(Recipient.Companion)
    every { Recipient.resolved(RecipientId.from(2L)) } returns author
    every { Recipient.self() } returns mockk(relaxed = true) {
      every { id } returns RecipientId.from(1L)
    }
  }

  @After
  fun tearDown() {
    unmockkAll()
  }

  private fun messageRecord(body: String, isGroupCall: Boolean = false, isJoined: Boolean = false): MessageRecord {
    return mockk(relaxed = true) {
      every { id } returns 100L
      every { threadId } returns 10L
      every { fromRecipient } returns author
      every { getDisplayBody(any()) } returns SpannableString(body)
      every { messageRanges } returns null
      every { this@mockk.isGroupCall } returns isGroupCall
      every { this@mockk.isJoined } returns isJoined
      every { isMms } returns false
      every { isRemoteDelete } returns false
      every { isViewOnce } returns false
      every { isEditMessage } returns false
    }
  }

  @Test
  fun `message only hides author and group name in styled primary text while keeping message body`() {
    every { settings.messageNotificationsPrivacy } returns NotificationPrivacyPreference("message")
    every { settings.redactNotificationMentions } returns false

    val item = MessageNotification(group, messageRecord("Meet at 5pm"))
    val styled = item.getStyledPrimaryText(context, trimmed = true).toString()

    assertEquals("Meet at 5pm", styled)
    assertFalse(styled.contains("Alice"))
    assertFalse(styled.contains("Secret Group"))
  }

  @Test
  fun `message only hides voter name in poll vote notification`() {
    every { settings.messageNotificationsPrivacy } returns NotificationPrivacyPreference("message")

    val vote = PollVote(
      pollId = 1L,
      voterId = RecipientId.from(2L),
      question = "Lunch spot?",
      dateReceived = 1000L
    )
    val item = VoteNotification(group, messageRecord(""), vote)
    val text = item.getPrimaryText(context).toString()

    assertTrue(text.contains("Lunch spot?"))
    assertFalse(text.contains("Alice"))
  }

  @Test
  fun `message only hides contact name for group call and contact joined messages`() {
    every { settings.messageNotificationsPrivacy } returns NotificationPrivacyPreference("message")

    val groupCallText = MessageNotification(group, messageRecord("Alice started a call", isGroupCall = true)).getPrimaryText(context).toString()
    assertFalse(groupCallText.contains("Alice"))

    val joinedText = MessageNotification(author, messageRecord("Alice is on Collie!", isJoined = true)).getPrimaryText(context).toString()
    assertFalse(joinedText.contains("Alice"))
  }

  @Test
  fun `message only redacts mention names only when opt-in toggle is enabled`() {
    every { settings.messageNotificationsPrivacy } returns NotificationPrivacyPreference("message")
    val placeholder = "\uFFFC"
    every { mentionTable.getMentionsForMessage(100L) } returns listOf(Mention(RecipientId.from(2L), 3, 1))

    every { settings.redactNotificationMentions } returns false
    val unredacted = MessageNotification(group, messageRecord("Hi $placeholder!")).getPrimaryText(context).toString()
    assertEquals("Hi @Alice!", unredacted)

    every { settings.redactNotificationMentions } returns true
    val redacted = MessageNotification(group, messageRecord("Hi $placeholder!")).getPrimaryText(context).toString()
    assertEquals("Hi @someone!", redacted)
    assertFalse(redacted.contains("Alice"))
  }
}
