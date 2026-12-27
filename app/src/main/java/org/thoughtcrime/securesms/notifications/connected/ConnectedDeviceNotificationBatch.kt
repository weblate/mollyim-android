/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.connected

import android.app.Notification
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.NotificationIds
import org.thoughtcrime.securesms.notifications.connected.ConnectedDeviceNotificationBridge.ConfigurationSnapshot
import org.thoughtcrime.securesms.notifications.v2.ConversationId
import org.thoughtcrime.securesms.notifications.v2.MessageNotification
import org.thoughtcrime.securesms.notifications.v2.NotificationConversation
import org.thoughtcrime.securesms.notifications.v2.NotificationFactory
import org.thoughtcrime.securesms.notifications.v2.NotificationItem
import org.thoughtcrime.securesms.notifications.v2.NotificationState
import org.thoughtcrime.securesms.recipients.Recipient

/** A single notification update. A child and its summary use the same disclosure decision. */
internal class ConnectedDeviceNotificationBatch(private val context: Context, val config: ConfigurationSnapshot) {

  /** Null content means only the reduced notification may be posted. If both are null, cancel. */
  class Post<T>(
    val content: T? = null,
    val reduced: Notification? = null,
    val localOnly: Boolean = false,
    val markReadToken: String? = null,
    val replyToken: String? = null,
    val markStoryFailure: Boolean = false
  )

  private class Child(val decision: ConversationExposureDecision, val visible: NotificationConversation?)

  private val children = mutableMapOf<ConversationId, Child>()

  private fun child(input: NotificationConversation): Child = children.getOrPut(input.thread) {
    val decision = ConnectedDeviceNotificationBridge.evaluateConversation(context, input, config.projectionState)
    val visible = when {
      decision.suppressCompletely || (decision.policyApplied && !decision.visibility.showsMessage) -> null
      !decision.hasExclusions || decision.eligibleItemIds.isEmpty() -> input
      else -> {
        val allowed = decision.eligibleItemIds.toSet()
        val items = input.notificationItems.filter { it.id in allowed }
        if (items.isEmpty()) null else input.copy(notificationItems = items)
      }
    }
    Child(decision, visible)
  }

  fun enabledChildren(conversations: List<NotificationConversation>): List<NotificationConversation> {
    if (!CollieFlags.androidAuto || Build.VERSION.SDK_INT < 26) return conversations
    val enabledChannels = mutableMapOf<String, Boolean>()
    return conversations.filter { input ->
      val id = (child(input).visible ?: input).getChannelId()
      val enabled = enabledChannels.getOrPut(id) { ConnectedDeviceNotificationBridge.isChannelEnabled(context, id) }
      if (!enabled) NotificationActionGuard.retireForConversation(input.thread)
      enabled
    }
  }

  fun conversation(input: NotificationConversation, shouldAlert: Boolean, bubbleOnly: Boolean = false): Post<NotificationConversation> {
    if (!CollieFlags.androidAuto) return Post(input)
    val child = child(input)
    val decision = child.decision
    val visible = child.visible
    if (visible == null) {
      NotificationActionGuard.retireForConversation(input.thread)
      if (decision.suppressCompletely) return Post()
      val reduced = if (decision.visibility.showsMessage) decision.copy(visibility = VisibleFields.NONE) else decision
      return Post(reduced = ConnectedDeviceNotificationBridge.buildReducedConversationNotification(context, input, reduced, shouldAlert))
    }
    if (bubbleOnly) return Post(visible, localOnly = decision.localOnly)

    val ids = displayedMessageIds(visible)
    fun offer(kind: NotificationActionKind, allowed: Boolean): String? {
      if (!allowed || ids.isEmpty()) {
        NotificationActionGuard.retireForConversation(input.thread, kind)
        return null
      }
      return NotificationActionGuard.issueSingleConversationGrant(kind, input.thread, ids, config.policyRevision)
    }

    return Post(
      visible,
      localOnly = decision.localOnly,
      markReadToken = offer(NotificationActionKind.MARK_READ, decision.allowMarkAsRead),
      replyToken = offer(NotificationActionKind.REPLY, ConnectedDeviceNotificationBridge.canReplyToOffer(decision, ids))
    )
  }

  fun summary(input: NotificationState, hasNewAlerts: Boolean): Post<NotificationState> {
    if (!CollieFlags.androidAuto) return Post(input)
    // A user can block a channel or group while child icons are being loaded. Check again
    // here while reusing the original per-child disclosure and eligible message IDs.
    val enabled = enabledChildren(input.conversations)
    val included = enabled.map { child(it) }
    val decision = ConnectedDeviceNotificationPolicy.evaluateSummary(true, included.map { it.decision })
    val visible = included.mapNotNull { it.visible }
    if (decision.suppressCompletely || visible.isEmpty() || (decision.policyApplied && !decision.visibility.showsMessage)) {
      NotificationActionGuard.retireSummary()
      if (decision.suppressCompletely) return Post()
      return Post(reduced = ConnectedDeviceNotificationBridge.buildReducedSummaryNotification(context, input.copy(conversations = enabled), decision, hasNewAlerts))
    }

    // The limit applies independently to each displayed child, even if a busy chat fills the summary.
    val offers = if (decision.allowMarkAllAsRead) {
      included.filter { it.decision.allowMarkAsRead }.mapNotNull { it.visible }
        .associate { it.thread to displayedMessageIds(it) }
    } else {
      emptyMap()
    }
    val token = NotificationActionGuard.issueSummaryGrant(NotificationActionKind.MARK_READ, offers, config.policyRevision)
    return Post(input.copy(conversations = visible), localOnly = decision.localOnly, markReadToken = token)
  }

  companion object {
    /** Matches NotificationBuilderCompat.MAX_DISPLAYED_MESSAGES so actions bind to the visible window. */
    const val MAX_DISPLAYED_MESSAGES = 25

    internal fun displayedItems(items: List<NotificationItem>): List<NotificationItem> = items.takeLast(MAX_DISPLAYED_MESSAGES)

    internal fun displayedMessageIds(conversation: NotificationConversation): List<Long> =
      displayedItems(conversation.notificationItems).filterIsInstance<MessageNotification>().map { it.id }

    private val activeBatch = ThreadLocal<ConnectedDeviceNotificationBatch?>()
    private val activePost = ThreadLocal<Post<*>?>()
    private val pendingConfig = ThreadLocal<ConfigurationSnapshot?>()

    internal fun attachPendingConfig(config: ConfigurationSnapshot) {
      pendingConfig.set(config)
    }

    internal fun <T> withBatch(context: Context, block: () -> T): T {
      val config = pendingConfig.get().also { pendingConfig.remove() }
        ?: ConnectedDeviceNotificationBridge.currentConfigurationSnapshot(context)
      val previousBatch = activeBatch.get()
      val previousPost = activePost.get()
      activeBatch.set(ConnectedDeviceNotificationBatch(context, config))
      activePost.remove()
      return try {
        block()
      } finally {
        if (previousBatch != null) activeBatch.set(previousBatch) else activeBatch.remove()
        if (previousPost != null) activePost.set(previousPost) else activePost.remove()
      }
    }

    internal fun <T> withPost(post: Post<*>, block: () -> T): T {
      val previousPost = activePost.get()
      activePost.set(post)
      return try {
        block()
      } finally {
        if (previousPost != null) activePost.set(previousPost) else activePost.remove()
      }
    }

    internal fun isCurrentBatchValid(): Boolean = activeBatch.get()?.config?.isCurrent() ?: true

    internal fun canPostNow(): Boolean {
      return isCurrentBatchValid() && ConnectedDeviceNotificationBridge.canPublish()
    }

    internal fun enabledChildren(conversations: List<NotificationConversation>): List<NotificationConversation> {
      return activeBatch.get()?.enabledChildren(conversations) ?: conversations
    }

    internal fun needsGrantRefresh(thread: ConversationId): Boolean {
      return CollieFlags.androidAuto && !NotificationActionGuard.hasLiveGrantFor(thread)
    }

    internal fun prepareConversation(input: NotificationConversation, shouldAlert: Boolean): NotificationConversation? {
      val batch = activeBatch.get() ?: return input
      if (!batch.config.isCurrent()) return null
      val post = batch.conversation(input, shouldAlert)
      val visible = post.content
      if (visible == null) {
        val notificationId = if (Build.VERSION.SDK_INT < 24) NotificationIds.MESSAGE_SUMMARY else input.notificationId
        postRestricted(batch.context, input.recipient, notificationId, post.reduced)
        return null
      }
      activePost.set(post)
      return visible
    }

    internal fun prepareSummary(input: NotificationState): NotificationState? {
      if (!CollieFlags.androidAuto) return input.takeUnless { it.messageCount == 0 }
      val batch = activeBatch.get() ?: return input.takeUnless { it.messageCount == 0 }
      if (!batch.config.isCurrent()) return null
      val hasNewAlerts = input.conversations.any { it.getAlertItem() != null }
      val post = batch.summary(input, hasNewAlerts)
      val visible = post.content
      if (visible == null) {
        postRestricted(batch.context, null, NotificationIds.MESSAGE_SUMMARY, post.reduced)
        return null
      }
      activePost.set(post)
      return visible
    }

    internal fun prepareBubble(recipient: Recipient, conversation: NotificationConversation): Boolean {
      if (!ConnectedDeviceNotificationBridge.canPublish()) return false
      val batch = activeBatch.get() ?: return true
      if (!batch.config.isCurrent()) return false
      val post = batch.conversation(conversation, shouldAlert = false, bubbleOnly = true)
      if (post.content == null) {
        postRestricted(batch.context, recipient, conversation.notificationId, post.reduced)
        return false
      }
      activePost.set(post)
      return true
    }

    /** Returns whether contact metadata may be shown, or null to skip/suppress the story failure. */
    internal fun prepareStoryFailure(thread: ConversationId, recipient: Recipient): Boolean? {
      if (!ConnectedDeviceNotificationBridge.canPublish()) return null
      val batch = activeBatch.get()
      if (batch != null && !batch.config.isCurrent()) return null
      val decision = if (CollieFlags.androidAuto && batch != null) {
        ConnectedDeviceNotificationBridge.evaluateUnreadReminder(batch.config.projectionState, thread.threadId, recipient)
      } else {
        null
      }
      if (decision?.suppressCompletely == true) return null
      activePost.set(
        Post<Unit>(
          localOnly = decision?.localOnly ?: false,
          markStoryFailure = CollieFlags.androidAuto
        )
      )
      return SignalStore.settings.messageNotificationsPrivacy.isDisplayContact && decision?.visibility?.showsSender != false
    }

    internal fun currentMarkReadToken(): String? = activePost.get()?.markReadToken

    internal fun currentReplyToken(): String? = activePost.get()?.replyToken

    internal fun finalizeNotification(builder: NotificationCompat.Builder): Notification {
      val post = activePost.get().also { activePost.remove() }
      if (post?.localOnly == true) {
        builder.setLocalOnly(true)
      }
      val notification = builder.build()
      if (post?.markStoryFailure == true) {
        notification.extras.putBoolean(ConnectedDeviceNotificationBridge.EXTRA_STORY_FAILURE, true)
      }
      return notification
    }

    private fun postRestricted(context: Context, recipient: Recipient?, id: Int, reduced: Notification?) {
      val manager = NotificationManagerCompat.from(context)
      if (reduced == null) {
        manager.cancel(id)
      } else {
        NotificationFactory.run { manager.safelyNotify(recipient, id, reduced) }
      }
    }
  }
}
