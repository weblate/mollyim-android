/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.connected

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.WorkerThread
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.PendingIntentFlags
import org.signal.core.util.concurrent.SignalExecutors
import org.thoughtcrime.securesms.ScreenLockController
import org.thoughtcrime.securesms.database.ConnectedDeviceReadStore
import org.thoughtcrime.securesms.database.MessageTable.MarkedMessageInfo
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.notifications.MarkReadReceiver
import org.thoughtcrime.securesms.notifications.NotificationCancellationHelper
import org.thoughtcrime.securesms.notifications.NotificationIds
import org.thoughtcrime.securesms.notifications.RemoteReplyReceiver
import org.thoughtcrime.securesms.notifications.ReplyMethod
import org.thoughtcrime.securesms.notifications.connected.ConnectedDeviceNotificationBridge.ConfigurationSnapshot
import org.thoughtcrime.securesms.notifications.connected.NotificationActionGuard.ActionGrant
import org.thoughtcrime.securesms.notifications.v2.ConversationId
import org.thoughtcrime.securesms.notifications.v2.NotificationConversation
import org.thoughtcrime.securesms.notifications.v2.NotificationPendingIntentHelper
import org.thoughtcrime.securesms.notifications.v2.NotificationState
import org.thoughtcrime.securesms.notifications.v2.makeUniqueToPreventMerging
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.service.KeyCachingService
import java.util.UUID

/** Only the in-memory offer authorizes a notification action. Intent extras can narrow it. */
object ConnectedDeviceActions {

  /** Intent extras do not distinguish PendingIntents. Never update an earlier offer in place. */
  private fun Intent.bindActionGrant(token: String?): Intent {
    if (token == null) return makeUniqueToPreventMerging()
    putExtra(ConnectedDeviceNotificationBridge.EXTRA_ACTION_TOKEN, token)
    return setData(Uri.fromParts("collie-action", UUID.randomUUID().toString(), null))
  }

  internal fun canAddReplyAction(upstreamCanReply: Boolean): Boolean {
    return upstreamCanReply && (!CollieFlags.androidAuto || ConnectedDeviceNotificationBatch.currentReplyToken() != null)
  }

  internal fun markAsReadPendingIntent(
    context: Context,
    conversation: NotificationConversation,
    actionToken: String? = ConnectedDeviceNotificationBatch.currentMarkReadToken()
  ): PendingIntent? {
    if (!CollieFlags.androidAuto) return conversation.getMarkAsReadIntent(context)
    val token = actionToken ?: return null
    val intent = Intent(context, MarkReadReceiver::class.java)
      .setAction(MarkReadReceiver.CLEAR_ACTION)
      .putParcelableArrayListExtra(MarkReadReceiver.THREADS_EXTRA, arrayListOf(conversation.mostRecentNotification.thread))
      .putExtra(MarkReadReceiver.NOTIFICATION_ID_EXTRA, conversation.notificationId)
      .bindActionGrant(token)
    return NotificationPendingIntentHelper.getBroadcast(
      context,
      (conversation.thread.threadId * 2).toInt(),
      intent,
      PendingIntentFlags.immutable()
    )
  }

  internal fun remoteReplyPendingIntent(
    context: Context,
    conversation: NotificationConversation,
    replyMethod: ReplyMethod,
    actionToken: String? = ConnectedDeviceNotificationBatch.currentReplyToken()
  ): PendingIntent? {
    if (!CollieFlags.androidAuto) return conversation.getRemoteReplyIntent(context, replyMethod)
    val token = actionToken ?: return null
    val intent = Intent(context, RemoteReplyReceiver::class.java)
      .setAction(RemoteReplyReceiver.REPLY_ACTION)
      .putExtra(RemoteReplyReceiver.RECIPIENT_EXTRA, conversation.recipient.id)
      .putExtra(RemoteReplyReceiver.REPLY_METHOD, replyMethod)
      .putExtra(RemoteReplyReceiver.EARLIEST_TIMESTAMP, conversation.notificationItems.first().timestamp)
      .putExtra(RemoteReplyReceiver.GROUP_STORY_ID_EXTRA, conversation.notificationItems.first().thread.groupStoryId ?: Long.MIN_VALUE)
      .bindActionGrant(token)
    return NotificationPendingIntentHelper.getBroadcast(
      context,
      (conversation.thread.threadId * 2).toInt() + 1,
      intent,
      PendingIntentFlags.mutable()
    )
  }

  internal fun summaryMarkAsReadPendingIntent(
    context: Context,
    state: NotificationState,
    actionToken: String? = ConnectedDeviceNotificationBatch.currentMarkReadToken()
  ): PendingIntent? {
    if (!CollieFlags.androidAuto) return state.getMarkAsReadIntent(context)
    val token = actionToken ?: return null
    val intent = Intent(context, MarkReadReceiver::class.java)
      .setAction(MarkReadReceiver.CLEAR_ACTION)
      .putParcelableArrayListExtra(MarkReadReceiver.THREADS_EXTRA, ArrayList(state.conversations.map { it.thread }))
      .putExtra(MarkReadReceiver.NOTIFICATION_ID_EXTRA, NotificationIds.MESSAGE_SUMMARY)
      .bindActionGrant(token)
    return NotificationPendingIntentHelper.getBroadcast(
      context,
      0,
      intent,
      PendingIntentFlags.immutable()
    )
  }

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
            reads += ConnectedDeviceReadStore.setReadByMessageIds(thread.threadId, ids) { canAct() && config.isCurrent() }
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
      val authorized = ConnectedDeviceNotificationBridge.authorizeReadAfterReply(context, threadId, grant, approvedIds) ?: return emptyList()
      return ConnectedDeviceReadStore.setReadByMessageIds(threadId, authorized.ids) {
        canAct() && authorized.configuration.isCurrent() &&
          grant.policyRevision == org.thoughtcrime.securesms.keyvalue.AndroidAutoValues.policyRevision &&
          grant.accountIdentity == org.thoughtcrime.securesms.keyvalue.AndroidAutoValues.currentAccountIdentity()
      }
    }
  }

  private fun canAct() = ConnectedDeviceNotificationBridge.canPublish() && !KeyCachingService.isLocked() && !ScreenLockController.lockScreenAtStart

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
