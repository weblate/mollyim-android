/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.jobs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.time.LocalTime
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal enum class BarkupWait { LOCAL, WINDOW, POWER, NETWORK, METERED }

internal data class BarkupSchedule(
  val start: Int = 0,
  val end: Int = 0,
  val charging: Boolean = false,
  val afterLocal: Boolean = false,
  val vpnWifi: Boolean = false,
  val allowMetered: Boolean = false
) {
  fun encode(): String = listOf(start, end, charging, afterLocal, vpnWifi, allowMetered).joinToString(",")

  fun inWindow(minute: Int): Boolean = when {
    start == end -> true
    start < end -> minute in start until end
    else -> minute >= start || minute < end
  }

  fun retryDelay(reason: BarkupWait, now: LocalTime): Long {
    val maximum = if (reason == BarkupWait.LOCAL) 60_000L else 300_000L
    if (start == end) return maximum
    val inside = inWindow(now.toSecondOfDay() / 60)
    val boundary = if (inside) end else start
    val remaining = (boundary * 60_000L - now.toNanoOfDay() / 1_000_000L + 86_400_000L) % 86_400_000L
    // Revisit a short window before it closes even if the OS drops callbacks.
    return (if (inside) remaining / 2 else remaining).coerceIn(1_000L, maximum)
  }

  fun waitReason(manual: Boolean, minute: Int, powered: Boolean, localActive: Boolean, localDue: Boolean, network: BackupNetwork?): BarkupWait? = when {
    localActive || (!manual && afterLocal && localDue) -> BarkupWait.LOCAL
    !manual && !inWindow(minute) -> BarkupWait.WINDOW
    !manual && charging && !powered -> BarkupWait.POWER
    network == null -> BarkupWait.NETWORK
    !allowMetered && !network.unmetered && !(vpnWifi && network.vpnWifiOnly && network.uniqueUnmeteredWifi) -> BarkupWait.METERED
    else -> null
  }

  companion object {
    fun decode(encoded: String?): BarkupSchedule {
      val parts = encoded?.split(',') ?: return BarkupSchedule()
      if (parts.size != 6) return BarkupSchedule()
      val start = parts[0].toIntOrNull()?.takeIf { it in 0..1439 } ?: return BarkupSchedule()
      val end = parts[1].toIntOrNull()?.takeIf { it in 0..1439 } ?: return BarkupSchedule()
      return BarkupSchedule(start, end, parts[2] == "true", parts[3] == "true", parts[4] == "true", parts[5] == "true")
    }
  }
}

internal data class BackupNetwork(val unmetered: Boolean, val vpnWifiOnly: Boolean, val uniqueUnmeteredWifi: Boolean)

/** Reads the app's default route. Never bind sockets to the Wi-Fi network or bypass a VPN. */
internal object BarkupConditions {
  val waiting = MutableStateFlow<Pair<String, BarkupWait>?>(null)
  private val localJobs = AtomicInteger()
  private val remote = AtomicReference<(() -> Unit)?>(null)

  private var observer: Job? = null

  @Synchronized
  fun clearWait() {
    observer?.cancel()
    observer = null
    waiting.value = null
  }

  @Synchronized
  fun defer(context: Context, id: String, manual: Boolean, reason: BarkupWait) {
    clearWait()
    waiting.value = id to reason
    if (reason == BarkupWait.LOCAL) return

    // A durable JobManager retry remains the fallback after process death or
    // callback quota exhaustion. Keep at most one short-lived subscription.
    observer = CoroutineScope(Dispatchers.IO).launch {
      val changes = Channel<Unit>(Channel.CONFLATED)
      val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
          changes.trySend(Unit)
        }
      }
      val manager = context.getSystemService(ConnectivityManager::class.java)
      val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
          changes.trySend(Unit)
        }
      }
      try {
        try {
          val filter = IntentFilter(Intent.ACTION_TIME_CHANGED).apply {
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            if (reason == BarkupWait.POWER) addAction(BatteryManager.ACTION_CHARGING)
          }
          ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
          if (reason == BarkupWait.NETWORK || reason == BarkupWait.METERED) {
            manager?.registerDefaultNetworkCallback(callback)
          }
        } catch (_: RuntimeException) {
          return@launch
        }
        // Cover changes during registration. Never wake on the initial callback
        // alone, which would repeatedly requeue the same ineligible transfer.
        changes.trySend(Unit)
        withTimeoutOrNull(300_000L) {
          for (event in changes) {
            delay(1000)
            if (CollieRemoteArchiveJob.account() == null) break
            if (check(context, id, manual) != reason) {
              recheck(id)
              break
            }
          }
        }
      } finally {
        runCatching { context.unregisterReceiver(receiver) }
        if (reason == BarkupWait.NETWORK || reason == BarkupWait.METERED) {
          runCatching { manager?.unregisterNetworkCallback(callback) }
        }
        changes.close()
      }
    }
  }

  fun <T> local(block: () -> T): T {
    localJobs.incrementAndGet()
    try {
      remote.get()?.invoke()
      return block()
    } finally {
      if (localJobs.decrementAndGet() == 0) {
        waiting.value?.takeIf { it.second == BarkupWait.LOCAL }?.let { recheck(it.first) }
      }
    }
  }

  fun recheck(id: String) {
    if (waiting.value?.first != id) return
    AppDependencies.jobManager.update { job ->
      if (job.factoryKey == CollieRemoteArchiveJob.KEY && !job.isRunning &&
        job.serializedData?.toString(Charsets.US_ASCII)?.drop(1)?.substringBefore(':')?.substringBefore('#') == id
      ) {
        job.withNextBackoffInterval(0L)
      } else {
        job
      }
    }
  }

  fun onPreempt(action: (() -> Unit)?) {
    remote.set(action)
  }

  fun check(context: Context, id: String, manual: Boolean, finalized: Boolean = false): BarkupWait? {
    val schedule = SignalStore.collieBarkup.schedule(id)
    val localDue = !finalized && schedule.afterLocal && SignalStore.backup.newLocalBackupsEnabled &&
      SignalStore.backup.newLocalBackupsLastBackupTime <= SignalStore.collieBarkup.lastCompleted()
    val powered = !schedule.charging || context.getSystemService(BatteryManager::class.java)?.isCharging == true
    return schedule.waitReason(manual, LocalTime.now().toSecondOfDay() / 60, powered, localJobs.get() > 0, localDue, network(context, schedule.vpnWifi))
  }

  @Suppress("DEPRECATION")
  private fun network(context: Context, checkWifi: Boolean): BackupNetwork? {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val current = manager.activeNetwork ?: return null
    val caps = manager.getNetworkCapabilities(current) ?: return null
    val unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    val vpnWifi = checkWifi && !unmetered && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
      caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
      !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)
    // Android does not expose a VPN's underlying Network handles to ordinary apps.
    // Require Wi-Fi as its only reported bearer plus a single matching physical network.
    val wifi = if (vpnWifi) {
      manager.allNetworks.mapNotNull(manager::getNetworkCapabilities).singleOrNull {
        it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
      }
    } else null
    val unique = wifi?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true &&
      wifi.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && manager.activeNetwork == current && manager.getNetworkCapabilities(current) == caps
    return BackupNetwork(unmetered, vpnWifi, unique)
  }
}
