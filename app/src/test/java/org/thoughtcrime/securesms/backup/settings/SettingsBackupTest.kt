/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.settings

import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.signal.archive.proto.AccountData
import org.signal.archive.proto.BackupInfo
import org.signal.archive.proto.Frame
import org.signal.archive.proto.Recipient
import org.signal.archive.proto.Self
import org.signal.archive.stream.EncryptedBackupWriter
import org.signal.core.models.backup.BackupId
import org.signal.core.models.backup.MessageBackupKey
import org.signal.libsignal.messagebackup.BackupKey
import org.signal.libsignal.messagebackup.MessageBackup
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.security.GeneralSecurityException
import org.signal.libsignal.messagebackup.MessageBackupKey as LibSignalKey

class SettingsBackupTest {
  private val key = ByteArray(32) { 1 }
  private val id = ByteArray(16) { 2 }
  private val entries = mapOf("pref_block_unknown" to "true", "pref_backup_interval" to "86400")
  private val payload = CollieSettingsSnapshot.encode(entries)

  @Test
  fun automaticRestoreRejectsDeviceAndUnknownKeysBeforeCallingAdapters() {
    val preview = SettingsDiff.preview(
      entries + mapOf("network.proxy_and_delivery/host" to "example.org", "unifiedpush.state" to "invalid"),
      portableOnly = true,
      current = {
        assertEquals(setOf("privacy", "backup_schedule"), it)
        emptyMap()
      },
      validate = { _, value, portable -> check(portable); value },
      warning = { _, _, _ -> error("Device setting reached automatic restore") }
    )
    assertEquals(2, preview.skipped)
    assertEquals(entries, preview.changes.associate { it.key to it.value })
  }

  @Test
  fun previewOmitsEqualValuesCountsInvalidOnesAndShowsImpact() {
    val key = "settings.keep_messages_custom_days"
    val preview = SettingsDiff.preview(
      entries + (key to "30"),
      portableOnly = false,
      current = { mapOf("pref_block_unknown" to "true", key to "90") },
      validate = { name, value, _ -> value.takeUnless { name == "pref_backup_interval" } },
      warning = { _, old, new -> "Trim from $old to $new" }
    )
    assertEquals(1, preview.skipped)
    assertEquals(SettingsChange(key, "retention_and_storage", "90", "30", "Trim from 90 to 30"), preview.changes.single())
  }

  @Test
  fun independentSidecarVector() {
    // Node crypto.hkdfSync + createCipheriv with fixed nonce 03 repeated 12 times.
    val wire = Base64.getDecoder().decode("Q1NFVAEDAwMDAwMDAwMDAwODIbq+jVnXHbdh8/hyRAVhbYKXF2DNzY3Vlc/eBaD81zn9EBdiV8PPfQs9uvkymsE5mi4y4iWLzKbE1Ir7fu0fSdKxP+PL")
    assertEquals(emptyMap<String, String>(), CollieSettingsSnapshot.decode(SettingsCipher.recovery(wire, key, id, false, false)))
  }

  @Test
  fun sidecarAndCompanionAuthenticateContentAccountAndPurpose() {
    for (companion in listOf(false, true)) {
      val wire = SettingsCipher.recovery(payload, key, id, companion, true)
      assertFalse(wire.contentEquals(SettingsCipher.recovery(payload, key, id, companion, true)))
      assertEquals(entries, CollieSettingsSnapshot.decode(SettingsCipher.recovery(wire, key, id, companion, false)))
      assertThrows(GeneralSecurityException::class.java) { SettingsCipher.recovery(wire, key, ByteArray(16), companion, false) }
      assertThrows(IllegalArgumentException::class.java) { SettingsCipher.recovery(wire, key, id, !companion, false) }
      wire[wire.lastIndex] = wire.last().inc()
      assertThrows(GeneralSecurityException::class.java) { SettingsCipher.recovery(wire, key, id, companion, false) }
    }
  }

  @Test
  fun passwordExportRequiresOriginalPassword() {
    val password = "a test passphrase".toCharArray()
    val wire = SettingsCipher.passphrase(payload, password, true)
    assertArrayEquals(payload, SettingsCipher.passphrase(wire, password, false))
    assertThrows(GeneralSecurityException::class.java) { SettingsCipher.passphrase(wire, "wrong passphrase".toCharArray(), false) }
  }

  @Test
  fun rejectsUnknownExportKeysWrongNamespaceAndOversizedInputs() {
    assertThrows(IllegalArgumentException::class.java) { CollieSettingsSnapshot.encode(mapOf("unifiedpush.state" to "secret")) }
    assertThrows(IllegalArgumentException::class.java) {
      CollieSettingsSnapshot.decode("""{"version":1,"shared":{"pref_backup_interval":"1"},"android":{}}""".toByteArray())
    }
    assertThrows(IllegalArgumentException::class.java) { SettingsCipher.readBounded(payload.inputStream(), 4) }
  }

  @Test
  fun signalCanValidateMainAlongsideSettings() {
    val main = ByteArrayOutputStream()
    EncryptedBackupWriter.createForLocalOrLinking(
      key = MessageBackupKey(key),
      backupId = BackupId(id),
      outputStream = main,
      append = { main.write(it) }
    ).use { writer ->
      writer.write(BackupInfo(version = 1, backupTimeMs = 1750000000000L, mediaRootBackupKey = ByteArray(32).toByteString()))
      val never = AccountData.AutoDownloadSettings.AutoDownloadOption.NEVER
      val settings = AccountData.AccountSettings(
        phoneNumberSharingMode = AccountData.PhoneNumberSharingMode.NOBODY,
        defaultSentMediaQuality = AccountData.SentMediaQuality.STANDARD,
        appTheme = AccountData.AppTheme.SYSTEM,
        callsUseLessDataSetting = AccountData.CallsUseLessDataSetting.NEVER,
        autoDownloadSettings = AccountData.AutoDownloadSettings(images = never, audio = never, video = never, documents = never),
        unreadBadgeType = AccountData.AccountSettings.UnreadBadgeType.UNREAD_MESSAGES
      )
      writer.write(Frame(account = AccountData(profileKey = ByteArray(32).toByteString(), givenName = "Test", accountSettings = settings)))
      writer.write(Frame(recipient = Recipient(id = 1, self = Self())))
    }
    val snapshot = mapOf("main" to main.toByteArray(), "collie-settings" to SettingsCipher.recovery(payload, key, id, false, true))
    val bytes = snapshot.getValue("main")
    MessageBackup.validate(LibSignalKey(BackupKey(key), id, null), MessageBackup.Purpose.REMOTE_BACKUP, { bytes.inputStream() }, bytes.size.toLong())
  }

  @Test
  fun registryAssignsAccountAndInstallationOwners() {
    val installation = listOf(
      "collie_appearance.pref_theme_palette",
      "collie_appearance.pref_pure_black",
      "collie.passphrase.inactivity",
      "collie.passphrase.usb_modes",
      "network.proxy_and_delivery",
      "pref_log_and_apk_updates"
    )
    val account = listOf(
      "pref_block_unknown",
      "pin.recovery_pin_guard_enabled",
      "misc.group_hubs",
      "collie.local_call_permissions",
      "settings.keep_messages_custom_days",
      "settings.storage.expire_timer_notices.per_chat",
      "collie.chat.text_only_mode"
    )
    installation.forEach { key ->
      assertEquals(key, SettingOwner.INSTALLATION, CollieSettingsSnapshot.scope(key)?.owner)
    }
    account.forEach { key ->
      assertEquals(key, SettingOwner.ACCOUNT, CollieSettingsSnapshot.scope(key)?.owner)
    }
  }
}
