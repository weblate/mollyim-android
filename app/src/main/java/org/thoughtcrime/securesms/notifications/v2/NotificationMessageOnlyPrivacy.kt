/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.v2

import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.LocusIdCompat
import org.signal.emoji.EmojiStrings
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.database.MentionUtil
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.util.AvatarUtil
import org.thoughtcrime.securesms.util.ConversationUtil

internal object NotificationMessageOnlyPrivacy {

  fun styledPrimaryTextOverride(context: Context, item: NotificationItem, trimmed: Boolean): CharSequence? {
    val privacy = SignalStore.settings.messageNotificationsPrivacy
    if (privacy.isDisplayNothing || privacy.isDisplayContact) {
      return null
    }
    val text = item.getPrimaryText(context)
    return if (trimmed && text.length > 500) text.subSequence(0, 500) else text
  }

  fun primaryTextOverride(context: Context, item: NotificationItem, record: MessageRecord): CharSequence? {
    val privacy = SignalStore.settings.messageNotificationsPrivacy
    if (privacy.isDisplayContact || !privacy.isDisplayMessage || KeyCachingService.isLocked()) {
      return null
    }
    return when (item) {
      is VoteNotification -> context.getString(R.string.CollieNotificationPrivacy__poll_vote_anonymous, EmojiStrings.POLL, item.vote.question)
      is MessageNotification -> when {
        record.isGroupCall -> context.getString(R.string.CollieNotificationPrivacy__group_call)
        record.isJoined -> context.getString(R.string.SingleRecipientNotificationBuilder_new_message)
        else -> null
      }
      else -> null
    }
  }

  fun updateBodyMentions(context: Context, record: MessageRecord): MentionUtil.UpdatedBodyAndMentions {
    val privacy = SignalStore.settings.messageNotificationsPrivacy
    return if (CollieFlags.notificationMessageOnly && privacy.isDisplayMessageOnly && SignalStore.settings.redactNotificationMentions) {
      MentionUtil.updateBodyWithRedactedMentions(context, record, context.getString(R.string.CollieNotificationPrivacy__redacted_mention))
    } else {
      MentionUtil.updateBodyWithDisplayNames(context, record)
    }
  }

  fun applyUnreadReminderRecipientMetadata(
    context: Context,
    builder: NotificationCompat.Builder,
    recipient: Recipient,
    summary: String,
    hideAuthors: Boolean
  ) {
    if (!hideAuthors) {
      val person = Person.Builder()
        .setName(recipient.getDisplayName(context))
        .setIcon(AvatarUtil.getIconCompat(context, recipient))
        .build()
      val messagingStyle = NotificationCompat.MessagingStyle(
        Person.Builder().setName(context.getString(R.string.SingleRecipientNotificationBuilder_you)).build()
      )
      messagingStyle.addMessage(NotificationCompat.MessagingStyle.Message(summary, System.currentTimeMillis(), person))

      builder
        .setStyle(messagingStyle)
        .setShortcutId(ConversationUtil.getShortcutId(recipient))
        .setLocusId(LocusIdCompat(ConversationUtil.getShortcutId(recipient)))
    } else {
      builder.setContentTitle(context.getString(R.string.SingleRecipientNotificationBuilder_signal))
    }
  }
}
