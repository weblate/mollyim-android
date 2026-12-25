/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.settings

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper

internal enum class SettingOwner { ACCOUNT, INSTALLATION }

internal data class SettingScope(
  val category: String,
  val portable: Boolean,
  val namespace: String,
  val owner: SettingOwner
)

internal object CollieSettingsSnapshot {
  val registry = mapOf(
    "collie_appearance.pref_theme_palette" to SettingScope("appearance", true, "shared", SettingOwner.INSTALLATION),
    "collie_appearance.pref_pure_black" to SettingScope("appearance", true, "shared", SettingOwner.INSTALLATION),
    "collie.chat_colors.system" to SettingScope("appearance", true, "shared", SettingOwner.ACCOUNT),
    "settings.web_link_preview_images" to SettingScope("chats_and_ui", true, "shared", SettingOwner.ACCOUNT),
    "pref_block_unknown" to SettingScope("privacy", true, "shared", SettingOwner.ACCOUNT),
    "pin.recovery_pin_guard_enabled" to SettingScope("privacy", true, "shared", SettingOwner.ACCOUNT),
    "pref_backup_interval" to SettingScope("backup_schedule", true, "android", SettingOwner.ACCOUNT),
    "pref_backup_max_files" to SettingScope("backup_schedule", true, "android", SettingOwner.ACCOUNT),
    "settings.swipeToReplyTowardStart" to SettingScope("chats_and_ui", true, "shared", SettingOwner.INSTALLATION),
    "collie.settings.swipeToArchive" to SettingScope("chats_and_ui", true, "shared", SettingOwner.INSTALLATION),
    "settings.storage.expire_timer_notices" to SettingScope("privacy", true, "shared", SettingOwner.ACCOUNT),
    "collie.notifications.redact_mentions_in_message_only" to SettingScope("privacy", true, "shared", SettingOwner.ACCOUNT),
    "voice_note_recording.keep_music_playing" to SettingScope("voice_notes", true, "android", SettingOwner.INSTALLATION),
    "settings.text_filters" to SettingScope("text_filters", true, "shared", SettingOwner.ACCOUNT),
    "collie.chat_folders.overlay.v1" to SettingScope("smart_chat_tabs", true, "shared", SettingOwner.ACCOUNT),
    "collie.reaction_notifications.rules.v1" to SettingScope("chats_and_ui", true, "shared", SettingOwner.ACCOUNT),
    "collie.reaction_notifications.per_chat.v1" to SettingScope("chats_and_ui", true, "shared", SettingOwner.ACCOUNT),
    "collie.reaction_notifications.per_profile.v1" to SettingScope("chats_and_ui", true, "shared", SettingOwner.ACCOUNT),
    "misc.group_hubs" to SettingScope("group_hubs", true, "shared", SettingOwner.ACCOUNT),
    "collie.group_admission.v1" to SettingScope("group_admission", true, "shared", SettingOwner.ACCOUNT),
    "collie.passphrase.inactivity" to SettingScope("lock_and_hardening", false, "android", SettingOwner.INSTALLATION),
    "collie.passphrase.usb_modes" to SettingScope("lock_and_hardening", false, "android", SettingOwner.INSTALLATION),
    "pref_passphrase_lock_policy" to SettingScope("lock_and_hardening", false, "android", SettingOwner.INSTALLATION),
    "pref_biometric_and_lock_notifications" to SettingScope("lock_and_hardening", false, "android", SettingOwner.INSTALLATION),
    "collie_backup_key_authentication" to SettingScope("lock_and_hardening", false, "android", SettingOwner.INSTALLATION),
    "collie.local_call_permissions" to SettingScope("call_safety", false, "android", SettingOwner.ACCOUNT),
    "network.proxy_and_delivery" to SettingScope("network_and_push", false, "android", SettingOwner.INSTALLATION),
    "settings.keep_messages_custom_days" to SettingScope("retention_and_storage", false, "android", SettingOwner.ACCOUNT),
    "pref_backup_round_sync_enabled" to SettingScope("retention_and_storage", false, "android", SettingOwner.ACCOUNT),
    "pref_log_and_apk_updates" to SettingScope("device_and_app", false, "android", SettingOwner.INSTALLATION),
    "labs.bluetooth_voice_note_input" to SettingScope("device_and_app", false, "android", SettingOwner.INSTALLATION),
    "settings.storage.expire_timer_notices.per_chat" to SettingScope("per_chat_overrides", false, "android", SettingOwner.ACCOUNT),
    "inline_translation" to SettingScope("per_chat_overrides", false, "android", SettingOwner.ACCOUNT),
    "collie.chat.text_only_mode" to SettingScope("per_chat_overrides", false, "android", SettingOwner.ACCOUNT)
  )

  private val mapper = ObjectMapper()
    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

  fun scope(key: String) = registry[key.substringBefore('/')]

  fun encode(values: Map<String, String>): ByteArray {
    val root = mapper.createObjectNode()
    root.put("version", 1)
    val shared = root.putObject("shared")
    val android = root.putObject("android")
    for ((key, value) in values) {
      val entry = requireNotNull(scope(key))
      (if (entry.namespace == "shared") shared else android).put(key, value)
    }
    return mapper.writeValueAsBytes(root)
  }

  fun decode(bytes: ByteArray): Map<String, String> {
    val root = mapper.readTree(bytes)
    require(root.path("version").isInt && root.path("version").intValue() == 1)
    val result = mutableMapOf<String, String>()
    for (namespace in listOf("shared", "android")) {
      val entries = root.path(namespace)
      require(entries.isObject)
      for ((key, value) in entries.fields()) {
        require(value.isTextual && key.length <= 2048 && result.size < 100_000)
        require(scope(key)?.namespace?.let { it == namespace } != false)
        require(result.put(key, value.textValue()) == null)
      }
    }
    return result
  }
}
