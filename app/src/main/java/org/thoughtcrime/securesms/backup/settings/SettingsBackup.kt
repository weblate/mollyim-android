/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.settings

import android.content.Context
import android.net.Uri
import org.signal.core.util.Base64
import org.thoughtcrime.securesms.backup.v2.local.SnapshotFileSystem
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.security.GeneralSecurityException

internal object SettingsBackup {
  private fun prefs(context: Context) = context.getSharedPreferences("collie_settings_backup_local", Context.MODE_PRIVATE)

  val categories = CollieSettingsSnapshot.registry.values.associate { it.category to it.portable }

  fun automatic(context: Context): Set<String> = prefs(context).getStringSet("automatic", emptySet()).orEmpty().filterTo(mutableSetOf()) { categories[it] == false }

  fun setAutomatic(context: Context, categories: Set<String>) {
    check(CollieFlags.settingsBackup)
    require(categories.all { this.categories[it] == false })
    prefs(context).edit().putStringSet("automatic", categories.toSet()).apply()
  }

  fun restoreSummary(context: Context): String? = prefs(context).getString("summary", null)

  fun companionUri(context: Context): Uri? = prefs(context).getString("companion", null)?.let(Uri::parse)

  fun dismissSummary(context: Context) {
    prefs(context).edit().remove("summary").remove("companion").apply()
  }

  private fun capture(context: Context, selected: Set<String>): Map<String, String> {
    val result = mutableMapOf<String, String>()
    for (portable in listOf(true, false)) {
      if (selected.none { categories[it] == portable }) continue
      val settings = if (portable) PortableSettings.capture(context) else DeviceSettings.capture(context)
      for ((key, value) in settings) {
        val scope = CollieSettingsSnapshot.scope(key) ?: continue
        if (scope.portable == portable && scope.category in selected) result[key] = value
      }
    }
    return result
  }

  private fun recovery(bytes: ByteArray, companion: Boolean, encrypt: Boolean, backupId: ByteArray? = null): ByteArray {
    val key = SignalStore.backup.messageBackupKey
    return SettingsCipher.recovery(bytes, key.value, backupId ?: key.deriveBackupId(SignalStore.account.requireAci()).value, companion, encrypt)
  }

  /**
   * A companion is bound to its backup's ID, which differs from this device's derived ID when the restored
   * backup came from another ACI. The saved ID outlives the restore notice, so the file can be picked later.
   */
  private fun openCompanion(context: Context, encrypted: ByteArray): ByteArray {
    return try {
      recovery(encrypted, companion = true, encrypt = false)
    } catch (e: GeneralSecurityException) {
      val restoredId = prefs(context).getString("companion_backup_id", null) ?: throw e
      recovery(encrypted, companion = true, encrypt = false, backupId = Base64.decode(restoredId))
    }
  }

  fun sidecar(context: Context): ByteArray {
    check(CollieFlags.settingsBackup)
    return recovery(CollieSettingsSnapshot.encode(capture(context, categories.filterValues { it }.keys)), companion = false, encrypt = true)
  }

  fun write(context: Context, snapshot: SnapshotFileSystem) {
    if (!CollieFlags.settingsBackup) return
    snapshot.writeSettings(sidecar(context), companion = false)
    val selected = automatic(context)
    if (selected.isNotEmpty()) {
      val bytes = CollieSettingsSnapshot.encode(capture(context, selected))
      snapshot.writeSettings(recovery(bytes, companion = true, encrypt = true), companion = true)
    }
  }

  fun restore(
    context: Context,
    snapshot: SnapshotFileSystem,
    key: ByteArray,
    backupId: ByteArray,
    secondaryAccount: Boolean = false
  ) {
    if (!CollieFlags.settingsBackup) return
    val editor = prefs(context).edit().remove("summary").remove("companion")
    val notes = mutableListOf<String>()
    try {
      val data = snapshot.settingsInputStream()?.use { SettingsCipher.readBounded(it) }
      if (data != null) {
        val bytes = SettingsCipher.recovery(data, key, backupId, companion = false, encrypt = false)
        val preview = diff(context, bytes, portableOnly = true)
        val (autoApply, deferredInstall) = if (secondaryAccount) {
          preview.changes.partition { CollieSettingsSnapshot.scope(it.key)?.owner == SettingOwner.ACCOUNT }
        } else {
          preview.changes to emptyList()
        }
        val restored = CollieSettingsApplier.apply(context, preview, autoApply.mapTo(mutableSetOf()) { it.key })
        val names = restored.keys.mapNotNull { CollieSettingsSnapshot.scope(it)?.category }.distinct()
        if (names.isNotEmpty()) notes += "Restored " + names.joinToString { it.replace('_', ' ') }
        if (deferredInstall.isNotEmpty()) notes += "Installation settings were kept unchanged for this account"
        if (restored.skipped > 0) notes += "Skipped: ${restored.skipped}"
      }
    } catch (_: Exception) {
      notes += "Some Collie settings could not be restored. Your messages were restored."
    }
    try {
      snapshot.settingsCompanionUri()?.let {
        editor.putString("companion", it.toString())
        editor.putString("companion_backup_id", Base64.encodeWithPadding(backupId))
        notes += "Device-specific settings backup found"
      }
    } catch (_: Exception) {
      notes += "Could not check for a device-specific settings backup."
    }
    if (notes.isNotEmpty()) editor.putString("summary", notes.joinToString("\n"))
    editor.apply()
  }

  fun export(context: Context, uri: Uri, categories: Set<String>, passphrase: CharArray) {
    check(CollieFlags.settingsBackup)
    require(uri.scheme == "content" && categories.isNotEmpty() && this.categories.keys.containsAll(categories))
    val encrypted = SettingsCipher.passphrase(CollieSettingsSnapshot.encode(capture(context, categories)), passphrase, true)
    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(encrypted) }
  }

  fun preview(context: Context, uri: Uri, passphrase: CharArray): SettingsPreview {
    check(CollieFlags.settingsBackup)
    require(uri.scheme == "content")
    val encrypted = requireNotNull(context.contentResolver.openInputStream(uri)).use { SettingsCipher.readBounded(it) }
    val bytes = if (passphrase.isEmpty()) openCompanion(context, encrypted) else SettingsCipher.passphrase(encrypted, passphrase, false)
    return diff(context, bytes, portableOnly = false)
  }

  private fun diff(context: Context, bytes: ByteArray, portableOnly: Boolean): SettingsPreview {
    val imported = CollieSettingsSnapshot.decode(bytes)
    val provider = DeviceChatSettings.ProviderCheck(context)
    return SettingsDiff.preview(
      imported,
      portableOnly,
      canonicalKey = { StableRecipientKeys.canonicalKey(it) },
      current = { capture(context, it) },
      validate = { key, value, portable ->
        if (portable) PortableSettings.validate(context, key, value) else DeviceSettings.validate(context, key, value, provider)
      },
      warning = { key, current, value -> DeviceSettings.warning(context, key, current, value) }
    )
  }

  fun apply(context: Context, preview: SettingsPreview, selected: Set<String>): SettingsResult {
    check(CollieFlags.settingsBackup)
    val live = capture(context, preview.changes.filter { it.key in selected }.mapTo(mutableSetOf()) { it.category })
    require(preview.changes.none { it.key in selected && live[it.key] != it.current }) { "Settings changed. Review the file again." }
    val outcome = CollieSettingsApplier.apply(context, preview, selected)
    val dormant = outcome.keys.count { CollieSettingsSnapshot.scope(it)?.portable == false && DeviceSettings.dormant(context, it) }
    return SettingsResult(outcome.keys.size - dormant, preview.changes.count { it.key !in selected }, dormant, outcome.skipped)
  }
}

private object CollieSettingsApplier {
  data class Outcome(val keys: Set<String>, val skipped: Int)

  fun apply(context: Context, preview: SettingsPreview, selected: Set<String>): Outcome {
    val requested = preview.changes.filter { it.key in selected }
    val (portable, device) = requested.partition { CollieSettingsSnapshot.scope(it.key)?.portable == true }
    val applied = mutableSetOf<String>()
    if (portable.isNotEmpty()) applied += PortableSettings.apply(context, portable.associate { it.key to it.value })
    if (device.isNotEmpty()) applied += DeviceSettings.apply(context, device.associate { it.key to it.value })
    return Outcome(applied, preview.skipped + requested.size - applied.size)
  }
}
