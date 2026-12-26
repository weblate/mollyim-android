/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.connected

import android.app.Notification
import android.content.Context
import android.os.Build
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.notifications.connected.ConnectedDeviceNotificationBridge.ConfigurationSnapshot
import org.thoughtcrime.securesms.notifications.v2.ConversationId
import org.thoughtcrime.securesms.notifications.v2.NotificationBuilder
import org.thoughtcrime.securesms.notifications.v2.NotificationConversation
import org.thoughtcrime.securesms.notifications.v2.NotificationState

/** A single notification update. A child and its summary use the same disclosure decision. */
internal class ConnectedDeviceNotificationBatch(private val context: Context, val config: ConfigurationSnapshot) {

  /** Null content means only the reduced notification may be posted. If both are null, cancel. */
  class Post<T>(
    val content: T? = null,
    val reduced: Notification? = null,
    val localOnly: Boolean = false,
    val markReadToken: String? = null,
    val replyToken: String? = null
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

    val ids = NotificationBuilder.displayedMessageIds(visible)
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
        .associate { it.thread to NotificationBuilder.displayedMessageIds(it) }
    } else {
      emptyMap()
    }
    val token = NotificationActionGuard.issueSummaryGrant(NotificationActionKind.MARK_READ, offers, config.policyRevision)
    return Post(input.copy(conversations = visible), localOnly = decision.localOnly, markReadToken = token)
  }
}
