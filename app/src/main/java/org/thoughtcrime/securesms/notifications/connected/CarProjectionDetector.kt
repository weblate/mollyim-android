/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.connected

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Detects Android Auto projection state via the standard `androidx.car.app.connection`
 * ContentProvider and `androidx.car.app.connection.action.CAR_CONNECTION_UPDATED` broadcast
 * without depending on Google Play Services or `androidx.car.app`.
 *
 * - Returns [ProjectionState.UNAVAILABLE] only when the host provider is confirmed absent
 *   (e.g. pure FOSS device without Android Auto), leaving ordinary notifications untouched.
 * - Verifies that the resolved provider belongs to `com.google.android.projection.gearhead` and
 *   is either a system/updated-system package or signed by Google's Android Auto release key.
 * - Fails closed to [ProjectionState.INDETERMINATE] if resolution throws, verification fails,
 *   the query times out past the deadline, or the provider returns an unknown state.
 */
object CarProjectionDetector {

  private val TAG: String = Log.tag(CarProjectionDetector::class.java)

  internal const val CAR_CONNECTION_AUTHORITY = "androidx.car.app.connection"
  internal const val CAR_CONNECTION_COLUMN = "CarConnectionState"
  internal const val GEARHEAD_PACKAGE = "com.google.android.projection.gearhead"
  internal const val ACTION_CAR_CONNECTION_UPDATED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"

  /** Known lowercase SHA-256 signing certificate digests for official Android Auto (Gearhead). */
  private val PINNED_GEARHEAD_SIGNER_SHA256 = setOf(
    "fdb00c43dbde8b51cb312aa81d3b5fa17713adb94b28f598d77f8eb89daceedf",
    "1ca8dcc0bed3cbd872d2cb791200c0292ca9975768a82d676b8b424fb65b5295"
  )

  private const val QUERY_DEADLINE_MS = 1_500L

  private const val CONNECTION_TYPE_NOT_CONNECTED = 0
  private const val CONNECTION_TYPE_NATIVE = 1
  private const val CONNECTION_TYPE_PROJECTION = 2

  private val CAR_CONNECTION_URI: Uri by lazy {
    Uri.Builder()
      .scheme("content")
      .authority(CAR_CONNECTION_AUTHORITY)
      .build()
  }

  private sealed interface ProviderResolution {
    data object Absent : ProviderResolution
    data object Error : ProviderResolution
    data class Present(val info: ProviderInfo) : ProviderResolution
  }

  private val observerRegistered = AtomicBoolean(false)
  private class PendingQuery(context: Context) {
    val deadline = SystemClock.elapsedRealtime() + QUERY_DEADLINE_MS
    val cancellation = CancellationSignal()
    val result: Future<ProjectionState> = SignalExecutors.UNBOUNDED.submit(Callable { resolveState(context, cancellation) })
    var refreshRequested = false
  }

  private val queryLock = Any()
  private var pendingQuery: PendingQuery? = null
  private val observedState = MutableStateFlow(ProjectionState.INDETERMINATE)
  val state = observedState.asStateFlow()
  private var hasObservation = false

  @Volatile
  private var testStateOverride: ProjectionState? = null

  @WorkerThread
  @JvmStatic
  fun queryState(context: Context): ProjectionState {
    testStateOverride?.let { return it }
    if (!CollieFlags.androidAuto) return ProjectionState.UNAVAILABLE

    val appContext = context.applicationContext
    // Share the deadline as well as the result. Provider I/O never runs under the publication lock.
    val query = synchronized(queryLock) {
      pendingQuery ?: PendingQuery(appContext).also { pendingQuery = it }
    }
    val observed = try {
      query.result.get((query.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
    } catch (e: Exception) {
      if (e is InterruptedException) Thread.currentThread().interrupt()
      if (query.result.cancel(true)) {
        // Cancellation itself can make a blocking call to the provider.
        SignalExecutors.UNBOUNDED.execute { runCatching { query.cancellation.cancel() } }
      }
      if (e is TimeoutException) Log.w(TAG, "Car connection lookup timed out")
      ProjectionState.INDETERMINATE
    }
    val changed: Boolean
    val current = synchronized(queryLock) {
      if (pendingQuery !== query) return observedState.value
      pendingQuery = null
      val result = if (query.refreshRequested) ProjectionState.INDETERMINATE else observed
      changed = hasObservation && observedState.value != result
      hasObservation = true
      if (changed) NotificationActionGuard.invalidateAll()
      observedState.value = result
      result
    }
    if (query.refreshRequested) SignalExecutors.BOUNDED.execute { queryState(appContext) }
    if (changed && AppDependencies.isInitialized && ConnectedDeviceNotificationBridge.canPublish()) {
      AppDependencies.messageNotifier.updateNotification(context.applicationContext)
    }
    return current
  }

  private fun resolveState(context: Context, cancellation: CancellationSignal): ProjectionState {
    val provider = when (val resolution = resolveProvider(context.packageManager)) {
      ProviderResolution.Absent -> return ProjectionState.UNAVAILABLE
      ProviderResolution.Error -> return ProjectionState.INDETERMINATE
      is ProviderResolution.Present -> resolution.info
    }
    if (!isVerifiedGearheadProvider(context.packageManager, provider)) {
      Log.w(TAG, "Unverified car connection provider; failing closed to INDETERMINATE.")
      return ProjectionState.INDETERMINATE
    }
    return readConnection(context, cancellation)
  }

  @JvmStatic
  fun ensureObserving(context: Context) {
    if (!CollieFlags.androidAuto || testStateOverride != null || observerRegistered.get()) {
      return
    }
    val resolution = resolveProvider(context.packageManager)
    if (resolution is ProviderResolution.Absent) {
      return
    }
    if (!observerRegistered.compareAndSet(false, true)) {
      return
    }

    val appContext = context.applicationContext
    fun triggerRefresh() {
      synchronized(queryLock) {
        pendingQuery?.let {
          // A change during an older query needs a fresh result, even if several callbacks arrive.
          it.refreshRequested = true
          return
        }
      }
      SignalExecutors.BOUNDED.execute { queryState(appContext) }
    }

    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
      override fun onChange(selfChange: Boolean) {
        triggerRefresh()
      }
    }

    val receiver = object : BroadcastReceiver() {
      override fun onReceive(ctx: Context?, intent: Intent?) {
        if (intent?.action == ACTION_CAR_CONNECTION_UPDATED) {
          triggerRefresh()
        }
      }
    }

    try {
      appContext.contentResolver.registerContentObserver(CAR_CONNECTION_URI, false, observer)
    } catch (e: RuntimeException) {
      Log.w(TAG, "Unable to observe the car connection provider. Listening for broadcasts.", e)
    }
    try {
      ContextCompat.registerReceiver(
        appContext,
        receiver,
        IntentFilter(ACTION_CAR_CONNECTION_UPDATED),
        ContextCompat.RECEIVER_EXPORTED
      )
    } catch (e: RuntimeException) {
      runCatching { appContext.contentResolver.unregisterContentObserver(observer) }
      observerRegistered.set(false)
      Log.w(TAG, "Unable to register car connection receiver.", e)
    }
  }

  internal fun parseConnectionType(rawType: Int): ProjectionState {
    return when (rawType) {
      CONNECTION_TYPE_NOT_CONNECTED -> ProjectionState.DISCONNECTED
      CONNECTION_TYPE_NATIVE,
      CONNECTION_TYPE_PROJECTION -> ProjectionState.CONNECTED
      else -> ProjectionState.INDETERMINATE
    }
  }

  private fun readConnection(context: Context, cancellationSignal: CancellationSignal): ProjectionState {
    return context.contentResolver.query(
      CAR_CONNECTION_URI,
      arrayOf(CAR_CONNECTION_COLUMN),
      null,
      null,
      null,
      cancellationSignal
    )?.use { cursor ->
      val columnIndex = cursor.getColumnIndex(CAR_CONNECTION_COLUMN)
      if (columnIndex < 0 || !cursor.moveToFirst() || cursor.getType(columnIndex) != Cursor.FIELD_TYPE_INTEGER) {
        ProjectionState.INDETERMINATE
      } else {
        val raw = cursor.getLong(columnIndex)
        if (raw in 0L..2L) parseConnectionType(raw.toInt()) else ProjectionState.INDETERMINATE
      }
    } ?: ProjectionState.INDETERMINATE
  }

  private fun resolveProvider(pm: PackageManager): ProviderResolution {
    return try {
      val info = if (Build.VERSION.SDK_INT >= 33) {
        pm.resolveContentProvider(CAR_CONNECTION_AUTHORITY, PackageManager.ComponentInfoFlags.of(0))
      } else {
        @Suppress("DEPRECATION")
        pm.resolveContentProvider(CAR_CONNECTION_AUTHORITY, 0)
      }
      if (info == null) ProviderResolution.Absent else ProviderResolution.Present(info)
    } catch (t: Throwable) {
      Log.w(TAG, "Unable to resolve car connection provider; failing closed.", t)
      ProviderResolution.Error
    }
  }

  private fun isVerifiedGearheadProvider(pm: PackageManager, providerInfo: ProviderInfo): Boolean {
    if (providerInfo.packageName != GEARHEAD_PACKAGE) {
      return false
    }
    val appInfo = providerInfo.applicationInfo
    if (appInfo != null &&
      ((appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
        (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
    ) {
      return true
    }

    return try {
      val packageInfo = if (Build.VERSION.SDK_INT >= 33) {
        pm.getPackageInfo(
          GEARHEAD_PACKAGE,
          PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        )
      } else {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(GEARHEAD_PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
      }
      val signatures = packageInfo.signingInfo?.apkContentsSigners ?: return false
      signatures.any { sig ->
        val digest = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
        val hex = digest.joinToString("") { "%02x".format(it) }
        hex in PINNED_GEARHEAD_SIGNER_SHA256
      }
    } catch (t: Throwable) {
      Log.w(TAG, "Unable to verify Gearhead signing certificate.", t)
      false
    }
  }

  @VisibleForTesting
  @JvmStatic
  fun setStateOverrideForTesting(state: ProjectionState?) {
    synchronized(queryLock) {
      pendingQuery = null
      testStateOverride = state
      hasObservation = state != null
      observedState.value = state ?: ProjectionState.INDETERMINATE
    }
  }
}
