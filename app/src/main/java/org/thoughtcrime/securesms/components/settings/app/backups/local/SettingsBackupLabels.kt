/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.backups.local

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.settings.StableRecipientKeys
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.recipients.Recipient
import org.signal.core.ui.R as CoreUiR

@Composable
internal fun categoryTitle(category: String): String {
  val id = when (category) {
    "appearance" -> R.string.SettingsBackup__appearance
    "backup_schedule" -> R.string.SettingsBackup__backup_schedule
    "call_safety" -> R.string.SettingsBackup__call_safety
    "chats_and_ui" -> R.string.SettingsBackup__chats_and_ui
    "device_and_app" -> R.string.SettingsBackup__device_and_app
    "group_admission" -> R.string.SettingsBackup__group_admission
    "group_hubs" -> R.string.SettingsBackup__group_hubs
    "lock_and_hardening" -> R.string.SettingsBackup__lock_and_hardening
    "network_and_push" -> R.string.SettingsBackup__network_and_push
    "per_chat_overrides" -> R.string.SettingsBackup__per_chat_overrides
    "privacy" -> R.string.SettingsBackup__privacy
    "retention_and_storage" -> R.string.SettingsBackup__retention_and_storage
    "smart_chat_tabs" -> R.string.SettingsBackup__smart_chat_tabs
    "text_filters" -> R.string.SettingsBackup__text_filters
    "voice_notes" -> R.string.SettingsBackup__voice_notes
    else -> return category.replace('_', ' ')
  }
  return stringResource(id)
}

internal fun categoryDescription(category: String): Int? = when (category) {
  "call_safety" -> R.string.SettingsBackup__call_safety_note
  "device_and_app" -> R.string.SettingsBackup__device_and_app_note
  "lock_and_hardening" -> R.string.SettingsBackup__lock_and_hardening_note
  "network_and_push" -> R.string.SettingsBackup__network_and_push_note
  "per_chat_overrides" -> R.string.SettingsBackup__per_chat_overrides_note
  "retention_and_storage" -> R.string.SettingsBackup__retention_and_storage_note
  else -> null
}

private fun settingName(name: String): Int? = when (name) {
  "collie_appearance.pref_theme_palette" -> R.string.SettingsBackup__palette
  "collie_appearance.pref_pure_black" -> R.string.SettingsBackup__pure_black
  "collie.chat_colors.system" -> R.string.SettingsBackup__colors
  "settings.web_link_preview_images" -> R.string.SettingsBackup__links
  "pref_block_unknown" -> R.string.SettingsBackup__unknown
  "pin.recovery_pin_guard_enabled" -> R.string.SettingsBackup__pin
  "pref_backup_interval" -> R.string.SettingsBackup__interval
  "pref_backup_max_files" -> R.string.SettingsBackup__maximum
  "settings.swipeToReplyTowardStart" -> R.string.SettingsBackup__reply
  "collie.settings.swipeToArchive" -> R.string.SettingsBackup__archive
  "settings.storage.expire_timer_notices" -> R.string.SettingsBackup__notices
  "collie.notifications.redact_mentions_in_message_only" -> R.string.SettingsBackup__redact_notification_mentions
  "voice_note_recording.keep_music_playing" -> R.string.SettingsBackup__music
  "settings.text_filters" -> R.string.SettingsBackup__text_filters
  "collie.chat_folders.overlay.v1" -> R.string.SettingsBackup__smart_chat_tabs
  "misc.group_hubs" -> R.string.SettingsBackup__group_hubs
  "collie.group_admission.v1" -> R.string.SettingsBackup__group_admission
  "collie.passphrase.inactivity" -> R.string.SettingsBackup__inactivity
  "collie.passphrase.usb_modes" -> R.string.SettingsBackup__usb
  "pref_passphrase_lock_policy" -> R.string.SettingsBackup__policy
  "pref_biometric_and_lock_notifications" -> R.string.SettingsBackup__biometric
  "collie_backup_key_authentication" -> R.string.SettingsBackup__auth
  "collie.local_call_permissions" -> R.string.SettingsBackup__call_safety
  "network.proxy_and_delivery" -> R.string.SettingsBackup__network
  "settings.keep_messages_custom_days" -> R.string.SettingsBackup__retention
  "pref_backup_round_sync_enabled" -> R.string.SettingsBackup__sync
  "pref_log_and_apk_updates" -> R.string.SettingsBackup__logs
  "labs.bluetooth_voice_note_input" -> R.string.SettingsBackup__bluetooth
  "settings.storage.expire_timer_notices.per_chat" -> R.string.SettingsBackup__notices
  "inline_translation" -> R.string.SettingsBackup__translation
  else -> null
}

private fun optionName(name: String): Int? = when (name) {
  "allCallingDisabled" -> R.string.SettingsBackup__allCallingDisabled
  "directDefault" -> R.string.SettingsBackup__directDefault
  "groupDefault" -> R.string.SettingsBackup__groupDefault
  "onDemandCalling" -> R.string.SettingsBackup__onDemandCalling
  "seconds" -> R.string.SettingsBackup__seconds
  "screenOff" -> R.string.SettingsBackup__screenOff
  "biometric" -> R.string.SettingsBackup__biometric_lock
  "lockNotifications" -> R.string.SettingsBackup__lockNotifications
  "proxy" -> R.string.SettingsBackup__proxy
  "delivery" -> R.string.SettingsBackup__delivery
  "logging" -> R.string.SettingsBackup__logging
  "autoUpdate" -> R.string.SettingsBackup__autoUpdate
  "includeBeta" -> R.string.SettingsBackup__includeBeta
  else -> null
}

@Composable
internal fun settingTitle(key: String): String {
  val base = key.substringBefore('/')
  val suffix = key.substringAfter('/', "")
  val label = settingName(base)?.let { stringResource(it) } ?: base
  if (suffix.isEmpty() || suffix == "enabled") return label
  val option = optionName(suffix)
  if (option != null) {
    return if (suffix == "seconds") "$label · ${stringResource(option)}" else stringResource(option)
  }
  val context = LocalContext.current
  val name by produceState<String?>(null, key) {
    value = withContext(Dispatchers.IO) {
      if (base == "collie.chat_folders.overlay.v1") {
        SignalDatabase.chatFolders.getCurrentChatFolders().find { it.chatFolderId.toString() == suffix }?.name
      } else {
        StableRecipientKeys.resolve(suffix)?.let { Recipient.resolved(it).getDisplayName(context) }
      }
    }
  }
  return "$label · ${name ?: suffix}"
}

@Composable
internal fun displayValue(key: String, raw: String?): String {
  if (raw == null) return stringResource(R.string.SettingsBackup__default)
  return when {
    key.startsWith("settings.text_filters") -> raw
    raw == "true" -> stringResource(R.string.NotificationProfilesFragment__on)
    raw == "false" -> stringResource(R.string.NotificationProfileDetails__off)
    raw == "ALLOW" -> stringResource(R.string.SettingsBackup__allow)
    raw == "BLOCK" -> stringResource(R.string.SettingsBackup__block)
    key == "settings.keep_messages_custom_days" && raw.toIntOrNull() != null -> pluralStringResource(CoreUiR.plurals.expiration_days, raw.toInt(), raw.toInt())
    key == "pref_backup_interval" && raw.toLongOrNull()?.rem(3600000L) == 0L -> {
      val hours = (raw.toLong() / 3600000L).toInt()
      pluralStringResource(CoreUiR.plurals.expiration_hours, hours, hours)
    }
    key == "network.proxy_and_delivery/proxy" -> {
      val proxy = JSONObject(raw)
      "${proxy.getString("type")} · ${proxy.getString("host")}:${proxy.getInt("port")}"
    }
    else -> raw
  }
}
