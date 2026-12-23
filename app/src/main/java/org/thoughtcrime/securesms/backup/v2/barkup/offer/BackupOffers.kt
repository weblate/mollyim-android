/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup.offer

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import im.molly.unifiedpush.control.ReceiverControlState
import im.molly.unifiedpush.lifecycle.UnifiedPushAccountTransition
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import im.molly.unifiedpush.receiver.EncryptedPush.ReplayState
import org.signal.core.util.PendingIntentFlags
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.KeyValuePersistenceException
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.NotificationIds
import org.thoughtcrime.securesms.service.KeyCachingService
import org.unifiedpush.android.connector.data.PushMessage

/**
 * This process's [BackupOfferGate], and the small hooks other parts of the app call. The lock is
 * [UnifiedPushLifecycle.monitor], which already guards the receiver, its import and the replay state.
 */
object BackupOffers {
  private val TAG = Log.tag(BackupOffers::class)

  internal val systemClock: () -> Long = { System.currentTimeMillis() / 1000 }

  @VisibleForTesting
  internal var clock = systemClock

  internal val gate = BackupOfferGate(UnifiedPushLifecycle.monitor, ThisPhone)

  @Volatile
  private var showBarkupNext = false

  /** Takes a `backup-offer/v1` message out of ordinary push handling. Returns false for every other message. */
  fun handleIncomingMessage(message: PushMessage, instance: String): Boolean {
    if (!CollieFlags.barkupRemoteBackup || !BackupOfferMessage.isBackupOffer(message.content)) return false
    val dropped = if (message.decrypted) gate.receive(message.content, instance) else BackupOfferMessage.Reason.INVALID_MESSAGE
    if (dropped != null) Log.i(TAG, "Dropped a backup offer: $dropped")
    return true
  }

  /** Runs [lock], which marks the app as locked, so that no offer or pairing can slip past it. */
  @JvmStatic
  fun whileLockingApp(lock: Runnable) = endingRequests { lock.run() }

  /** Runs [change], which locks the app or changes the account. It ends the current request and its pairing at once. */
  internal inline fun endingRequests(change: () -> Unit) {
    if (!CollieFlags.barkupRemoteBackup) return change()
    synchronized(UnifiedPushLifecycle.monitor) {
      try {
        change()
      } finally {
        cancelAll()
      }
    }
  }

  /** Call this with the lock held, right after the change that ends the request. */
  internal fun cancelAll() = gate.cancelAll()

  fun setAllowed(allowed: Boolean) = synchronized(UnifiedPushLifecycle.monitor) {
    SignalStore.collieBarkup.offersAllowed = allowed
    if (!allowed) gate.declineWaiting()
  }

  /** The next backup settings screen opens the Barkup sheet, as after scanning a code there. */
  internal fun showBarkupNext() {
    showBarkupNext = true
  }

  internal fun takeShowBarkup(): Boolean = showBarkupNext.also { showBarkupNext = false }

  private object ThisPhone : BackupOfferGate.Phone {
    private val mainThread by lazy { Handler(Looper.getMainLooper()) }

    override fun isLocked(): Boolean = KeyCachingService.isLocked()

    override fun acceptsOffers(): Boolean {
      return SignalStore.isInitialized && UnifiedPushLifecycle.isReadyLocked() && SignalStore.collieBarkup.offersAllowed
    }

    override fun owner(): BackupOfferGate.Owner? {
      val account = CollieRemoteArchiveJob.account() ?: return null
      val context = UnifiedPushAccountTransition.captureContextLocked() ?: return null
      val receiver = ReceiverControlState.parse(SignalStore.unifiedpush.v4ReceiverState)
        ?.takeIf { it.confirmed && it.accountId == context.accountId && it.instance == context.instance } ?: return null
      return BackupOfferGate.Owner(account, receiver.receiverId, receiver.instance, receiver.epoch, receiver.importId)
    }

    override fun now(): Long = clock()

    override fun clockHighWater(): Long? = replayState()?.clockHighWater

    override fun seenOffers(): List<ReplayState.Seen>? {
      val stored = SignalStore.unifiedpush.seenBackupOffers ?: return emptyList()
      return ReplayState.parse(stored)?.seen
    }

    override fun commit(clockHighWater: Long, seenOffers: List<ReplayState.Seen>): Boolean {
      val replay = replayState() ?: return false
      return try {
        SignalStore.unifiedpush.commitSeenBackupOffers(
          replay = replay.copy(clockHighWater = clockHighWater).serialize(),
          seenBackupOffers = ReplayState(clockHighWater, seenOffers).serialize()
        )
        true
      } catch (_: KeyValuePersistenceException) {
        Log.w(TAG, "Could not save that a backup offer arrived")
        false
      }
    }

    override fun offerArrived(offerId: String, expiresAt: Long) {
      val remaining = ((expiresAt - now()) * 1000).coerceAtLeast(0)
      notify(AppDependencies.application, offerId, remaining)
      // Pauses in deep sleep, so this may run late. The gate checks the time itself, so an expired offer is never usable.
      mainThread.postDelayed({ gate.decline(offerId) }, remaining)
    }

    override fun offerGone() {
      NotificationManagerCompat.from(AppDependencies.application).cancel(NotificationIds.BACKUP_OFFER)
    }

    private fun replayState(): ReplayState? = ReplayState.parse(SignalStore.unifiedpush.replayState)

    /** Says only that a backup is offered. The one thing it carries is the offer's ID. */
    private fun notify(context: Context, offerId: String, timeoutMs: Long) {
      if (Build.VERSION.SDK_INT >= 33 &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
      ) {
        Log.w(TAG, "Cannot show a backup offer without notification permission")
        return
      }
      val text = context.getString(R.string.BarkupOffer__notification_text)
      val open = PendingIntent.getActivity(context, 0, BackupOfferActivity.createIntent(context, offerId), PendingIntentFlags.immutable() or PendingIntent.FLAG_UPDATE_CURRENT)
      val notification = NotificationCompat.Builder(context, NotificationChannels.getInstance().APP_ALERTS)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(context.getString(R.string.BarkupOffer__title))
        .setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setContentIntent(open)
        .setTimeoutAfter(timeoutMs)
        .build()
      NotificationManagerCompat.from(context).notify(NotificationIds.BACKUP_OFFER, notification)
    }
  }
}
