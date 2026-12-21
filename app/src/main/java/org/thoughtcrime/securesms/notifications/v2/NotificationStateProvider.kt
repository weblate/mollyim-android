package org.thoughtcrime.securesms.notifications.v2

import android.app.NotificationChannel
import android.app.NotificationManager
import android.net.Uri
import androidx.annotation.RequiresApi
import androidx.annotation.WorkerThread
import org.signal.core.util.CursorUtil
import org.signal.core.util.ServiceUtil
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.NoSuchMessageException
import org.thoughtcrime.securesms.database.RecipientTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.model.ReactionRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.profiles.NotificationProfile
import org.thoughtcrime.securesms.notifications.reactions.ReactionDeliveryTier
import org.thoughtcrime.securesms.notifications.reactions.ReactionNotificationStore
import org.thoughtcrime.securesms.polls.PollVote
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.util.isStoryReaction

/**
 * Queries the message databases to determine messages that should be in notifications.
 */
object NotificationStateProvider {

  private val TAG = Log.tag(NotificationStateProvider::class.java)

  @WorkerThread
  fun constructNotificationState(stickyThreads: Map<ConversationId, DefaultMessageNotifier.StickyThread>, notificationProfile: NotificationProfile?): NotificationState {
    val messages: MutableList<NotificationMessage> = mutableListOf()

    SignalDatabase.messages.getMessagesForNotificationState(stickyThreads.values).use { unreadMessages ->
      if (unreadMessages.count == 0) {
        return NotificationState.EMPTY
      }

      MessageTable.mmsReaderFor(unreadMessages).use { reader ->
        var record: MessageRecord? = reader.getNext()
        while (record != null) {
          val threadRecipient: Recipient? = SignalDatabase.threads.getRecipientForThreadId(record.threadId)
          if (threadRecipient != null) {
            val hasUnreadReactions = CursorUtil.requireInt(unreadMessages, MessageTable.REACTIONS_UNREAD) == 1
            val hasUnreadVotes = CursorUtil.requireInt(unreadMessages, MessageTable.VOTES_UNREAD) == 1
            val conversationId = ConversationId.fromMessageRecord(record)

            val parentRecord = conversationId.groupStoryId?.let {
              try {
                SignalDatabase.messages.getMessageRecord(it)
              } catch (e: NoSuchMessageException) {
                null
              }
            }

            val hasSelfRepliedToGroupStory = conversationId.groupStoryId?.let {
              SignalDatabase.messages.hasGroupReplyOrReactionInStory(it)
            }

            if (record is MmsMessageRecord) {
              val attachments = SignalDatabase.attachments.getAttachmentsForMessage(record.id)
              if (attachments.isNotEmpty()) {
                record = record.withAttachments(attachments)
              }
              val poll = SignalDatabase.polls.getPoll(record.id)
              if (poll != null) {
                record = record.withPoll(poll)
              }
            }

            messages += NotificationMessage(
              messageRecord = record,
              reactions = if (hasUnreadReactions) SignalDatabase.reactions.getReactions(MessageId(record.id)) else emptyList(),
              pollVotes = if (hasUnreadVotes) SignalDatabase.polls.getAllVotes(record.id) else emptyList(),
              threadRecipient = threadRecipient,
              thread = conversationId,
              stickyThread = stickyThreads.containsKey(conversationId),
              isUnreadMessage = CursorUtil.requireInt(unreadMessages, MessageTable.READ) == 0,
              hasUnreadReactions = hasUnreadReactions,
              hasUnreadVotes = hasUnreadVotes,
              lastReactionRead = CursorUtil.requireLong(unreadMessages, MessageTable.REACTIONS_LAST_SEEN),
              lastVoteRead = CursorUtil.requireLong(unreadMessages, MessageTable.VOTES_LAST_SEEN),
              isParentStorySentBySelf = parentRecord?.isOutgoing ?: false,
              hasSelfRepliedToStory = hasSelfRepliedToGroupStory ?: false
            )
          }
          try {
            record = reader.getNext()
          } catch (e: IllegalStateException) {
            // XXX Weird SQLCipher bug that's being investigated
            record = null
            Log.w(TAG, "Failed to read next record!", e)
          }
        }
      }
    }

    val conversations: MutableList<NotificationConversation> = mutableListOf()
    val muteFilteredMessages: MutableList<NotificationState.FilteredMessage> = mutableListOf()
    val profileFilteredMessages: MutableList<NotificationState.FilteredMessage> = mutableListOf()
    val reactionsDisabledFilteredMessages: MutableList<NotificationState.FilteredMessage> = mutableListOf()
    val channelBlockedReactionIds: MutableSet<Long> = mutableSetOf()
    val reactionChannel by lazy {
      if (NotificationChannels.supported()) {
        ServiceUtil.getNotificationManager(AppDependencies.application).getNotificationChannel(NotificationChannels.REACTIONS)
      } else {
        null
      }
    }
    val silentReactionChannel by lazy {
      if (NotificationChannels.supported() && CollieFlags.reactionNotificationRules) {
        ServiceUtil.getNotificationManager(AppDependencies.application).getNotificationChannel(NotificationChannels.REACTIONS_SILENT)
      } else {
        null
      }
    }

    messages.groupBy { it.thread }
      .forEach { (thread, threadMessages) ->
        var notificationItems: MutableList<NotificationItem> = mutableListOf()
        val reactionTiers: MutableMap<ReactionNotification, ReactionDeliveryTier> = mutableMapOf()
        val recipient = threadMessages.first().threadRecipient
        val messageChannel by lazy {
          val manager = ServiceUtil.getNotificationManager(AppDependencies.application)
          recipient.notificationChannel?.let { manager.getNotificationChannel(it) }
            ?: manager.getNotificationChannel(NotificationChannels.getInstance().messagesChannel)
        }
        fun channelForTier(tier: ReactionDeliveryTier): NotificationChannel? = when (tier) {
          ReactionDeliveryTier.SILENT -> silentReactionChannel ?: reactionChannel
          ReactionDeliveryTier.NOISY -> reactionChannel
          ReactionDeliveryTier.OFF -> null
        }
        fun canShowReactionForTier(tier: ReactionDeliveryTier): Boolean {
          if (tier == ReactionDeliveryTier.OFF) return false
          if (!NotificationChannels.supported()) return true
          val channel = channelForTier(tier)
          return channel != null && channel.importance != NotificationManager.IMPORTANCE_NONE && messageChannel?.importance != NotificationManager.IMPORTANCE_NONE
        }

        for (notification: NotificationMessage in threadMessages) {
          when (notification.includeMessage(notificationProfile)) {
            MessageInclusion.INCLUDE -> notificationItems.add(MessageNotification(notification.threadRecipient, notification.messageRecord, notification.isUnreadMessage))
            MessageInclusion.EXCLUDE -> Unit
            MessageInclusion.MUTE_FILTERED -> muteFilteredMessages += NotificationState.FilteredMessage(notification.messageRecord.id, notification.messageRecord.isMms)
            MessageInclusion.PROFILE_FILTERED -> profileFilteredMessages += NotificationState.FilteredMessage(notification.messageRecord.id, notification.messageRecord.isMms)
            MessageInclusion.REACTIONS_DISABLED_FILTERED -> reactionsDisabledFilteredMessages += NotificationState.FilteredMessage(notification.messageRecord.id, notification.messageRecord.isMms)
          }

          if (notification.hasUnreadReactions) {
            notification.reactions.forEach {
              when (notification.includeReaction(it, notificationProfile)) {
                MessageInclusion.INCLUDE -> {
                  val reaction = ReactionNotification(notification.threadRecipient, notification.messageRecord, it)
                  val tier = ReactionNotificationStore.resolveForNotification(
                    emoji = it.emoji,
                    recipientId = recipient.id,
                    activeProfileId = notificationProfile?.notificationProfileId
                  )
                  if (canShowReactionForTier(tier)) {
                    notificationItems += reaction
                    reactionTiers[reaction] = tier
                  } else if (reaction.isNewNotification) {
                    // Track freshness without marking the original message or its other events read.
                    channelBlockedReactionIds += reaction.id
                  }
                }
                MessageInclusion.EXCLUDE -> Unit
                MessageInclusion.MUTE_FILTERED -> muteFilteredMessages += NotificationState.FilteredMessage(notification.messageRecord.id, notification.messageRecord.isMms)
                MessageInclusion.PROFILE_FILTERED -> profileFilteredMessages += NotificationState.FilteredMessage(notification.messageRecord.id, notification.messageRecord.isMms)
                MessageInclusion.REACTIONS_DISABLED_FILTERED -> reactionsDisabledFilteredMessages += NotificationState.FilteredMessage(notification.messageRecord.id, notification.messageRecord.isMms)
              }
            }
          }

          if (notification.hasUnreadVotes) {
            notification.pollVotes.forEach {
              when (notification.shouldIncludeVote(it, notificationProfile)) {
                MessageInclusion.INCLUDE -> notificationItems.add(VoteNotification(notification.threadRecipient, notification.messageRecord, it))
                MessageInclusion.EXCLUDE -> Unit
                MessageInclusion.MUTE_FILTERED -> muteFilteredMessages += NotificationState.FilteredMessage(notification.messageRecord.id, notification.messageRecord.isMms)
                MessageInclusion.PROFILE_FILTERED -> profileFilteredMessages += NotificationState.FilteredMessage(notification.messageRecord.id, notification.messageRecord.isMms)
                MessageInclusion.REACTIONS_DISABLED_FILTERED -> reactionsDisabledFilteredMessages += NotificationState.FilteredMessage(notification.messageRecord.id, notification.messageRecord.isMms)
              }
            }
          }
        }

        notificationItems.sort()
        if (notificationItems.isNotEmpty() && stickyThreads.containsKey(thread) && !notificationItems.last().authorRecipient.isSelf) {
          val indexOfOldestNonSelfMessage: Int = notificationItems.indexOfLast { it.authorRecipient.isSelf } + 1
          notificationItems = notificationItems.slice(indexOfOldestNonSelfMessage..notificationItems.lastIndex).toMutableList()
        }

        if (notificationItems.isNotEmpty()) {
          val remainingReactions = notificationItems.filterIsInstance<ReactionNotification>()
          val newReactions = remainingReactions.filter { it.isNewNotification }
          val governingReactions = newReactions.ifEmpty { remainingReactions }
          val effectiveReactionTier = when {
            governingReactions.isEmpty() -> ReactionDeliveryTier.NOISY
            governingReactions.any { reactionTiers[it] == ReactionDeliveryTier.NOISY } -> ReactionDeliveryTier.NOISY
            else -> ReactionDeliveryTier.SILENT
          }
          val reactionChannelId = if (CollieFlags.reactionNotificationRules && effectiveReactionTier == ReactionDeliveryTier.SILENT && silentReactionChannel != null) {
            NotificationChannels.REACTIONS_SILENT
          } else {
            NotificationChannels.REACTIONS
          }
          val canAlertForReactions = if (remainingReactions.isNotEmpty()) {
            if (NotificationChannels.supported()) {
              val usesReactionChannel = recipient.notificationChannel == null && notificationItems.all { it is ReactionNotification }
              val targetChannel = checkNotNull(channelForTier(effectiveReactionTier))
              canAlertForReaction(targetChannel, if (usesReactionChannel) null else messageChannel)
            } else {
              effectiveReactionTier == ReactionDeliveryTier.NOISY
            }
          } else {
            true
          }
          conversations += NotificationConversation(recipient, thread, notificationItems, canAlertForReactions, reactionChannelId)
        }
      }

    return NotificationState(conversations, muteFilteredMessages, profileFilteredMessages, reactionsDisabledFilteredMessages, channelBlockedReactionIds)
  }

  @RequiresApi(26)
  internal fun canAlertForReaction(reactions: NotificationChannel, fallback: NotificationChannel?): Boolean {
    val hasSound = reactions.hasSound()
    val hasVibration = NotificationChannels.isVibrationEnabled(reactions)
    if (reactions.importance < NotificationManager.IMPORTANCE_DEFAULT || (!hasSound && !hasVibration)) {
      return false
    }

    if (fallback == null) {
      return true
    }

    // A mixed or customized notification uses the conversation's message channel. Alert only if that
    // channel can make a sound or vibrate and Reactions allows each of the signals it would use.
    val fallbackHasSound = fallback.hasSound()
    val fallbackHasVibration = NotificationChannels.isVibrationEnabled(fallback)
    return fallback.importance >= NotificationManager.IMPORTANCE_DEFAULT &&
      (fallbackHasSound || fallbackHasVibration) &&
      (hasSound || !fallbackHasSound) &&
      (hasVibration || !fallbackHasVibration)
  }

  @RequiresApi(26)
  private fun NotificationChannel.hasSound(): Boolean = sound != null && sound != Uri.EMPTY

  private data class NotificationMessage(
    val messageRecord: MessageRecord,
    val reactions: List<ReactionRecord>,
    val pollVotes: List<PollVote>,
    val threadRecipient: Recipient,
    val thread: ConversationId,
    val stickyThread: Boolean,
    val isUnreadMessage: Boolean,
    val hasUnreadReactions: Boolean,
    val hasUnreadVotes: Boolean,
    val lastReactionRead: Long,
    val lastVoteRead: Long,
    val isParentStorySentBySelf: Boolean,
    val hasSelfRepliedToStory: Boolean
  ) {
    private val isGroupStoryReply: Boolean = thread.groupStoryId != null
    private val isUnreadIncoming: Boolean = isUnreadMessage && !messageRecord.isOutgoing && !isGroupStoryReply
    private val isUnreadNoteToSelf: Boolean = isUnreadMessage && messageRecord.isOutgoing && threadRecipient.isSelf && !isGroupStoryReply
    private val isIncomingMissedCall: Boolean = !messageRecord.isOutgoing && (messageRecord.isMissedAudioCall || messageRecord.isMissedVideoCall)

    private val isNotifiableGroupStoryMessage: Boolean =
      isUnreadMessage &&
        !messageRecord.isOutgoing &&
        isGroupStoryReply &&
        (isParentStorySentBySelf || messageRecord.hasGroupQuoteOrSelfMention() || (hasSelfRepliedToStory && !messageRecord.isStoryReaction()))

    fun includeMessage(notificationProfile: NotificationProfile?): MessageInclusion {
      return if (isUnreadIncoming || isUnreadNoteToSelf || stickyThread || isNotifiableGroupStoryMessage || isIncomingMissedCall) {
        if (threadRecipient.isMuted && !breaksThroughMute()) {
          MessageInclusion.MUTE_FILTERED
        } else if (notificationProfile != null && !notificationProfile.isRecipientAllowed(threadRecipient.id) && !(notificationProfile.allowAllMentions && messageRecord.hasGroupQuoteOrSelfMention())) {
          MessageInclusion.PROFILE_FILTERED
        } else {
          MessageInclusion.INCLUDE
        }
      } else {
        MessageInclusion.EXCLUDE
      }
    }

    private fun breaksThroughMute(): Boolean {
      return when {
        isIncomingMissedCall -> threadRecipient.callNotificationSetting == RecipientTable.NotificationSetting.ALWAYS_NOTIFY
        messageRecord.hasSelfMention() -> threadRecipient.mentionSetting == RecipientTable.NotificationSetting.ALWAYS_NOTIFY
        messageRecord.isQuoteOfSelf() -> threadRecipient.replyNotificationSetting == RecipientTable.NotificationSetting.ALWAYS_NOTIFY
        else -> false
      }
    }

    private fun MessageRecord.isQuoteOfSelf(): Boolean {
      return this is MmsMessageRecord && quote?.author == Recipient.self().id
    }

    fun includeReaction(reaction: ReactionRecord, notificationProfile: NotificationProfile?): MessageInclusion {
      return if (!SignalStore.settings.reactionNotifications) {
        MessageInclusion.REACTIONS_DISABLED_FILTERED
      } else if (threadRecipient.isMuted) {
        MessageInclusion.MUTE_FILTERED
      } else if (notificationProfile != null && !notificationProfile.isRecipientAllowed(threadRecipient.id)) {
        MessageInclusion.PROFILE_FILTERED
      } else if (reaction.author != Recipient.self().id && messageRecord.isOutgoing && reaction.dateReceived > lastReactionRead) {
        MessageInclusion.INCLUDE
      } else {
        MessageInclusion.EXCLUDE
      }
    }

    fun shouldIncludeVote(vote: PollVote, notificationProfile: NotificationProfile?): MessageInclusion {
      return if (threadRecipient.isMuted) {
        MessageInclusion.MUTE_FILTERED
      } else if (notificationProfile != null && !notificationProfile.isRecipientAllowed(threadRecipient.id)) {
        MessageInclusion.PROFILE_FILTERED
      } else if (vote.voterId != Recipient.self().id && messageRecord.isOutgoing && vote.dateReceived > lastVoteRead) {
        MessageInclusion.INCLUDE
      } else {
        MessageInclusion.EXCLUDE
      }
    }

    private fun MessageRecord.hasGroupQuoteOrSelfMention(): Boolean {
      if (!threadRecipient.isGroup) {
        return false
      }
      return hasSelfMention() || (this is MmsMessageRecord && quote?.author == Recipient.self().id)
    }
  }

  private enum class MessageInclusion {
    INCLUDE,
    EXCLUDE,
    MUTE_FILTERED,
    PROFILE_FILTERED,
    REACTIONS_DISABLED_FILTERED
  }
}
