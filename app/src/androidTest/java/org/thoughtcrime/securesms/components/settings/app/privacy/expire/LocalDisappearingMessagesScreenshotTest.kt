/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.privacy.expire

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.appsettings.expiretimer.ExpireTimerSettingsScreen
import org.signal.appsettings.expiretimer.ExpireTimerSettingsState
import org.signal.appsettings.expiretimer.ExpireTimerSettingsTestTags
import org.signal.core.ui.compose.theme.SignalTheme
import java.io.File
import java.io.FileOutputStream
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/**
 * Deterministic API 35 UI verification and screenshot capture for device-local disappearing messages.
 */
@RunWith(AndroidJUnit4::class)
class LocalDisappearingMessagesScreenshotTest {

  @get:Rule
  val composeRule = createComposeRule()

  @Test
  fun recipientWithLocalCap_displaysLocalRowAndHelper_light() {
    composeRule.setContent {
      SignalTheme(isDarkMode = false) {
        ExpireTimerSettingsScreen(
          state = ExpireTimerSettingsState(
            mode = ExpireTimerSettingsState.Mode.RECIPIENT,
            initialTimer = 28.days,
            showLocalTimerSection = true,
            initialLocalTimer = 1.days
          ),
          onEvent = {}
        )
      }
    }

    composeRule.onNodeWithTag(ExpireTimerSettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(ExpireTimerSettingsTestTags.ROW_LOCAL_TIME))
    composeRule.onNodeWithTag(ExpireTimerSettingsTestTags.ROW_LOCAL_TIME).assertIsDisplayed()
    composeRule.onNodeWithTag(ExpireTimerSettingsTestTags.LOCAL_HELPER, useUnmergedTree = true).assertIsDisplayed()
    capture("local-disappearing-light.png")
  }

  @Test
  fun recipientWithLocalCap_displaysLocalRowAndHelper_dark() {
    composeRule.setContent {
      SignalTheme(isDarkMode = true) {
        ExpireTimerSettingsScreen(
          state = ExpireTimerSettingsState(
            mode = ExpireTimerSettingsState.Mode.RECIPIENT,
            initialTimer = 28.days,
            showLocalTimerSection = true,
            initialLocalTimer = 1.days
          ),
          onEvent = {}
        )
      }
    }

    composeRule.onNodeWithTag(ExpireTimerSettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(ExpireTimerSettingsTestTags.ROW_LOCAL_TIME))
    composeRule.onNodeWithTag(ExpireTimerSettingsTestTags.ROW_LOCAL_TIME).assertIsDisplayed()
    capture("local-disappearing-dark.png")
  }

  @Test
  fun nonAdminGroup_showsAdminBannerAndEditableLocalTimer() {
    composeRule.setContent {
      SignalTheme(isDarkMode = false) {
        ExpireTimerSettingsScreen(
          state = ExpireTimerSettingsState(
            mode = ExpireTimerSettingsState.Mode.RECIPIENT,
            initialTimer = 7.days,
            canEditSharedTimer = false,
            showLocalTimerSection = true,
            initialLocalTimer = 8.hours
          ),
          onEvent = {}
        )
      }
    }

    composeRule.onNodeWithTag(ExpireTimerSettingsTestTags.ADMIN_ONLY_BANNER).assertIsDisplayed()
    capture("local-disappearing-nonadmin-top.png")
    composeRule.onNodeWithTag(ExpireTimerSettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(ExpireTimerSettingsTestTags.ROW_LOCAL_TIME))
    composeRule.onNodeWithTag(ExpireTimerSettingsTestTags.ROW_LOCAL_TIME).assertIsDisplayed()
    capture("local-disappearing-nonadmin-bottom.png")
  }

  @Test
  fun localTimerDialog_rendersPresetsAndCustom() {
    composeRule.setContent {
      SignalTheme(isDarkMode = false) {
        ExpireTimerSettingsScreen(
          state = ExpireTimerSettingsState(
            mode = ExpireTimerSettingsState.Mode.RECIPIENT,
            initialTimer = 28.days,
            showLocalTimerSection = true,
            initialLocalTimer = 1.days,
            dialog = ExpireTimerSettingsState.Dialog.LocalTimer
          ),
          onEvent = {}
        )
      }
    }

    composeRule.onNodeWithTag(ExpireTimerSettingsTestTags.localPreset(1.hours)).assertIsDisplayed()
    capture("local-disappearing-dialog.png", useLastRoot = true)
  }

  private fun capture(fileName: String, useLastRoot: Boolean = false) {
    composeRule.waitForIdle()
    val root = if (useLastRoot) composeRule.onAllNodes(isRoot()).onLast() else composeRule.onRoot()
    val bitmap = root.captureToImage().asAndroidBitmap()
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val outDir = File(instrumentation.targetContext.getExternalFilesDir(null), "local-disappearing-screenshots")
    outDir.mkdirs()
    val outFile = File(outDir, fileName)
    FileOutputStream(outFile).use { stream ->
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
    }
    bitmap.recycle()
  }
}
