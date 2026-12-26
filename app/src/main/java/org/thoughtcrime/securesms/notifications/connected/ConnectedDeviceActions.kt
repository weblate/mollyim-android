/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.connected

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.annotation.WorkerThread
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.concurrent.SignalExecutors
import org.thoughtcrime.securesms.ScreenLockController
import org.thoughtcrime.securesms.database.MessageTable.MarkedMessageInfo
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.notifications.MarkReadReceiver
import org.thoughtcrime.securesms.notifications.NotificationCancellationHelper
import org.thoughtcrime.securesms.notifications.connected.ConnectedDeviceNotificationBridge.ConfigurationSnapshot
import org.thoughtcrime.securesms.notifications.connected.NotificationActionGuard.ActionGrant
import org.thoughtcrime.securesms.notifications.v2.ConversationId
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.service.KeyCachingService

/** Only the in-memory offer authorizes a notification action. Intent extras can narrow it. */
object ConnectedDeviceActions {

  @JvmStatic
  fun markRead(context: Context, intent: Intent, threads: List<ConversationId>, finisher: BroadcastReceiver.PendingResult) {
    SignalExecutors.BOUNDED.execute {
      try {
        if (!canAct()) return@execute
        val grant = grantFor(intent, NotificationActionKind.MARK_READ)
        val notifier = AppDependencies.messageNotifier
        if (grant != null) {
          // Share the provider query, but check for lock or revocation before each write.
          val config = ConnectedDeviceNotificationBridge.currentConfigurationSnapshot(context)
          val reads = mutableListOf<MarkedMessageInfo>()
          for (thread in threads) {
            if (!config.isCurrent()) break
            if (thread.groupStoryId != null || thread !in grant.conversationsToMessageIds) continue
            val recipient = SignalDatabase.threads.getRecipientForThreadId(thread.threadId) ?: continue
            val ids = authorizedIds(context, grant, thread, recipient, config, consume = true)
            if (ids.isEmpty()) continue
            notifier.removeStickyThread(thread)
            reads += SignalDatabase.threads.setReadByMessageIds(thread.threadId, ids)
          }
          NotificationActionGuard.consumeGrant(grant.token)
          if (reads.isNotEmpty()) {
            NotificationCancellationHelper.cancel(context, intent.getIntExtra(MarkReadReceiver.NOTIFICATION_ID_EXTRA, -1))
            // A linked read update would also clear older messages, reactions and votes.
            MarkReadReceiver.process(reads, false)
          }
        }
        notifier.updateNotification(context)
      } finally {
        finisher.finish()
      }
    }
  }

  /** Preflight before materializing long text. Recheck and consume only just before enqueue. */
  @JvmStatic
  @WorkerThread
  fun prepareReply(context: Context, intent: Intent, recipientId: RecipientId, groupStoryId: Long): Reply? {
    if (!canAct()) return null
    val grant = grantFor(intent, NotificationActionKind.REPLY) ?: return null
    val threadId = SignalDatabase.threads.getThreadIdFor(recipientId) ?: return null
    val thread = ConversationId(threadId, groupStoryId.takeUnless { it == Long.MIN_VALUE })
    if (thread !in grant.conversationsToMessageIds) return null
    val reply = Reply(grant, thread)
    return reply.takeIf { it.check(context, Recipient.resolved(recipientId), consume = false) }
  }

  class Reply internal constructor(private val grant: ActionGrant, private val thread: ConversationId) {
    private var approvedIds: List<Long> = emptyList()

    @WorkerThread
    internal fun check(context: Context, recipient: Recipient, consume: Boolean): Boolean {
      val config = ConnectedDeviceNotificationBridge.currentConfigurationSnapshot(context)
      val ids = authorizedIds(context, grant, thread, recipient, config, consume)
      if (consume) approvedIds = ids
      if (ids.isEmpty()) AppDependencies.messageNotifier.updateNotification(context)
      return ids.isNotEmpty()
    }

    @WorkerThread
    fun authorizeSend(context: Context, recipient: Recipient): Boolean = check(context, recipient, consume = true)

    @WorkerThread
    fun markReadAfterSend(context: Context, threadId: Long): List<MarkedMessageInfo> {
      val ids = ConnectedDeviceNotificationBridge.eligibleReadAfterReply(context, threadId, grant, approvedIds)
      return if (ids.isEmpty()) emptyList() else SignalDatabase.threads.setReadByMessageIds(threadId, ids)
    }
  }

  private fun canAct() = ConnectedDeviceNotificationBridge.canPublish() && !ScreenLockController.lockScreenAtStart

  private fun grantFor(intent: Intent, kind: NotificationActionKind): ActionGrant? {
    val token = intent.getStringExtra(ConnectedDeviceNotificationBridge.EXTRA_ACTION_TOKEN)
    return NotificationActionGuard.peekGrant(token)?.takeIf { it.kind == kind }
  }

  @WorkerThread
  private fun authorizedIds(
    context: Context,
    grant: ActionGrant,
    thread: ConversationId,
    recipient: Recipient,
    config: ConfigurationSnapshot,
    consume: Boolean
  ): List<Long> {
    val offered = grant.conversationsToMessageIds[thread] ?: return emptyList()
    if (!config.isCurrent()) return emptyList()
    val decision = ConnectedDeviceNotificationBridge.evaluateThreadForAction(context, thread, recipient, offered, config.projectionState)
    if (!config.isCurrent()) return emptyList()
    val result = if (consume) {
      NotificationActionGuard.validateAndConsume(grant.token, grant.kind, thread, KeyCachingService.isLocked(), ScreenLockController.lockScreenAtStart, decision)
    } else {
      NotificationActionGuard.validateWithoutConsuming(grant.token, grant.kind, thread, KeyCachingService.isLocked(), ScreenLockController.lockScreenAtStart, decision)
    }
    return (result as? ActionExecutionDecision.Allow)?.allowedMessageIds.orEmpty()
  }
}
