/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.settings

import androidx.documentfile.provider.DocumentFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.thoughtcrime.securesms.backup.v2.local.SnapshotFileSystem
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.util.UUID

class SettingsSidecarDeviceTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)

  @Test
  fun restoreRequiresAuthenticPortableSettingsAndNeverAppliesCompanion() {
    val context = harness.context
    val root = File(context.cacheDir, UUID.randomUUID().toString())
    check(root.mkdir())
    val snapshot = SnapshotFileSystem(context, DocumentFile.fromFile(root))
    val original = SignalStore.molly.blockUnknownEnabled
    val key = ByteArray(32) { 5 }
    val id = ByteArray(16) { 7 }
    val data = CollieSettingsSnapshot.encode(mapOf("pref_block_unknown" to (!original).toString()))
    try {
      SettingsBackup.restore(context, snapshot, key, id)
      assertNull(SettingsBackup.restoreSummary(context))
      snapshot.writeSettings(SettingsCipher.recovery(data, key, id, true, true), companion = true)
      SettingsBackup.restore(context, snapshot, key, id)
      assertEquals(original, SignalStore.molly.blockUnknownEnabled)
      if (CollieFlags.settingsBackup) assertNotNull(SettingsBackup.companionUri(context))

      snapshot.writeSettings(SettingsCipher.recovery(data, key, id, false, true), companion = false)
      SettingsBackup.restore(context, snapshot, ByteArray(32), id)
      assertEquals(original, SignalStore.molly.blockUnknownEnabled)
      if (CollieFlags.settingsBackup) assertTrue(SettingsBackup.restoreSummary(context).orEmpty().contains("could not be restored"))

      SettingsBackup.restore(context, snapshot, key, id)
      assertEquals(if (CollieFlags.settingsBackup) !original else original, SignalStore.molly.blockUnknownEnabled)
    } finally {
      SignalStore.molly.blockUnknownEnabled = original
      SettingsBackup.dismissSummary(context)
      root.deleteRecursively()
    }
  }
}
