/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.connected

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.graphics.Color
import android.os.Build
import androidx.annotation.WorkerThread
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.signal.core.util.PendingIntentFlags
import org.signal.core.util.ServiceUtil
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.ScreenLockController
import org.thoughtcrime.securesms.conversation.LocalDisappearingMessages
import org.thoughtcrime.securesms.database.ConnectedDeviceReadStore
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.AndroidAutoValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.NotificationCancellationHelper
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.NotificationIds
import org.thoughtcrime.securesms.notifications.v2.ConversationId
import org.thoughtcrime.securesms.notifications.v2.DefaultMessageNotifier
import org.thoughtcrime.securesms.notifications.v2.MessageNotification
import org.thoughtcrime.securesms.notifications.v2.NotificationConversation
import org.thoughtcrime.securesms.notifications.v2.NotificationPendingIntentHelper
import org.thoughtcrime.securesms.notifications.v2.NotificationState
import org.thoughtcrime.securesms.preferences.widgets.NotificationPrivacyPreference
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.recipients.RecipientUtil
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.util.ConversationUtil
import java.util.WeakHashMap

/**
 * Connects Android/Collie runtime state to [ConnectedDeviceNotificationPolicy] and builds
 * clean-room reduced notifications when exposure must be restricted.
 */
object ConnectedDeviceNotificationBridge {

  private const val TAG = "ConnectedDevice"

  const val EXTRA_ACTION_TOKEN = "collie_notification_action_token"
  const val EXTRA_STORY_FAILURE = "collie_story_delivery_failure"

  @JvmStatic
  fun canPublish(): Boolean {
    return !CollieFlags.androidAuto ||
      (!NotificationActionGuard.isAccountRevoked() && AndroidAutoValues.currentAccountIdentity() != null)
  }

  /** A replacement registration, even with the same ACI, needs fresh disclosure consent. */
  fun onAccountRegistrationChanged() {
    if (!CollieFlags.androidAuto) return
    NotificationActionGuard.invalidateAll()
    if (!SignalStore.isInitialized) return
    SignalStore.androidAuto.clearAccountDisclosureConsent()
    if (AppDependencies.isInitialized) removePublishedContent(AppDependencies.application)
  }

  /** The recovery owner has already authorized erasure. Revocation does not depend on cleanup. */
  fun onEraseAuthorized(context: Context) {
    if (!CollieFlags.androidAuto) return
    NotificationActionGuard.markAccountRevoked()
    try {
      removePublishedContent(context.applicationContext)
    } catch (e: RuntimeException) {
      // A shutting-down executor must never prevent authorized platform cleanup.
      Log.w(TAG, "Unable to schedule notification cleanup", e)
    }
  }

  private fun removePublishedContent(context: Context) {
    clearPublishedMessages(context)
    SignalExecutors.BOUNDED.execute {
      clearPublishedMessages(context)
      try {
        ConversationUtil.clearAllShortcuts(context)
      } catch (e: RuntimeException) {
        Log.w(TAG, "Unable to clear conversation shortcuts", e)
      }
    }
  }

  private val previousNotifierConfigs = WeakHashMap<Any, ConfigurationSnapshot>()

  data class NotifierUpdate(
    val config: ConfigurationSnapshot,
    val changed: Boolean
  )

  data class UnreadReminderPlan(
    val configuration: ConfigurationSnapshot,
    val hideAuthors: Boolean,
    val localOnly: Boolean
  )

  @JvmStatic
  fun onPassphraseLock() {
    if (CollieFlags.androidAuto) {
      NotificationActionGuard.onLock()
    }
  }

  /** Called when a chat's local disappearing timer changes so notifications and shortcuts recheck. */
  fun onLocalExpireTimerChanged() {
    if (CollieFlags.androidAuto && SignalStore.androidAuto.excludeDisappearing) {
      AndroidAutoValues.bumpPolicyRevision()
      AppDependencies.messageNotifier.updateNotification(AppDependencies.application)
      ConversationUtil.refreshRecipientShortcuts()
    }
  }

  /**
   * Tracks per-notifier configuration transitions, clears standalone notifications when privacy
   * tightens or starts restricted, and retires active grants on lock/revocation/change.
   */
  @WorkerThread
  fun beginNotifierUpdate(
    owner: Any,
    context: Context,
    currentLockStatus: Boolean,
    currentPrivacyPreference: NotificationPrivacyPreference,
    currentScreenLockState: Boolean
  ): NotifierUpdate {
    val current = currentConfigurationSnapshot(context)
    val previous = synchronized(previousNotifierConfigs) { previousNotifierConfigs[owner] }
    // Independent reminders and story failures are outside the message group rebuilt below.
    // On a cold start also remove any old ones if the current policy can hide their sender.
    if (CollieFlags.androidAuto && current != previous &&
      (previous != null || current.projectionState.requiresConnectedRestriction ||
        currentScreenLockState || !currentPrivacyPreference.isDisplayContact || SignalStore.androidAuto.alwaysWithholdExcluded)
    ) {
      clearPublishedMessages(context, includeGroup = false, includeDeliveryFailures = false)
    }
    val changed = previous != null && current != previous
    if (currentLockStatus || currentScreenLockState || current.accountRevoked || changed) {
      NotificationActionGuard.invalidateAll()
    }
    synchronized(previousNotifierConfigs) {
      previousNotifierConfigs[owner] = current
    }
    return NotifierUpdate(current, changed)
  }

  /** On passphrase lock or revocation, clear standalone posts as well before process shutdown. */
  fun cancelAllOnClear(context: Context) {
    if (CollieFlags.androidAuto && (KeyCachingService.isLocked() || !canPublish())) {
      NotificationActionGuard.invalidateAll()
      // Preserve neutral verification prompts on temporary passphrase lock; sweep all failure ranges on revocation.
      clearPublishedMessages(context, includeDeliveryFailures = !canPublish())
    } else {
      NotificationCancellationHelper.cancelAllMessageNotifications(context)
    }
  }

  /** Returns null when the unread reminder must be skipped or suppressed completely. */
  @WorkerThread
  fun prepareUnreadReminder(context: Context, threadId: Long, recipient: Recipient): UnreadReminderPlan? {
    val configuration = currentConfigurationSnapshot(context)
    if (!configuration.isCurrent()) return null
    val decision = if (CollieFlags.androidAuto) {
      evaluateUnreadReminder(configuration.projectionState, threadId, recipient)
    } else {
      null
    }
    if (decision?.suppressCompletely == true) {
      ServiceUtil.getNotificationManager(context).cancel(NotificationIds.getNotificationIdForUnreadReminder(threadId))
      return null
    }
    val hideAuthors = decision != null && decision.policyApplied && !decision.visibility.showsSender
    return UnreadReminderPlan(configuration, hideAuthors, decision?.localOnly == true)
  }

  fun publishUnreadReminder(
    notificationId: Int,
    builder: NotificationCompat.Builder,
    plan: UnreadReminderPlan,
    manager: NotificationManager
  ): Boolean {
    builder.setLocalOnly(plan.localOnly)
    val notification = builder.build()
    if (!plan.configuration.isCurrent()) return false
    manager.notify(notificationId, notification)
    if (!plan.configuration.isCurrent()) manager.cancel(notificationId)
    return true
  }

  /** A rate-limited refresh can lag the lock by seconds. Do not query the provider or database here. */
  internal fun onScreenLock() {
    if (!CollieFlags.androidAuto) return
    NotificationActionGuard.onLock()
    if (AppDependencies.isInitialized) {
      // Even name-only standalone alerts can identify the sender. During projection remove
      // the old group as well, before the notifier rebuilds it with the locked policy.
      clearPublishedMessages(
        AppDependencies.application,
        includeGroup = CarProjectionDetector.state.value.requiresConnectedRestriction,
        includeDeliveryFailures = false
      )
    }
  }

  /** Drop bubbles too. Ordinary conversation cancellation can keep a bubble and query its thread. */
  fun clearPublishedMessages(context: Context, includeGroup: Boolean = true, includeDeliveryFailures: Boolean = true) {
    try {
      val manager = ServiceUtil.getNotificationManager(context)
      for (posted in manager.activeNotifications) {
        // Both failure ID ranges also carry neutral verification prompts. Only the marker
        // identifies a story failure that may include a sender name or avatar.
        val reminderOrStory = posted.id in NotificationIds.UNREAD_REMINDER until NotificationIds.STORY_THREAD ||
          posted.notification.extras?.getBoolean(EXTRA_STORY_FAILURE) == true
        val message = includeGroup && posted.notification.group == DefaultMessageNotifier.NOTIFICATION_GROUP
        val failure = includeDeliveryFailures && (posted.id in NotificationIds.MESSAGE_DELIVERY_FAILURE until NotificationIds.UNREAD_REMINDER ||
          posted.id >= NotificationIds.STORY_MESSAGE_DELIVERY_FAILURE)
        if (reminderOrStory || message || failure) {
          manager.cancel(posted.tag, posted.id)
        }
      }
    } catch (e: RuntimeException) {
      Log.w(TAG, "Unable to clear posted message notifications", e)
    }
  }

  data class ConfigurationSnapshot(
    val projectionState: ProjectionState,
    val policyRevision: Long,
    val accountRevoked: Boolean,
    val screenLocked: Boolean = false,
    val privacy: NotificationPrivacyPreference? = null,
    val linked: Boolean = false
  ) {
    fun isCurrent(): Boolean {
      return !CollieFlags.androidAuto || (!accountRevoked && canPublish() &&
        policyRevision == AndroidAutoValues.policyRevision &&
        projectionState == CarProjectionDetector.state.value &&
        screenLocked == ScreenLockController.lockScreenAtStart &&
        privacy == SignalStore.settings.messageNotificationsPrivacy && linked == SignalStore.account.isMultiDevice)
    }
  }

  @WorkerThread
  @JvmStatic
  fun currentConfigurationSnapshot(context: Context): ConfigurationSnapshot {
    if (!CollieFlags.androidAuto) {
      return ConfigurationSnapshot(
        projectionState = ProjectionState.UNAVAILABLE,
        policyRevision = 0L,
        accountRevoked = false
      )
    }

    if (!canPublish()) return ConfigurationSnapshot(ProjectionState.INDETERMINATE, AndroidAutoValues.policyRevision, accountRevoked = true)
    CarProjectionDetector.ensureObserving(context)
    val projection = CarProjectionDetector.queryState(context)
    if (!canPublish()) return ConfigurationSnapshot(projection, AndroidAutoValues.policyRevision, accountRevoked = true)
    return ConfigurationSnapshot(
      projectionState = projection,
      policyRevision = AndroidAutoValues.policyRevision,
      accountRevoked = false,
      screenLocked = ScreenLockController.lockScreenAtStart,
      privacy = SignalStore.settings.messageNotificationsPrivacy,
      linked = SignalStore.account.isMultiDevice
    )
  }

  @WorkerThread
  internal fun messagePolicy(record: MessageRecord, canReply: Boolean): MessagePolicyContext {
    val quote = (record as? MmsMessageRecord)?.quote
    val original = quote?.takeUnless { it.isOriginalMissing }?.let { SignalDatabase.messages.getMessageFor(it.id, it.author) }
    return MessagePolicyContext(
      id = record.id,
      isDisappearingMessage = record.effectiveExpiresIn > 0 || (original?.effectiveExpiresIn ?: 0L) > 0,
      hasDisappearingExpiry = record.effectiveExpireStarted > 0 || (original?.effectiveExpireStarted ?: 0L) > 0,
      isViewOnce = record.isViewOnce || original?.isViewOnce == true,
      isEphemeralEvent = record.isExpirationTimerUpdate || original?.isExpirationTimerUpdate == true,
      hasQuotedSensitiveContent = quote != null && (original == null || original.isRemoteDelete),
      canReply = canReply
    )
  }

  @WorkerThread
  @JvmStatic
  fun evaluateConversation(
    context: Context,
    conversation: NotificationConversation,
    projectionState: ProjectionState = CarProjectionDetector.queryState(context)
  ): ConversationExposureDecision {
    return evaluate(
      projectionState,
      buildConversationContext(conversation.thread, conversation.recipient),
      conversation.notificationItems.map { it.toPolicyContext(context) }
    )
  }

  @WorkerThread
  fun evaluateThreadForAction(
    context: Context,
    conversationId: ConversationId,
    recipient: Recipient,
    messageIds: List<Long>,
    projection: ProjectionState = CarProjectionDetector.queryState(context)
  ): ConversationExposureDecision {
    val messages = messageIds.mapNotNull { id ->
      val record = SignalDatabase.messages.getMessageRecordOrNull(id) ?: return@mapNotNull null
      if (record.isRemoteDelete || !record.isLatestRevision || ConversationId.fromMessageRecord(record) != conversationId) {
        return@mapNotNull null
      }
      MessageNotification(recipient, record)
    }
    val decision = evaluate(projection, buildConversationContext(conversationId, recipient), messages.map { it.toPolicyContext(context) })
    if (CollieFlags.androidAuto && messages.isNotEmpty() && !isChannelEnabled(context, NotificationConversation(recipient, conversationId, messages).getChannelId())) {
      return decision.copy(allowMarkAsRead = false, allowReply = false)
    }
    return if (decision.allowReply && !canReplyToOffer(decision, decision.eligibleItemIds)) decision.copy(allowReply = false) else decision
  }

  @WorkerThread
  internal fun canReplyToOffer(decision: ConversationExposureDecision, offeredIds: List<Long>): Boolean {
    return decision.allowReply && offeredIds.isNotEmpty() &&
      (!decision.requireCompleteReplyOffer || !ConnectedDeviceReadStore.hasUnreadOutsideOffer(decision.threadId, offeredIds))
  }

  /** Android silently drops blocked children. Their content and actions must stay out of a summary. */
  @WorkerThread
  internal fun isChannelEnabled(context: Context, channelId: String): Boolean {
    if (Build.VERSION.SDK_INT < 26) return true
    val manager = ServiceUtil.getNotificationManager(context)
    val channel = manager.getNotificationChannel(channelId) ?: return false
    if (channel.importance == NotificationManager.IMPORTANCE_NONE) return false
    val group = channel.group ?: return true
    return Build.VERSION.SDK_INT < 28 || manager.getNotificationChannelGroup(group)?.isBlocked != true
  }

  internal data class AuthorizedRead(
    val ids: List<Long>,
    val configuration: ConfigurationSnapshot
  )

  /** Sending can take time. Recheck the separate read, including phone privacy and changed messages. */
  @WorkerThread
  fun eligibleReadAfterReply(
    context: Context,
    threadId: Long,
    grant: NotificationActionGuard.ActionGrant?,
    approvedIds: List<Long>
  ): List<Long> = authorizeReadAfterReply(context, threadId, grant, approvedIds)?.ids.orEmpty()

  @WorkerThread
  internal fun authorizeReadAfterReply(
    context: Context,
    threadId: Long,
    grant: NotificationActionGuard.ActionGrant?,
    approvedIds: List<Long>
  ): AuthorizedRead? {
    if (grant == null || grant.kind != NotificationActionKind.REPLY || approvedIds.isEmpty()) return null
    val conversationId = ConversationId.forConversation(threadId)
    val offered = grant.conversationsToMessageIds[conversationId] ?: return null
    fun current() = canPublish() && !KeyCachingService.isLocked() && !ScreenLockController.lockScreenAtStart &&
      grant.policyRevision == AndroidAutoValues.policyRevision && grant.accountIdentity == AndroidAutoValues.currentAccountIdentity()

    if (!current()) return null
    val recipient = SignalDatabase.threads.getRecipientForThreadId(threadId) ?: return null
    val configuration = currentConfigurationSnapshot(context)
    if (!configuration.isCurrent()) return null
    val decision = evaluateThreadForAction(context, conversationId, recipient, approvedIds, configuration.projectionState)
    if (!decision.allowMarkAsRead || !configuration.isCurrent() || !current()) return null
    val eligible = approvedIds.filter { it in offered && it in decision.eligibleItemIds }
    return if (eligible.isEmpty()) null else AuthorizedRead(eligible, configuration)
  }

  private fun evaluate(
    projection: ProjectionState,
    conversation: ConversationPolicyContext,
    items: List<MessagePolicyContext>,
    settings: ConnectedDevicePolicySettings = if (CollieFlags.androidAuto) SignalStore.androidAuto.snapshot() else ConnectedDevicePolicySettings()
  ): ConversationExposureDecision {
    return ConnectedDeviceNotificationPolicy.evaluateConversation(
      flagEnabled = CollieFlags.androidAuto,
      projectionState = projection,
      passphraseLocked = KeyCachingService.isLocked(),
      screenLocked = ScreenLockController.lockScreenAtStart,
      globalPrivacy = SignalStore.settings.messageNotificationsPrivacy.toGlobalPrivacy(),
      settings = settings,
      accountRevoked = !canPublish(),
      conversation = conversation,
      items = items
    )
  }

  @WorkerThread
  @JvmStatic
  fun evaluateUnreadReminder(
    projection: ProjectionState,
    threadId: Long,
    recipient: Recipient
  ): ConversationExposureDecision {
    val convContext = buildConversationContext(
      conversationId = ConversationId.forConversation(threadId),
      recipient = recipient
    )
    val settings = SignalStore.androidAuto.snapshot()
    val hasUnreadSensitive = ConnectedDeviceReadStore.hasUnreadExcludedMessage(
      threadId, settings.excludeDisappearing, settings.excludeViewOnce
    )
    val placeholder = MessagePolicyContext(
      id = -threadId,
      isEphemeralEvent = hasUnreadSensitive,
      canReply = false
    )
    return evaluate(projection, convContext, listOf(placeholder), settings)
  }

  /**
   * Clean-room builder for reduced conversation notifications (`NONE` or `SENDER_ONLY`).
   * Starts from an empty [NotificationCompat.Builder] so no MessagingStyle, People, shortcutId,
   * locusId, bubble metadata, avatar, ticker preview, or reply/wearable actions can leak.
   * Preserves the conversation's channel so muted per-chat channels never alert via the default channel.
   */
  @JvmStatic
  fun buildReducedConversationNotification(
    context: Context,
    conversation: NotificationConversation,
    decision: ConversationExposureDecision,
    shouldAlert: Boolean
  ): Notification {
    val channelId = conversation.getChannelId()
    val effectiveShouldAlert = shouldAlert && !conversation.recipient.isMuted

    val title: CharSequence = when (decision.visibility) {
      VisibleFields.SENDER_ONLY -> conversation.getContentTitle(context)
      else -> context.getString(R.string.app_name)
    }

    val contentText: CharSequence = context.getString(R.string.SingleRecipientNotificationBuilder_new_message)
    val contentIntent: PendingIntent? = if (decision.visibility == VisibleFields.NONE) {
      NotificationPendingIntentHelper.getActivity(context, 0, MainActivity.clearTop(context), PendingIntentFlags.mutable())
    } else {
      conversation.getPendingIntent(context)
    }

    val builder = NotificationCompat.Builder(context, channelId)
      .setSmallIcon(R.drawable.ic_notification)
      .setColor(ContextCompat.getColor(context, R.color.notification_background_ultramarine))
      .setCategory(NotificationCompat.CATEGORY_MESSAGE)
      .setGroup(DefaultMessageNotifier.NOTIFICATION_GROUP)
      .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
      .setContentTitle(title)
      .setContentText(contentText)
      .setContentIntent(contentIntent)
      .setDeleteIntent(conversation.getDeleteIntent(context))
      .setSortKey(conversation.sortKey.toString())
      .setWhen(conversation.getWhen())
      .setOnlyAlertOnce(!effectiveShouldAlert)
      .setSilent(!effectiveShouldAlert)
      .setLocalOnly(decision.localOnly)
      .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
      .setPriority(SignalStore.settings.messageNotificationPriority)

    applyLights(builder)
    return builder.build()
  }

  /**
   * Clean-room builder for reduced summary notifications so excluded threads never leak into
   * summary sender text, ticker, counts, or "Mark all as read".
   */
  @JvmStatic
  fun buildReducedSummaryNotification(
    context: Context,
    state: NotificationState,
    decision: SummaryExposureDecision,
    hasNewAlerts: Boolean
  ): Notification {
    val builder = NotificationCompat.Builder(context, NotificationChannels.getInstance().messagesChannel)
      .setSmallIcon(R.drawable.ic_notification)
      .setColor(ContextCompat.getColor(context, R.color.notification_background_ultramarine))
      .setCategory(NotificationCompat.CATEGORY_MESSAGE)
      .setGroup(DefaultMessageNotifier.NOTIFICATION_GROUP)
      .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
      .setGroupSummary(true)
      .setContentTitle(context.getString(R.string.app_name))
      .setContentText(context.getString(R.string.SingleRecipientNotificationBuilder_new_message))
      .setContentIntent(NotificationPendingIntentHelper.getActivity(context, 0, MainActivity.clearTop(context), PendingIntentFlags.mutable()))
      .setDeleteIntent(state.getDeleteIntent(context))
      .setOnlyAlertOnce(!hasNewAlerts)
      .setSilent(!hasNewAlerts)
      .setLocalOnly(decision.localOnly)
      .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
      .setPriority(SignalStore.settings.messageNotificationPriority)

    state.mostRecentNotification?.timestamp?.takeIf { it != 0L }?.let { builder.setWhen(it) }
    applyLights(builder)
    return builder.build()
  }

  /**
   * Used by [org.thoughtcrime.securesms.util.ConversationUtil] when publishing dynamic shortcuts
   * on devices without a passphrase lock. Preserves existing passphrase suppression separately.
   */
  @WorkerThread
  @JvmStatic
  fun shouldExcludeShortcut(recipient: Recipient): Boolean {
    if (!CollieFlags.androidAuto) return false
    if (!canPublish()) {
      return true
    }
    val settings = SignalStore.androidAuto.snapshot()
    if (recipient.isBlocked) return true
    if (settings.excludeArchived && SignalDatabase.threads.isArchived(recipient.id)) return true
    if (settings.excludeDisappearing && effectiveTimerSeconds(recipient) > 0) return true
    if (settings.excludeMessageRequests) {
      val threadId = SignalDatabase.threads.getThreadIdFor(recipient.id)
      if (threadId != null && !RecipientUtil.isMessageRequestAccepted(threadId)) {
        return true
      }
    }
    return false
  }

  private fun effectiveTimerSeconds(recipient: Recipient): Int {
    return LocalDisappearingMessages.effectiveTimerSeconds(
      recipient.expiresInSeconds,
      SignalStore.settings.getLocalExpireTimerOverride(recipient.id.toLong())
    )
  }

  private fun buildConversationContext(
    conversationId: ConversationId,
    recipient: Recipient
  ): ConversationPolicyContext {
    val isArchived = SignalDatabase.threads.isArchived(recipient.id)
    val isMessageRequestUnaccepted = !RecipientUtil.isMessageRequestAccepted(conversationId.threadId)
    val isAnnouncementNonAdmin = if (recipient.isPushV2Group) {
      val group = SignalDatabase.groups.getGroup(recipient.requireGroupId())
      group.isPresent && group.get().isAnnouncementGroup && !group.get().isAdmin(Recipient.self())
    } else {
      false
    }

    return ConversationPolicyContext(
      threadId = conversationId.threadId,
      isArchived = isArchived,
      isMessageRequestUnaccepted = isMessageRequestUnaccepted,
      isBlocked = recipient.isBlocked,
      isPushV1Group = recipient.isPushV1Group,
      isAnnouncementNonAdmin = isAnnouncementNonAdmin,
      isGroupStory = conversationId.groupStoryId != null,
      chatDisappearingTimerSeconds = effectiveTimerSeconds(recipient)
    )
  }

  private fun applyLights(builder: NotificationCompat.Builder) {
    if (Build.VERSION.SDK_INT >= 26) return
    val ledColor: String = SignalStore.settings.messageLedColor
    if (ledColor != "none") {
      var blinkPattern = SignalStore.settings.messageLedBlinkPattern
      if (blinkPattern == "custom") {
        blinkPattern = SignalStore.settings.messageLedBlinkPatternCustom
      }
      val parts = blinkPattern.split(",")
      if (parts.size == 2) {
        builder.setLights(Color.parseColor(ledColor), parts[0].toInt(), parts[1].toInt())
      }
    }
  }

  private fun NotificationPrivacyPreference.toGlobalPrivacy(): GlobalNotificationPrivacy {
    return when {
      isDisplayContact && isDisplayMessage -> GlobalNotificationPrivacy.ALL
      isDisplayMessageOnly -> GlobalNotificationPrivacy.MESSAGE_ONLY
      isDisplayContact -> GlobalNotificationPrivacy.CONTACT_ONLY
      else -> GlobalNotificationPrivacy.NOTHING
    }
  }
}
