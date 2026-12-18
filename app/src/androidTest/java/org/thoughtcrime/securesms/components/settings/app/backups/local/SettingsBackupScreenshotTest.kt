/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.backups.local

import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.settings.SettingsBackup
import org.thoughtcrime.securesms.backup.settings.SettingsChange
import org.thoughtcrime.securesms.backup.settings.SettingsPreview
import org.thoughtcrime.securesms.backup.settings.SettingsResult
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise the real screens with an offline preview, without changing actual retention or call policy. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35, maxSdkVersion = 35)
class SettingsBackupScreenshotTest {
  @get:Rule(order = 0) val animations = DisableAnimationsRule()
  @get:Rule(order = 1) val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)
  @get:Rule(order = 2) val compose = createAndroidComposeRule<ComponentActivity>()

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private fun label(id: Int) = harness.context.getString(id)
  private fun node(id: Int) = compose.onNodeWithText(label(id))

  @Test
  fun restoreRequiresReviewAndOnlyConfirmedChangesAreApplied() {
    assumeTrue(CollieFlags.settingsBackup)
    val direct = SettingsChange("collie.local_call_permissions/directDefault", "call_safety", "BLOCK", "ALLOW", "Allows incoming calls and ends any active call.")
    val retention = SettingsChange("settings.keep_messages_custom_days", "retention_and_storage", "365", "30", "Messages older than 30 days will be pruned on the next trim.")
    val selection = SettingsSelection(SettingsPreview(listOf(direct, retention), skipped = 2))
    var applied: Set<String>? = null
    compose.setContent {
      SignalTheme {
        var route by remember { mutableStateOf<SettingsBackupRoute?>(null) }
        var result by remember { mutableStateOf<SettingsResult?>(null) }
        val open: (SettingsBackupRoute) -> Unit = { route = it }
        when {
          result != null -> SettingsResultScreen(requireNotNull(result), setOf(direct.key)) {}
          route == SettingsBackupRoute.COMPANION -> SettingsPreviewScreen(selection, { route = null }) {
            applied = it
            result = SettingsResult(it.size, selection.preview.changes.size - it.size, 0, selection.preview.skipped)
          }
          else -> BackupScreen(R.string.RemoteBackupsSettingsFragment__on_device_backups, {}) {
            item {
              SettingsRestoreCard(
                SettingsRestore("Restored appearance, privacy and group invitations.\nDevice-specific settings backup found", companionFound = true, hasHeldGroups = true) {},
                open
              )
            }
            item { SettingsBackupRows(true, open) }
          }
        }
      }
    }

    node(R.string.SettingsBackup__held).assertIsDisplayed()
    capture("restore")
    node(R.string.SettingsBackup__review).performClick()
    node(R.string.SettingsBackup__directDefault).assertIsOn()
    node(R.string.SettingsBackup__call_safety).performClick()
    node(R.string.SettingsBackup__directDefault).assertIsOff()
    node(R.string.SettingsBackup__call_safety).performClick()
    capture("preview")
    compose.onNode(hasScrollAction()).performScrollToNode(hasText(label(R.string.SettingsBackup__retention)))
    node(R.string.SettingsBackup__retention).assertIsOn().performClick()
    node(R.string.SettingsBackup__keep).assertIsDisplayed()
    capture("keep-current")
    node(R.string.SettingsBackup__review_changes).performClick()
    node(R.string.SettingsBackup__apply).assertIsNotEnabled()
    compose.onNodeWithText(requireNotNull(retention.warning)).assertDoesNotExist()
    assertEquals(null, applied)
    capture("confirmation")
    node(R.string.SettingsBackup__acknowledge).performClick()
    node(R.string.SettingsBackup__apply).assertIsEnabled().performClick()
    node(R.string.SettingsBackup__complete).assertIsDisplayed()
    assertEquals(setOf(direct.key), applied)
    capture("result")
  }

  @Test
  fun automaticCopiesAreOptInAndPortableSettingsCanBeExportedSeparately() {
    assumeTrue(CollieFlags.settingsBackup)
    val categories = SettingsBackup.categories
    val device = categories.filterValues { !it }.keys
    var saved = emptySet<String>()
    compose.setContent {
      SignalTheme {
        var automatic by remember { mutableStateOf(true) }
        var selection by remember(automatic) { mutableStateOf(if (automatic) emptySet() else device) }
        CategoryScreen(automatic, categories, emptySet(), selection, { selection = it }, null, {}) {
          saved = selection
          automatic = false
        }
      }
    }
    node(R.string.SettingsBackup__auto_start).assertIsNotEnabled()
    node(R.string.SettingsBackup__lock_and_hardening).assertIsOff().performClick()
    capture("automatic")
    node(R.string.SettingsBackup__auto_start).assertIsEnabled().performClick()
    node(R.string.SettingsBackup__export).assertIsDisplayed()
    assertEquals(setOf("lock_and_hardening"), saved)
    capture("export")
    compose.onNode(hasScrollAction()).performScrollToNode(hasText(label(R.string.SettingsBackup__appearance)))
    node(R.string.SettingsBackup__appearance).assertIsOff().performClick().assertIsOn()
    capture("portable")
  }

  private fun capture(name: String) {
    compose.waitForIdle()
    val window = compose.activity.window
    val secure = WindowManager.LayoutParams.FLAG_SECURE
    val wasSecure = compose.runOnUiThread { window.attributes.flags and secure != 0 }
    try {
      val committed = CountDownLatch(1)
      compose.runOnUiThread {
        if (wasSecure) window.clearFlags(secure)
        window.decorView.viewTreeObserver.registerFrameCommitCallback { committed.countDown() }
        window.decorView.postInvalidateOnAnimation()
      }
      assertTrue(committed.await(10, TimeUnit.SECONDS))
      instrumentation.uiAutomation.waitForIdle(500, 5000)
      val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
      try {
        val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
        for (root in listOfNotNull(harness.context.getExternalFilesDir(null), output).distinct()) {
          val directory = File(root, "settings-backup")
          assertTrue(directory.isDirectory || directory.mkdirs())
          File(directory, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
      } finally {
        bitmap.recycle()
      }
    } finally {
      if (wasSecure) compose.runOnUiThread { window.addFlags(secure) }
    }
  }
}
