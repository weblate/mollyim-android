/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.connected

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.ServiceUtil
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.ScreenLockController
import org.thoughtcrime.securesms.database.ConnectedDeviceReadStore
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.ThreadTable
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.AndroidAutoValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.notifications.MarkReadReceiver
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.NotificationIds
import org.thoughtcrime.securesms.notifications.v2.ConversationId
import org.thoughtcrime.securesms.notifications.v2.DefaultMessageNotifier
import org.thoughtcrime.securesms.notifications.v2.MessageNotification
import org.thoughtcrime.securesms.notifications.v2.NotificationBuilder
import org.thoughtcrime.securesms.notifications.v2.NotificationConversation
import org.thoughtcrime.securesms.notifications.v2.NotificationFactory
import org.thoughtcrime.securesms.notifications.v2.NotificationState
import org.thoughtcrime.securesms.preferences.widgets.NotificationPrivacyPreference
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.thoughtcrime.securesms.util.BubbleUtil
import org.thoughtcrime.securesms.util.ConversationUtil

@RunWith(AndroidJUnit4::class)
class ConnectedDeviceMessageTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 2, networkEnabled = false)

  private val author get() = harness.others.first()
  private val recipient get() = Recipient.resolved(author)
  private val ids = mutableListOf<Long>()
  private var threadId = -1L
  private val conversationId get() = ConversationId.forConversation(threadId)
  private val timestamp = System.currentTimeMillis() - 10_000

  @Before
  fun prepare() {
    NotificationActionGuard.resetForTesting()
    SignalDatabase.recipients.setProfileSharing(author, true)
    threadId = SignalDatabase.threads.getOrCreateThreadIdFor(recipient)
    SignalStore.settings.messageNotificationsPrivacy = NotificationPrivacyPreference("all")
    SignalStore.androidAuto.connectedMode = ConnectedDeviceExposureMode.NAME_AND_MESSAGE
    SignalStore.androidAuto.accountDisclosureConsent = true
    SignalStore.androidAuto.excludeMessageRequests = false
    CarProjectionDetector.setStateOverrideForTesting(ProjectionState.CONNECTED)
  }

  @After
  fun cleanUp() {
    CarProjectionDetector.setStateOverrideForTesting(null)
    NotificationActionGuard.resetForTesting()
    ConversationUtil.removeLongLivedShortcuts(harness.context, listOf(author))
    SignalStore.settings.setLocalExpireTimerOverride(author.toLong(), 0)
    SignalStore.androidAuto.clearAccountDisclosureConsent()
    SignalStore.androidAuto.connectedMode = ConnectedDeviceExposureMode.HIDE_DETAILS
    SignalStore.androidAuto.excludeMessageRequests = true
    ids.forEach { SignalDatabase.messages.deleteMessage(it) }
  }

  private fun insert(sharedTimer: Long = 0, sender: RecipientId = author, thread: Long = threadId): Long {
    val time = timestamp + ids.size
    val incoming = IncomingMessage(
      type = MessageType.NORMAL,
      from = sender,
      sentTimeMillis = time,
      serverTimeMillis = time,
      receivedTimeMillis = time,
      body = "Test message ${ids.size}",
      expiresIn = sharedTimer
    )
    return SignalDatabase.messages.insertMessageInbox(incoming, thread).get().messageId.also { ids += it }
  }

  private fun record(id: Long) = SignalDatabase.messages.getMessageRecord(id) as MmsMessageRecord

  @Test
  fun localOnlyTimerStillRestrictsAnOlderMessageAfterTheChatTimerIsOff() {
    SignalStore.settings.setLocalExpireTimerOverride(author.toLong(), 300)
    val local = insert()
    SignalStore.settings.setLocalExpireTimerOverride(author.toLong(), 0)
    val plain = insert()
    assertEquals(0L, record(local).expiresIn)
    assertEquals(if (CollieFlags.localDisappearingMessages) 300_000L else 0L, record(local).localExpiresIn)
    val conversation = NotificationConversation(
      recipient, conversationId, listOf(local, plain).map { MessageNotification(recipient, record(it), true) }
    )
    val posting = ConnectedDeviceNotificationBridge.evaluateConversation(harness.context, conversation)
    val execution = ConnectedDeviceNotificationBridge.evaluateThreadForAction(harness.context, conversationId, recipient, listOf(local, plain))
    val restricted = CollieFlags.androidAuto && CollieFlags.localDisappearingMessages
    val expected = if (restricted) listOf(plain) else listOf(local, plain)
    assertEquals(expected, posting.eligibleItemIds)
    assertEquals(expected, execution.eligibleItemIds)
    assertEquals(restricted, posting.localOnly)
    assertEquals(CollieFlags.localDisappearingMessages, ConnectedDeviceReadStore.hasUnreadExcludedMessage(threadId, disappearing = true, viewOnce = false))
    assertFalse(ConnectedDeviceReadStore.hasUnreadExcludedMessage(threadId, disappearing = false, viewOnce = true))
    assertTrue(ConnectedDeviceReadStore.hasUnreadOutsideOffer(threadId, listOf(plain)))
    assertFalse(ConnectedDeviceReadStore.hasUnreadOutsideOffer(threadId, listOf(local, plain)))
  }

  @Test
  fun relockingRetiresTheGrantAndRegistrationChangeAlsoClearsConsent() {
    val id = insert()
    fun grant() = requireNotNull(NotificationActionGuard.issueSingleConversationGrant(NotificationActionKind.REPLY, conversationId, listOf(id)))
    assertTrue(SignalStore.androidAuto.accountDisclosureConsent)
    val oldReply = grant()
    val previousRevision = AndroidAutoValues.policyRevision
    val wasLocked = ScreenLockController.lockScreenAtStart
    try {
      ScreenLockController.lockScreenAtStart = true
    } finally {
      ScreenLockController.lockScreenAtStart = wasLocked
    }
    assertEquals(!CollieFlags.androidAuto, NotificationActionGuard.peekGrant(oldReply) != null)
    assertEquals(CollieFlags.androidAuto, previousRevision != AndroidAutoValues.policyRevision)
    assertTrue(SignalStore.androidAuto.accountDisclosureConsent)
    val newReply = grant()
    SignalStore.account.setRegistered(true, isAciChanged = true)
    assertEquals(!CollieFlags.androidAuto, NotificationActionGuard.peekGrant(newReply) != null)
    assertEquals(!CollieFlags.androidAuto, SignalStore.androidAuto.accountDisclosureConsent)
  }

  @Test
  fun authorizedEraseStopsPublicationAndRetiresActionsWithoutCallingThePlatformEraser() {
    val reply = requireNotNull(NotificationActionGuard.issueSingleConversationGrant(NotificationActionKind.REPLY, conversationId, listOf(insert())))
    assertTrue(ConnectedDeviceNotificationBridge.canPublish())
    ConnectedDeviceNotificationBridge.onEraseAuthorized(harness.context)
    assertEquals(!CollieFlags.androidAuto, ConnectedDeviceNotificationBridge.canPublish())
    assertEquals(!CollieFlags.androidAuto, NotificationActionGuard.peekGrant(reply) != null)
    assertEquals(CollieFlags.androidAuto, ConnectedDeviceNotificationBridge.shouldExcludeShortcut(recipient))
  }

  @Test
  @SdkSuppress(minSdkVersion = 33)
  fun lockingWithNameOnlyClearsPrivatePostsButKeepsCallsAndVerification() {
    val context = harness.context
    InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
    val manager = ServiceUtil.getNotificationManager(context)
    val reminder = NotificationIds.getNotificationIdForUnreadReminder(threadId)
    val story = NotificationIds.getNotificationIdForMessageDeliveryFailed(conversationId)
    val verification = setOf(
      NotificationIds.getNotificationIdForMessageDeliveryFailed(ConversationId.forConversation(threadId + 1)),
      NotificationIds.getNotificationIdForMessageDeliveryFailed(ConversationId(threadId, groupStoryId = 42L))
    )
    val message = NotificationIds.getNotificationIdForThread(conversationId)
    val keep = verification + NotificationIds.WEBRTC_CALL_RINGING
    val testIds = keep + setOf(reminder, story, message)
    val tag = "test-connected-privacy"
    fun posted() = manager.activeNotifications.filter { it.tag == tag }.map { it.id }.toSet()
    val wasAutoLock = ScreenLockController.autoLock
    val wasLocked = ScreenLockController.lockScreenAtStart
    try {
      SignalStore.settings.messageNotificationsPrivacy = NotificationPrivacyPreference("contact")
      for (id in testIds) {
        val notification = NotificationCompat.Builder(context, NotificationChannels.getInstance().UNREAD_REMINDERS)
          .setSmallIcon(R.drawable.ic_notification)
          .setSilent(true)
          .setGroup(if (id == message) DefaultMessageNotifier.NOTIFICATION_GROUP else null)
          .setContentText(if (id in verification) context.getString(R.string.MessageNotifier_verify_to_continue_messaging_on_signal) else "Synthetic notification")
          .build()
        if (id == story) notification.extras.putBoolean(ConnectedDeviceNotificationBridge.EXTRA_STORY_FAILURE, true)
        manager.notify(tag, id, notification)
      }
      await { posted() == testIds }
      val previous = ConnectedDeviceNotificationBridge.currentConfigurationSnapshot(context)
      // Stop at the lock transition. No background refresh or provider lookup has been scheduled.
      ScreenLockController.enableAutoLock(true)
      assertEquals(!CollieFlags.androidAuto, previous.isCurrent())
      if (CollieFlags.androidAuto) {
        await { posted() == keep }
      } else {
        assertEquals(testIds, posted())
      }
    } finally {
      ScreenLockController.enableAutoLock(wasAutoLock)
      ScreenLockController.lockScreenAtStart = wasLocked
      SignalStore.settings.messageNotificationsPrivacy = NotificationPrivacyPreference("all")
      testIds.forEach { manager.cancel(tag, it) }
    }
  }

  @Test
  fun shortcutRankingCannotRestoreAChatWithALocalTimer() {
    val context = harness.context
    val shortcutId = ConversationUtil.getShortcutId(author)
    fun published() = ShortcutManagerCompat.getDynamicShortcuts(context).any { it.id == shortcutId }
    assertTrue(ConversationUtil.pushShortcutForRecipientSync(context, recipient, ConversationUtil.Direction.NONE))
    assertTrue(published())
    SignalStore.settings.setLocalExpireTimerOverride(author.toLong(), 300)
    assertTrue(ConversationUtil.pushShortcutForRecipientSync(context, recipient, ConversationUtil.Direction.INCOMING))
    assertEquals(!(CollieFlags.androidAuto && CollieFlags.localDisappearingMessages), published())
  }

  @Test
  fun replyAndReadUseIndependentActionsAndHonorTheDisplayedWindow() {
    val context = harness.context
    val items = List(26) { MessageNotification(recipient, record(insert()), true) }
    val conversation = NotificationConversation(recipient, conversationId, items)
    val displayed = ConnectedDeviceNotificationBatch.displayedItems(items).map { it.id }
    assertEquals(ids.drop(1), displayed)
    val readToken = NotificationActionGuard.issueSingleConversationGrant(NotificationActionKind.MARK_READ, conversationId, displayed)
    val replyToken = NotificationActionGuard.issueSingleConversationGrant(NotificationActionKind.REPLY, conversationId, displayed)
    fun build(allowRead: Boolean): Notification {
      return ConnectedDeviceNotificationBatch.withPost(
        ConnectedDeviceNotificationBatch.Post<Unit>(markReadToken = readToken.takeIf { allowRead }, replyToken = replyToken)
      ) {
        NotificationBuilder.create(context).apply {
          addMessages(conversation)
          addReplyActions(conversation)
        }.build()
      }
    }
    val full = build(true)
    assertEquals(25, requireNotNull(full.extras.getParcelableArray(Notification.EXTRA_MESSAGES)).size)
    val actions = List(NotificationCompat.getActionCount(full)) { requireNotNull(NotificationCompat.getAction(full, it)) }
    val reply = actions.single { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_REPLY }
    val read = actions.single { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ }
    assertFalse(reply.showsUserInterface)
    assertFalse(read.showsUserInterface)
    assertEquals(1, requireNotNull(reply.remoteInputs).size)
    if (Build.VERSION.SDK_INT >= 31) {
      assertFalse(requireNotNull(reply.actionIntent).isImmutable)
      assertEquals(CollieFlags.androidAuto, requireNotNull(read.actionIntent).isImmutable)
    }
    if (CollieFlags.androidAuto) {
      assertNotEquals(read.actionIntent, ConnectedDeviceActions.markAsReadPendingIntent(context, conversation, "different-offer"))
    }
    val replyOnly = build(false)
    assertEquals(if (CollieFlags.androidAuto) 1 else 2, NotificationCompat.getActionCount(replyOnly))
    val lastAction = requireNotNull(NotificationCompat.getAction(replyOnly, NotificationCompat.getActionCount(replyOnly) - 1))
    assertEquals(NotificationCompat.Action.SEMANTIC_ACTION_REPLY, lastAction.semanticAction)
    assertTrue(ConnectedDeviceReadStore.hasUnreadOutsideOffer(threadId, displayed))
  }

  @Test
  @SdkSuppress(minSdkVersion = 33)
  fun postedNotificationCanBeReadThenRepliedToWithNetworkDisabled() {
    val context = harness.context
    InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
    val manager = ServiceUtil.getNotificationManager(context)
    val backlog = List(26) { insert() }
    SignalDatabase.messages.setNotifiedTimestamp(System.currentTimeMillis(), backlog)
    val notificationId = NotificationIds.getNotificationIdForThread(conversationId)
    val before = SignalDatabase.messages.getMessageCountForThread(threadId)
    val notificationsEnabled = SignalStore.settings.isMessageNotificationsEnabled
    try {
      // The offline rule disables posts. Use the same notifier for the original and the
      // replacement so both use this account's configuration, even after another test.
      SignalStore.settings.isMessageNotificationsEnabled = true
      AppDependencies.messageNotifier.updateNotification(context)
      fun posted() = manager.activeNotifications.firstOrNull { it.id == notificationId }?.notification
      await { posted()?.actions?.size == 2 }
      val notification = requireNotNull(posted())
      assertEquals(25, requireNotNull(notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)).size)
      val read = notification.actions.single { it.semanticAction == Notification.Action.SEMANTIC_ACTION_MARK_AS_READ }
      val reply = notification.actions.single { it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY }
      read.actionIntent.send()
      await { record(backlog.last()).isRead }
      if (CollieFlags.androidAuto) {
        assertFalse(record(backlog.first()).isRead)
        // Let the remaining unread row replace the post before the dashboard returns the reply.
        await {
          val replacement = posted()?.actions?.firstOrNull { it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY }
          replacement != null && replacement.actionIntent != reply.actionIntent
        }
      }
      val response = Intent()
      val inputs = reply.remoteInputs.map { RemoteInput.Builder(it.resultKey).build() }.toTypedArray()
      RemoteInput.addResultsToIntent(inputs, response, Bundle().apply { putCharSequence(DefaultMessageNotifier.EXTRA_REMOTE_REPLY, "Synthetic reply") })
      reply.actionIntent.send(context, 0, response)
      // With the network disabled a queued outbox row never becomes a sent message.
      await { SignalDatabase.messages.getMessageCountForThread(threadId) > before }
      val outgoing = SignalDatabase.messages.getConversation(threadId, limit = 1).use { cursor ->
        assertTrue(cursor.moveToFirst())
        cursor.getLong(cursor.getColumnIndexOrThrow(MessageTable.ID))
      }
      ids += outgoing
      assertTrue(record(outgoing).isOutgoing)
      assertEquals("Synthetic reply", record(outgoing).body)
      assertEquals(before + 1, SignalDatabase.messages.getMessageCountForThread(threadId))
      assertEquals(if (CollieFlags.androidAuto) 1 else 0, SignalDatabase.messages.getUnreadCount(threadId))
    } finally {
      SignalStore.settings.isMessageNotificationsEnabled = notificationsEnabled
      manager.cancel(notificationId)
    }
  }

  @Test
  @SdkSuppress(minSdkVersion = 33)
  fun summaryReadUsesEachChildWindowWhenOneChatFillsTheGroup() = checkSummaryRead(blockOther = false)

  @Test
  @SdkSuppress(minSdkVersion = 33)
  fun summaryDoesNotReadAChatOnABlockedChannel() = checkSummaryRead(blockOther = true)

  private fun checkSummaryRead(blockOther: Boolean) {
    val context = ContextThemeWrapper(harness.context, R.style.TextSecure_LightTheme)
    InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
    val manager = ServiceUtil.getNotificationManager(context)
    val other = harness.others.last()
    SignalDatabase.recipients.setProfileSharing(other, true)
    val otherThread = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(other))
    val otherConversation = ConversationId.forConversation(otherThread)
    // A deleted channel retains its last importance when recreated. Start with a fresh one.
    val blockedChannel = "test-connected-${SystemClock.elapsedRealtime()}"
    val previousChannel = Recipient.resolved(other).notificationChannel
    try {
      if (blockOther) {
        manager.createNotificationChannel(NotificationChannel(blockedChannel, "Test chat", NotificationManager.IMPORTANCE_DEFAULT))
        SignalDatabase.recipients.setNotificationChannel(other, blockedChannel)
        await { Recipient.resolved(other).notificationChannel == blockedChannel }
      }
      val quiet = Recipient.resolved(other)
      val hidden = insert(sharedTimer = 600_000L, sender = other, thread = otherThread)
      // When the newest sender has a blocked custom channel, Stable uses that channel
      // for the summary itself. Keep Stable's original two-chat baseline on the default channel.
      val first = if (blockOther && CollieFlags.androidAuto) null else insert(sender = other, thread = otherThread)
      val recent = List(26) { insert() }
      val otherMessage = first ?: insert(sender = other, thread = otherThread)
      SignalDatabase.messages.setNotifiedTimestamp(System.currentTimeMillis(), ids)
      val conversations = listOf(
        NotificationConversation(recipient, conversationId, recent.map { MessageNotification(recipient, record(it), true) }),
        NotificationConversation(quiet, otherConversation, listOf(hidden, otherMessage).map { MessageNotification(quiet, record(it), true) })
      )
      val state = NotificationState(conversations, emptyList(), emptyList(), emptyList())
      if (blockOther) {
        val batch = ConnectedDeviceNotificationBatch(context, ConnectedDeviceNotificationBridge.currentConfigurationSnapshot(context))
        assertEquals(conversations, batch.enabledChildren(conversations))
        // Disable the newest sender between the child pass and the summary, without a timing race.
        manager.createNotificationChannel(NotificationChannel(blockedChannel, "Test chat", NotificationManager.IMPORTANCE_NONE))
        assertEquals(NotificationManager.IMPORTANCE_NONE, requireNotNull(manager.getNotificationChannel(blockedChannel)).importance)
        if (CollieFlags.androidAuto) {
          val post = batch.summary(state, hasNewAlerts = false)
          assertEquals(listOf(conversations.first()), post.content?.conversations)
          val grant = requireNotNull(NotificationActionGuard.peekGrant(post.markReadToken))
          assertEquals(mapOf(conversationId to recent.takeLast(25)), grant.conversationsToMessageIds)
        }
      }
      NotificationFactory.notify(context, state, null, null, BubbleUtil.BubbleState.HIDDEN, 0L, true, emptySet(), NotificationState.EMPTY, mutableMapOf())
      fun summary() = manager.activeNotifications.firstOrNull { it.id == NotificationIds.MESSAGE_SUMMARY }?.notification
      await { summary()?.actions?.size == 1 }
      if (blockOther) assertFalse(manager.activeNotifications.any { it.id == conversations.last().notificationId })
      val postedSummary = requireNotNull(summary())
      if (blockOther && CollieFlags.androidAuto) {
        assertEquals(quiet.id, state.mostRecentSender?.id)
        assertEquals(recent.size, postedSummary.number)
        val sender = context.getString(R.string.MessageNotifier_most_recent_from_s, recipient.getDisplayName(context))
        assertEquals(sender, postedSummary.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
      }
      postedSummary.actions.single().actionIntent.send()
      val expectOtherRead = !blockOther || !CollieFlags.androidAuto
      await { record(recent.last()).isRead && (!expectOtherRead || record(otherMessage).isRead) }
      assertEquals(expectOtherRead, record(otherMessage).isRead)
      assertEquals(!CollieFlags.androidAuto, record(hidden).isRead)
      if (CollieFlags.androidAuto) assertEquals(0L, record(hidden).effectiveExpireStarted)
      assertEquals(!CollieFlags.androidAuto, record(recent.first()).isRead)
      assertEquals(if (CollieFlags.androidAuto) 1 else 0, SignalDatabase.messages.getUnreadCount(threadId))
    } finally {
      manager.cancel(NotificationIds.MESSAGE_SUMMARY)
      manager.cancel(NotificationIds.getNotificationIdForThread(conversationId))
      manager.cancel(NotificationIds.getNotificationIdForThread(otherConversation))
      if (blockOther) {
        SignalDatabase.recipients.setNotificationChannel(other, previousChannel)
        manager.deleteNotificationChannel(blockedChannel)
      }
    }
  }

  private fun await(condition: () -> Boolean) = runBlocking {
    withTimeout(15_000) {
      while (!condition()) delay(50)
    }
  }

  @Test
  fun aReplyDoesNotAuthorizeALaterReadAfterPhonePrivacyChanges() {
    val offered = listOf(insert())
    val token = NotificationActionGuard.issueSingleConversationGrant(NotificationActionKind.REPLY, conversationId, offered)
    val grant = requireNotNull(NotificationActionGuard.peekGrant(token))
    NotificationActionGuard.consumeGrant(token)
    fun readIds() = ConnectedDeviceNotificationBridge.eligibleReadAfterReply(harness.context, threadId, grant, offered)
    assertEquals(offered, readIds())
    try {
      SignalStore.settings.messageNotificationsPrivacy = NotificationPrivacyPreference("contact")
      assertTrue(readIds().isEmpty())
      assertFalse(record(offered.single()).isRead)
    } finally {
      SignalStore.settings.messageNotificationsPrivacy = NotificationPrivacyPreference("all")
    }
  }

  @Test
  fun laterArrivalsOnLinkedAccountsBlockReplyButStayOutsideTheReadGrant() {
    val initial = insert()
    val wasLinked = SignalStore.account.isMultiDevice
    val wasWithholding = SignalStore.androidAuto.alwaysWithholdExcluded
    try {
      SignalStore.account.isMultiDevice = true
      fun checkAction() = ConnectedDeviceNotificationBridge.evaluateThreadForAction(harness.context, conversationId, recipient, listOf(initial))
      assertEquals(!CollieFlags.androidAuto, checkAction().allowReply)
      SignalStore.androidAuto.setVoiceReplies(true, linkedWarningShown = false)
      assertFalse(SignalStore.androidAuto.voiceRepliesAllowed(linked = true))
      SignalStore.androidAuto.setVoiceReplies(true, linkedWarningShown = true)
      assertTrue(checkAction().allowReply)
      insert(sharedTimer = 600_000L)
      val current = checkAction()
      assertEquals(!CollieFlags.androidAuto, current.allowReply)
      assertTrue(current.allowMarkAsRead)
      assertEquals(listOf(initial), current.eligibleItemIds)
      CarProjectionDetector.setStateOverrideForTesting(ProjectionState.DISCONNECTED)
      SignalStore.androidAuto.alwaysWithholdExcluded = false
      assertTrue(checkAction().allowReply)
      SignalStore.androidAuto.alwaysWithholdExcluded = true
      assertEquals(!CollieFlags.androidAuto, checkAction().allowReply)
      SignalStore.androidAuto.clearAccountDisclosureConsent()
      SignalStore.androidAuto.accountDisclosureConsent = true
      assertFalse(SignalStore.androidAuto.voiceRepliesAllowed(linked = true))
    } finally {
      SignalStore.androidAuto.alwaysWithholdExcluded = wasWithholding
      SignalStore.account.isMultiDevice = wasLinked
    }
  }

  @Test
  fun boundedReadStartsOnlyTheOfferedTimerAndKeepsLaterMessagesUnread() {
    val excluded = insert(sharedTimer = 600_000L)
    SignalStore.settings.setLocalExpireTimerOverride(author.toLong(), 300)
    val offered = insert(sharedTimer = 900_000L)
    val later = insert()
    val marks = ConnectedDeviceReadStore.setReadByMessageIds(threadId, listOf(offered))
    val expiry = requireNotNull(marks.single().expirationInfo)
    assertEquals(offered, expiry.id)
    assertEquals(if (CollieFlags.localDisappearingMessages) 300_000L else 900_000L, expiry.expiresIn)
    MarkReadReceiver.process(marks, false)
    assertTrue(record(offered).isRead)
    assertTrue(record(offered).expireStarted > 0)
    assertEquals(CollieFlags.localDisappearingMessages, record(offered).localExpireStarted > 0)
    assertEquals(2, SignalDatabase.messages.getUnreadCount(threadId))
    for (id in listOf(excluded, later)) {
      assertFalse(record(id).isRead)
      assertEquals(0L, record(id).effectiveExpireStarted)
    }
    SignalDatabase.threads.setForcedUnread(listOf(threadId))
    assertTrue(ConnectedDeviceReadStore.setReadByMessageIds(threadId, listOf(offered)).isEmpty())
    assertEquals(ThreadTable.ReadStatus.ForcedUnread, SignalDatabase.threads.getThreadRecord(threadId)?.read)
  }
}
