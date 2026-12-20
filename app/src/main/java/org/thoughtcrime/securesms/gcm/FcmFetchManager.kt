package org.thoughtcrime.securesms.gcm

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import im.molly.unifiedpush.lifecycle.UnifiedPushAccountTransition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.signal.core.util.PendingIntentFlags.mutable
import org.signal.core.util.concurrent.SignalDispatchers
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobs.MessageFetchJob
import org.thoughtcrime.securesms.jobs.SendDeliveryReceiptJob
import org.thoughtcrime.securesms.messages.DrainResult
import org.thoughtcrime.securesms.messages.WebSocketDrainer
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.NotificationIds
import org.thoughtcrime.securesms.util.SignalLocalMetrics
import org.thoughtcrime.securesms.util.concurrent.SerialMonoLifoExecutor
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Our goals with FCM processing are as follows:
 * (1) Ensure some service is active for the duration of the fetch and processing stages.
 * (2) Do not make unnecessary network requests.
 *
 * To fulfill goal 1, this class will not stop the services until there is no more running
 * requests.
 *
 * To fulfill goal 2, this class  will not enqueue a fetch if there are already 2 active fetches
 * (or rather, 1 active and 1 waiting, since we use a single thread executor).
 *
 * Unfortunately we can't do this all in [FcmReceiveService] because it won't let us process
 * the next FCM message until [FcmReceiveService.onMessageReceived] returns,
 * but as soon as that method returns, it could also destroy the service. By not letting us control
 * when the service is destroyed, we can't accomplish both goals within that service.
 */
object FcmFetchManager {

  private val TAG = Log.tag(FcmFetchManager::class.java)

  @VisibleForTesting
  internal var executor = SerialMonoLifoExecutor(SignalExecutors.UNBOUNDED)

  private val KEEP_ALIVE_TOKEN = "FcmFetch"

  @VisibleForTesting
  internal const val DELIVERY_RECEIPTS_KEY = "delivery-receipts"
  private val DELIVERY_RECEIPTS_TIMEOUT = 15.seconds
  private val DELIVERY_RECEIPTS_SETTLE = 1.seconds

  val WEBSOCKET_DRAIN_TIMEOUT: Long
    get() {
      return if (AppDependencies.signalServiceNetworkAccess.isCensored()) {
        2.minutes.inWholeMilliseconds
      } else {
        5.minutes.inWholeMilliseconds
      }
    }

  // MOLLY: After a fetch, stop the services only if no newer push arrived while it was running.
  // A fetch counter can remain nonzero after failures and prevent service shutdown indefinitely.
  @Volatile
  private var lastPushGeneration = 0L

  @VisibleForTesting
  internal var fetchActive = false

  @Volatile
  private var highPriority = false

  private val holds = mutableMapOf<String, Long>()

  private val holdScope = CoroutineScope(SupervisorJob())

  private var deliveryReceiptsSettle: Job? = null

  private val deliveryReceiptListener by lazy {
    AppDependencies.jobManager.addFactoryEmptyListener(SendDeliveryReceiptJob.KEY) { onDeliveryReceiptsEmpty() }
  }

  @JvmStatic
  fun startBackgroundService(context: Context) {
    Log.i(TAG, "Starting in the background.")
    context.startService(Intent(context, FcmFetchBackgroundService::class.java))
    SignalLocalMetrics.FcmServiceStartSuccess.onFcmStarted()
  }

  @JvmStatic
  fun startForegroundService(context: Context) {
    Log.i(TAG, "Starting in the foreground.")
    if (FcmFetchForegroundService.startServiceIfNecessary(context)) {
      SignalLocalMetrics.FcmServiceStartSuccess.onFcmStarted()
    } else {
      SignalLocalMetrics.FcmServiceStartFailure.onFcmFailedToStart()
    }
  }

  @JvmStatic
  fun postMayHaveMessagesNotification(context: Context) {
    val notificationManager = NotificationManagerCompat.from(context)

    if (notificationManager.getNotificationChannel(NotificationChannels.ADDITIONAL_MESSAGE_NOTIFICATIONS) == null) {
      Log.e(TAG, "Notification channel for MAY_HAVE_MESSAGES_NOTIFICATION does not exist.")
      return
    }

    if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
      Log.w(TAG, "Missing permission to post notifications.")
      return
    }

    val mayHaveMessagesNotification: Notification = NotificationCompat.Builder(context, NotificationChannels.ADDITIONAL_MESSAGE_NOTIFICATIONS)
      .setSmallIcon(R.drawable.ic_notification)
      .setColor(ContextCompat.getColor(context, org.signal.core.ui.R.color.core_ultramarine))
      .setContentTitle(context.getString(R.string.FcmFetchManager__you_may_have_messages))
      .setCategory(NotificationCompat.CATEGORY_MESSAGE)
      .setContentIntent(PendingIntent.getActivity(context, 0, MainActivity.clearTop(context), mutable()))
      .setVibrate(longArrayOf(0))
      .setOnlyAlertOnce(true)
      .build()

    notificationManager
      .notify(NotificationIds.MAY_HAVE_MESSAGES_NOTIFICATION_ID, mayHaveMessagesNotification)
  }

  @JvmStatic
  fun cancelMayHaveMessagesNotification(context: Context) {
    NotificationManagerCompat.from(context).cancel(NotificationIds.MAY_HAVE_MESSAGES_NOTIFICATION_ID)
  }

  private fun fetch(context: Context, enqueueGeneration: Long, authorization: UnifiedPushAccountTransition.FetchAuthorization?) {
    val hasHighPriorityContext = highPriority
    var fetchFailure: Throwable? = null

    try {
      val metricId = SignalLocalMetrics.PushWebsocketFetch.startFetch()
      val result = retrieveMessages(context, authorization)
      if (result == DrainResult.DRAINED) {
        SignalLocalMetrics.PushWebsocketFetch.onDrained(metricId)
        cancelMayHaveMessagesNotification(context)
      } else if (result == DrainResult.DEFERRED) {
        SignalLocalMetrics.PushWebsocketFetch.onDeferred(metricId)
      } else {
        SignalLocalMetrics.PushWebsocketFetch.onTimedOut(metricId)
        if (hasHighPriorityContext) {
          postMayHaveMessagesNotification(context)
        }
      }
    } catch (t: Throwable) {
      fetchFailure = t
      throw t
    } finally {
      // A failed fetch or fallback must not leave the checking-for-messages service running.
      // A newer push or the last outstanding hold takes responsibility for cleanup.
      synchronized(this) {
        if (lastPushGeneration == enqueueGeneration) {
          fetchActive = false
          val cleanupFailure = if (holds.isEmpty()) stopFetchServices(context) else null
          if (cleanupFailure != null) {
            if (fetchFailure != null) {
              fetchFailure.addSuppressed(cleanupFailure)
            } else {
              throw cleanupFailure
            }
          }
        }
      }
    }
  }

  private fun stopIfIdle(context: Context) {
    if (!fetchActive && holds.isEmpty()) {
      stopFetchServices(context)?.let { throw it }
    }
  }

  /**
   * Keeps the fetch services running until [key] is released or [timeoutMs] passes. Ignored when nothing is running.
   */
  @JvmStatic
  fun hold(key: String, timeoutMs: Long): Boolean {
    synchronized(this) {
      if (!fetchActive && holds.isEmpty()) {
        return false
      }

      val expiresAt = System.currentTimeMillis() + timeoutMs
      val previous = holds[key]
      if (previous == null || previous < expiresAt) {
        holds[key] = expiresAt
        holdScope.launch(SignalDispatchers.Default) {
          delay(timeoutMs)
          expire(key, expiresAt)
        }
      }

      if (previous == null) {
        Log.i(TAG, "Holding for $key. Holds: ${holds.size}")
      }
      return previous == null
    }
  }

  @JvmStatic
  fun release(key: String) {
    synchronized(this) {
      if (holds.remove(key) != null) {
        Log.i(TAG, "Released hold $key. Holds: ${holds.size}")
        stopIfIdle(AppDependencies.application)
      }
    }
  }

  /**
   * Must be called before enqueuing the receipts, since the hold is released whenever no receipt jobs remain.
   */
  @JvmStatic
  fun holdForDeliveryReceipts() {
    deliveryReceiptListener
    synchronized(this) {
      deliveryReceiptsSettle?.cancel()
      deliveryReceiptsSettle = null
      hold(DELIVERY_RECEIPTS_KEY, DELIVERY_RECEIPTS_TIMEOUT.inWholeMilliseconds)
    }
  }

  /**
   * Rechecks after a delay because a new batch extends the hold before its receipts reach job storage.
   */
  @VisibleForTesting
  internal fun onDeliveryReceiptsEmpty() {
    synchronized(this) {
      if (DELIVERY_RECEIPTS_KEY !in holds) {
        return
      }

      deliveryReceiptsSettle?.cancel()
      deliveryReceiptsSettle = holdScope.launch(SignalDispatchers.IO) {
        delay(DELIVERY_RECEIPTS_SETTLE)
        AppDependencies.jobManager.flush()
        synchronized(this@FcmFetchManager) {
          if (isActive && AppDependencies.jobManager.areFactoriesEmpty(setOf(SendDeliveryReceiptJob.KEY))) {
            deliveryReceiptsSettle = null
            release(DELIVERY_RECEIPTS_KEY)
          }
        }
      }
    }
  }

  private fun expire(key: String, expiresAt: Long) {
    synchronized(this) {
      if (holds[key] == expiresAt) {
        holds.remove(key)
        Log.w(TAG, "Hold $key timed out. Holds: ${holds.size}")
        stopIfIdle(AppDependencies.application)
      }
    }
  }

  @JvmStatic
  fun onForeground(context: Context) {
    cancelMayHaveMessagesNotification(context)
    FcmFetchForegroundService.stopServiceIfNecessary(context)
  }

  @JvmStatic
  fun enqueueFetch(context: Context, highPriority: Boolean) {
    enqueueFetch(context, highPriority, null)
  }

  /** Queues an optional UnifiedPush-origin request; no lease is held until this queued work actually starts. */
  @JvmStatic
  fun enqueueFetch(
    context: Context,
    highPriority: Boolean,
    authorization: UnifiedPushAccountTransition.FetchAuthorization?,
  ) {
    synchronized(this) {
      if (highPriority) {
        this.highPriority = true
      }
      fetchActive = true
      lastPushGeneration++
      val enqueueGeneration = lastPushGeneration
      Log.i(TAG, "Updating last push generation to $enqueueGeneration")
      executor.enqueue { fetch(context, enqueueGeneration, authorization) }
    }
  }

  /** Attempts both service stops and always clears priority state, preserving any earlier failure. */
  private fun stopFetchServices(context: Context): Throwable? {
    var failure: Throwable? = null
    try {
      context.stopService(Intent(context, FcmFetchBackgroundService::class.java))
    } catch (t: Throwable) {
      failure = t
    }
    try {
      FcmFetchForegroundService.stopServiceIfNecessary(context)
    } catch (t: Throwable) {
      if (failure == null) failure = t else failure.addSuppressed(t)
    } finally {
      highPriority = false
    }
    return failure
  }

  @JvmStatic
  fun retrieveMessages(context: Context): DrainResult {
    return retrieveMessages(context, null)
  }

  /** Executes an ordinary fetch or hands authorized UnifiedPush demand to the receive observer. */
  @JvmStatic
  fun retrieveMessages(
    context: Context,
    authorization: UnifiedPushAccountTransition.FetchAuthorization?,
  ): DrainResult {
    if (authorization != null) {
      when (WebSocketDrainer.blockUntilUnifiedPushFetchDrainedAndProcessed(authorization, WEBSOCKET_DRAIN_TIMEOUT)) {
        org.thoughtcrime.securesms.messages.UnifiedPushFetchResult.DRAINED -> {
          Log.i(TAG, "Successfully retrieved messages through observer admission.")
          return DrainResult.DRAINED
        }
        org.thoughtcrime.securesms.messages.UnifiedPushFetchResult.REVOKED -> {
          Log.i(TAG, "UnifiedPush fetch was revoked before fallback scheduling.")
          return DrainResult.DRAINED
        }
        org.thoughtcrime.securesms.messages.UnifiedPushFetchResult.RETRYABLE_FAILURE -> {
          val fallbackLease = UnifiedPushAccountTransition.acquireFetchLease(authorization)
          if (fallbackLease == null) {
            Log.i(TAG, "UnifiedPush fallback authorization expired before scheduling.")
            return DrainResult.DRAINED
          }
          try {
            scheduleFallback(context, authorization)
          } finally {
            fallbackLease.close()
          }
          return DrainResult.FAILED
        }
      }
    }

    val result = WebSocketDrainer.blockUntilDrainedAndProcessed(WEBSOCKET_DRAIN_TIMEOUT, KEEP_ALIVE_TOKEN)

    if (result == DrainResult.DRAINED) {
      Log.i(TAG, "Successfully retrieved messages.")
    } else if (result == DrainResult.DEFERRED) {
      Log.i(TAG, "Fetch deferred until the connection cooldown ends.")
    } else {
      scheduleFallback(context, null)
    }

    return result
  }

  private fun scheduleFallback(context: Context, authorization: UnifiedPushAccountTransition.FetchAuthorization?) {
    if (Build.VERSION.SDK_INT >= 26) {
      Log.w(TAG, "[API ${Build.VERSION.SDK_INT}] Failed to retrieve messages. Scheduling on the system JobScheduler (API " + Build.VERSION.SDK_INT + ").")
      FcmJobService.schedule(context, authorization)
    } else {
      Log.w(TAG, "[API ${Build.VERSION.SDK_INT}] Failed to retrieve messages. Scheduling on JobManager (API " + Build.VERSION.SDK_INT + ").")
      AppDependencies.jobManager.add(if (authorization == null) MessageFetchJob() else MessageFetchJob.forUnifiedPush(authorization))
    }
  }
}
