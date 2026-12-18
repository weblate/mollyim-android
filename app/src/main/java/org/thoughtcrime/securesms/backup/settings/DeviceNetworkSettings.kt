/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.settings

import android.content.Context
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import im.molly.unifiedpush.receiver.LockedPushState
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.signal.core.util.ThreadUtil
import org.thoughtcrime.securesms.ApplicationContext
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.settings.app.privacy.NetworkSettingsController
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.gcm.FcmUtil
import org.thoughtcrime.securesms.keyvalue.MollyValues
import org.thoughtcrime.securesms.keyvalue.SettingsValues.NotificationDeliveryMethod
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.net.ProxyType
import org.thoughtcrime.securesms.net.SocksProxy

/** A route is one choice. Never combine an imported proxy type with an unreviewed local endpoint. */
@Serializable
internal data class DeviceProxy(val type: ProxyType, val host: String, val port: Int) {
  fun encode(): String = Json.encodeToString(serializer(), this)

  fun warning(context: Context): String = when (type) {
    ProxyType.NONE -> context.getString(R.string.SettingsImport__direct)
    ProxyType.ORBOT -> context.getString(R.string.SettingsImport__orbot)
    ProxyType.SOCKS5 -> context.getString(R.string.SettingsImport__socks, host, port.toString())
  }

  fun apply(): Boolean {
    SignalStore.molly.store.beginWrite()
      .putString(MollyValues.PROXY_SOCKS_HOST, host)
      .putString(MollyValues.PROXY_SOCKS_PORT, port.toString())
      .putString(MollyValues.PROXY_TYPE, type.code)
      .commit()
    var applied = false
    ThreadUtil.runOnMainSync {
      val manager = AppDependencies.networkManager
      manager.setProxySocksHost(host)
      manager.setProxySocksPort(port)
      manager.setProxyChoice(type)
      applied = NetworkSettingsController(manager).applyProxyChanges(alwaysRestart = true)
    }
    return applied
  }

  companion object {
    fun capture(): DeviceProxy? {
      val molly = SignalStore.molly
      return DeviceProxy(molly.proxyType, molly.proxySocksHost, molly.proxySocksPort.toIntOrNull() ?: return null).validated()
    }

    fun parse(value: String): DeviceProxy? {
      if (value.length > 512) return null
      return try {
        Json.decodeFromString(serializer(), value).validated()
      } catch (_: IllegalArgumentException) {
        null
      }
    }

    private fun DeviceProxy.validated(): DeviceProxy? = takeIf {
      port in 1..65535 && host.length in 1..253 &&
        host.none { it in "/?#@\\" || it.isWhitespace() || it.isISOControl() } && SocksProxy.isValidHost(host)
    }
  }
}

internal object DeviceDelivery {
  fun supported(value: String): Boolean = when (value) {
    NotificationDeliveryMethod.WEBSOCKET.name -> true
    NotificationDeliveryMethod.FCM.name -> FcmUtil.isSupported()
    // Never initiate enrollment, grant relay consent, or import an endpoint.
    NotificationDeliveryMethod.UNIFIEDPUSH.name -> SignalStore.unifiedpush.isAvailableOrAirGapped
    else -> false
  }

  fun apply(value: String): Boolean {
    var applied = false
    ThreadUtil.runOnMainSync {
      synchronized(UnifiedPushLifecycle.monitor) {
        if (!supported(value)) return@synchronized
        val method = NotificationDeliveryMethod.valueOf(value)
        val application = AppDependencies.application
        if (method != NotificationDeliveryMethod.UNIFIEDPUSH) {
          LockedPushState.revokeV4PairingConfirmationForUserChoice(application)
        }
        SignalStore.settings.preferredNotificationMethod = method
        SignalStore.uiHints.setHasPromptedOptimizeDoze(false)
        ApplicationContext.getInstance(application).updatePushNotificationServices()
        AppDependencies.resetNetwork(true)
        applied = true
      }
    }
    return applied
  }
}
