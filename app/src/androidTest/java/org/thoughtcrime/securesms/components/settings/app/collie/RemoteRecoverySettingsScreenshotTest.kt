/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.collie

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.appsettings.collie.RemoteRecoverySettingsScreen
import org.signal.appsettings.collie.RemoteRecoverySettingsState
import org.signal.appsettings.collie.RemoteRecoverySettingsTestTags
import org.signal.core.ui.compose.theme.SignalTheme

/**
 * Targeted Compose instrumentation test using synthetic data only for verifying
 * the initial Remote Recovery settings screen and the enrollment origin dialog.
 */
@RunWith(AndroidJUnit4::class)
class RemoteRecoverySettingsScreenshotTest {

  @get:Rule
  val composeRule = createComposeRule()

  @Test
  fun initialSettingsAndEnrollmentDialogRenderWithSyntheticData() {
    val syntheticState = RemoteRecoverySettingsState(
      isLoading = false,
      isCorrupt = false,
      lockEnabled = true,
      eraseEnabled = true,
      eraseAfterUnlinkConsented = true,
      passphraseLockReady = true,
      product = "collieim-android-trailblazer",
      installationId = "11111111-2222-4333-8444-555555555555",
      enrollmentGeneration = 1L,
      hasControllerKey = true,
      controllerLabel = "Synthetic Controller",
      controllerKeyFingerprint = "0123-4567-89AB-CDEF-0123-4567",
      deviceKeyFingerprint = "89AB-CDEF-0123-4567-89AB-CDEF",
    )

    composeRule.setContent {
      SignalTheme {
        RemoteRecoverySettingsScreen(
          state = syntheticState,
          onEvent = {},
        )
      }
    }

    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(RemoteRecoverySettingsTestTags.ROW_FINGERPRINT))
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_FINGERPRINT).assertIsDisplayed()
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(RemoteRecoverySettingsTestTags.ROW_DEVICE_FINGERPRINT))
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_DEVICE_FINGERPRINT).assertIsDisplayed()
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(RemoteRecoverySettingsTestTags.ROW_CHECK_NOW))
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_CHECK_NOW).assertIsDisplayed()

    // Open enrollment dialog and confirm only HTTPS origin is requested (no manual IDs).
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(RemoteRecoverySettingsTestTags.ROW_ENROLL_DEVICE))
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_ENROLL_DEVICE).performClick()
    composeRule.onNodeWithText("Recovery HTTPS origin").assertIsDisplayed()
  }
}
