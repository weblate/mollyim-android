/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.settings

import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.WorkerThread
import androidx.biometric.BiometricManager
import org.signal.appsettings.collie.UsbLockMode
import org.signal.core.models.storage.KeepMessagesDuration
import org.signal.core.util.ThreadUtil
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.ScreenLockController
import org.thoughtcrime.securesms.apkupdate.ApkUpdateNotifications
import org.thoughtcrime.securesms.apkupdate.ApkUpdateRefreshListener
import org.thoughtcrime.securesms.apkupdate.CollieUpdateProfile
import org.thoughtcrime.securesms.backup.RoundSyncBackupTrigger
import org.thoughtcrime.securesms.biometric.BiometricDialogFragment
import org.thoughtcrime.securesms.components.settings.app.collie.BackupKeyAuthentication
import org.thoughtcrime.securesms.components.settings.app.storage.ManageStorageSettingsRepository
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobs.ApkUpdateJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.net.ProxyType
import org.thoughtcrime.securesms.service.KeyCachingService

/** Standalone exports only. The caller owns category selection, authentication and explicit impact confirmation. */
object DeviceSettings {
  private const val INACTIVITY = "collie.passphrase.inactivity/enabled"
  private const val INACTIVITY_SECONDS = "collie.passphrase.inactivity/seconds"
  private const val USB = "collie.passphrase.usb_modes"
  private const val SCREEN_OFF = "pref_passphrase_lock_policy/screenOff"
  private const val SCREEN_SECONDS = "pref_passphrase_lock_policy/seconds"
  private const val BIOMETRIC = "pref_biometric_and_lock_notifications/biometric"
  private const val NOTIFICATIONS = "pref_biometric_and_lock_notifications/lockNotifications"
  private const val BACKUP_AUTH = "collie_backup_key_authentication"
  private const val PROXY = "network.proxy_and_delivery/proxy"
  private const val DELIVERY = "network.proxy_and_delivery/delivery"
  private const val RETENTION = "settings.keep_messages_custom_days"
  private const val ROUND_SYNC = "pref_backup_round_sync_enabled"
  private const val LOGGING = "pref_log_and_apk_updates/logging"
  private const val UPDATES = "pref_log_and_apk_updates/autoUpdate"
  private const val BETA = "pref_log_and_apk_updates/includeBeta"
  private const val BLUETOOTH = "labs.bluetooth_voice_note_input"

  private val updateProfile = CollieUpdateProfile.forApplicationId(BuildConfig.APPLICATION_ID).takeIf { BuildConfig.MANAGE_COLLIE_UPDATES }

  @WorkerThread
  fun capture(context: Context): Map<String, String> = buildMap {
    val molly = SignalStore.molly
    put(INACTIVITY, molly.appInactivityLockEnabled.toString())
    put(INACTIVITY_SECONDS, molly.appInactivityLockTimeout.toString())
    if (CollieFlags.usbLock) put(USB, usbModes(molly.usbLockModes))
    put(SCREEN_OFF, molly.passphraseLockTrigger.isTimeoutEnabled.toString())
    put(SCREEN_SECONDS, molly.passphraseLockTimeout.toString())
    put(BIOMETRIC, PlainTextKeyValueStore.biometricScreenLockEnabled.toString())
    put(NOTIFICATIONS, PlainTextKeyValueStore.lockNotificationsEnabled.toString())
    put(BACKUP_AUTH, BackupKeyAuthentication.isEnabled(context).toString())
    DeviceCallSettings.capture(this)
    DeviceProxy.capture()?.let { put(PROXY, it.encode()) }
    put(DELIVERY, SignalStore.settings.preferredNotificationMethod.name)
    if (CollieFlags.customMessageRetention) {
      val retention = SignalStore.settings.keepMessagesDuration
      if (retention is KeepMessagesDuration.Custom) put(RETENTION, retention.days.toString())
    }
    put(ROUND_SYNC, molly.roundSyncEnabled.toString())
    put(LOGGING, molly.logEnabled.toString())
    if (updateProfile != null) {
      put(UPDATES, molly.updateApkEnabled.toString())
      put(BETA, molly.updateApkIncludeBetaEnabled.toString())
    }
    if (CollieFlags.bluetoothVoiceNoteInput) put(BLUETOOTH, SignalStore.labs.bluetoothVoiceNoteInput.toString())
    DeviceChatSettings.capture(context, this)
  }

  private fun usbModes(mask: Int): String =
    UsbLockMode.entries.filter { mask and it.mask != 0 }.joinToString(",") { it.name }.ifEmpty { "none" }

  internal fun usbMask(value: String): Int? {
    if (value == "none") return 0
    if (value.length > 100) return null
    var mask = 0
    for (name in value.split(',')) {
      val mode = UsbLockMode.entries.find { it.name == name } ?: return null
      if (mask and mode.mask != 0) return null
      mask = mask or mode.mask
    }
    return mask
  }

  @WorkerThread
  internal fun validate(context: Context, key: String, value: String, provider: DeviceChatSettings.ProviderCheck = DeviceChatSettings.ProviderCheck(context)): String? {
    val enabled = value.toBooleanStrictOrNull()
    return when (key) {
      INACTIVITY, SCREEN_OFF, NOTIFICATIONS, ROUND_SYNC, LOGGING -> enabled?.toString()
      INACTIVITY_SECONDS -> value.toLongOrNull()?.takeIf { it > 0 }?.toString()
      SCREEN_SECONDS -> value.toLongOrNull()?.takeIf { it >= 0 }?.toString()
      USB -> usbMask(value)?.takeIf { CollieFlags.usbLock }?.let(::usbModes)
      BIOMETRIC -> enabled?.takeIf {
        !it || BiometricDialogFragment.checkBiometricAvailability(context, BiometricDialogFragment.BIOMETRIC_AUTHENTICATORS_ALLOWED) == BiometricManager.BIOMETRIC_SUCCESS
      }?.toString()
      BACKUP_AUTH -> enabled?.takeIf { !it || context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true }?.toString()
      PROXY -> DeviceProxy.parse(value)?.takeIf { it.type != ProxyType.ORBOT || AppDependencies.networkManager.isOrbotAvailable }?.encode()
      DELIVERY -> value.takeIf(DeviceDelivery::supported)
      RETENTION -> value.toIntOrNull()?.takeIf { CollieFlags.customMessageRetention && KeepMessagesDuration.isValidCustomDays(it) }?.toString()
      UPDATES -> enabled?.takeIf { updateProfile != null }?.toString()
      // The legacy preference cannot select another package's update feed.
      BETA -> enabled?.takeIf { updateProfile != null && (!it || updateProfile == CollieUpdateProfile.TRAILBLAZER_BETA) }?.toString()
      BLUETOOTH -> enabled?.takeIf {
        CollieFlags.bluetoothVoiceNoteInput && (!it || context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH))
      }?.toString()
      else -> when {
        key.startsWith(DeviceCallSettings.PREFIX) -> DeviceCallSettings.validate(key, value)
        key.startsWith("${DeviceChatSettings.TIMER}/") || key.startsWith("${DeviceChatSettings.TRANSLATION}/") || key.startsWith("${DeviceChatSettings.TEXT_ONLY}/") -> DeviceChatSettings.validate(key, value, provider)
        else -> null
      }
    }
  }

  fun dormant(context: Context, key: String): Boolean = when (key) {
    INACTIVITY, INACTIVITY_SECONDS, SCREEN_OFF, SCREEN_SECONDS, USB, NOTIFICATIONS -> !PlainTextKeyValueStore.passphraseLockEnabled
    ROUND_SYNC -> SignalStore.molly.roundSyncEnabled && !roundSyncReady(context)
    else -> false
  }

  private fun roundSyncReady(context: Context): Boolean = SignalStore.molly.roundSyncTaskId > 0 && RoundSyncBackupTrigger.isInstalled(context)

  fun warning(context: Context, key: String, current: String?, value: String): String? = when {
    current == value -> null
    key == RETENTION -> context.getString(R.string.SettingsImport__prune, value)
    key == PROXY -> DeviceProxy.parse(value)?.warning(context)
    key == DELIVERY -> context.getString(R.string.SettingsImport__delivery, value)
    key == ROUND_SYNC && value == "true" -> if (roundSyncReady(context)) context.getString(R.string.SettingsImport__round_sync) else context.getString(R.string.SettingsImport__round_sync_setup)
    key == LOGGING && value == "false" -> context.getString(R.string.SettingsImport__wipe_logs)
    key == BACKUP_AUTH && value == "false" -> context.getString(R.string.SettingsImport__backup_auth)
    key == BIOMETRIC && value == "false" -> context.getString(R.string.SettingsImport__biometrics)
    key.startsWith(DeviceCallSettings.PREFIX) -> DeviceCallSettings.warning(context, key, value)
    key.startsWith("${DeviceChatSettings.TRANSLATION}/") -> context.getString(R.string.SettingsImport__translation)
    dormant(context, key) -> context.getString(R.string.SettingsImport__dormant)
    else -> null
  }

  /** Revalidate at commit time, including local hardware, provider and recipient availability. */
  @WorkerThread
  fun apply(context: Context, changes: Map<String, String>): Set<String> {
    // A fresh provider check for this commit, shared by every entry in it.
    val provider = DeviceChatSettings.ProviderCheck(context)
    val selected = changes.mapNotNull { (key, value) -> validate(context, key, value, provider)?.let { key to it } }.toMap()
    val applied = DeviceCallSettings.apply(selected.filterKeys { it.startsWith(DeviceCallSettings.PREFIX) }).toMutableSet()
    val molly = SignalStore.molly
    for ((key, value) in selected) {
      when (key) {
        INACTIVITY -> molly.appInactivityLockEnabled = value.toBooleanStrict()
        INACTIVITY_SECONDS -> molly.appInactivityLockTimeout = value.toLong()
        // The process-wide USB receiver reads the current mask on each new connection.
        USB -> molly.usbLockModes = checkNotNull(usbMask(value))
        SCREEN_OFF -> molly.passphraseLockTrigger = molly.passphraseLockTrigger.withScreenOffTimeoutEnabled(value.toBooleanStrict())
        SCREEN_SECONDS -> molly.passphraseLockTimeout = value.toLong()
        BIOMETRIC -> {
          val enabled = value.toBooleanStrict()
          PlainTextKeyValueStore.biometricScreenLockEnabled = enabled
          ThreadUtil.runOnMainSync { ScreenLockController.enableAutoLock(enabled) }
        }
        NOTIFICATIONS -> PlainTextKeyValueStore.lockNotificationsEnabled = value.toBooleanStrict()
        BACKUP_AUTH -> BackupKeyAuthentication.setEnabled(context, value.toBooleanStrict())
        PROXY -> if (!checkNotNull(DeviceProxy.parse(value)).apply()) continue
        DELIVERY -> continue // Reconnect only after applying the selected route.
        RETENTION -> ManageStorageSettingsRepository().setKeepMessagesDuration(KeepMessagesDuration.Custom(value.toInt()))
        ROUND_SYNC -> molly.roundSyncEnabled = value.toBooleanStrict()
        LOGGING -> {
          molly.logEnabled = value.toBooleanStrict()
          if (molly.logEnabled) Log.setLogging(true) else Log.disableAndWipeLogs()
        }
        UPDATES -> molly.updateApkEnabled = value.toBooleanStrict()
        BETA -> molly.updateApkIncludeBetaEnabled = value.toBooleanStrict()
        BLUETOOTH -> SignalStore.labs.bluetoothVoiceNoteInput = value.toBooleanStrict()
        else -> if (key.startsWith(DeviceCallSettings.PREFIX) || !DeviceChatSettings.apply(context, key, value)) continue
      }
      applied += key
    }
    selected[DELIVERY]?.let { if (DeviceDelivery.apply(it)) applied += DELIVERY }
    if (UPDATES in applied || BETA in applied) {
      if (molly.updateApkEnabled) {
        ApkUpdateRefreshListener.scheduleIfAllowed(context)
        AppDependencies.jobManager.add(ApkUpdateJob())
      } else {
        ApkUpdateNotifications.dismissUpdatePrompt(context)
      }
    }
    if (INACTIVITY in applied || INACTIVITY_SECONDS in applied) ThreadUtil.runOnMainSync { KeyCachingService.onInactivitySettingsChanged() }
    if (SCREEN_OFF in applied || SCREEN_SECONDS in applied) ThreadUtil.runOnMainSync { KeyCachingService.onScreenOffSettingsChanged() }
    return applied
  }
}
