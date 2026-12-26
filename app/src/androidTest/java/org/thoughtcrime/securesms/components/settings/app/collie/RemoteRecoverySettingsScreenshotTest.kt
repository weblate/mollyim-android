/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.collie

import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.appsettings.collie.RemoteRecoverySettingsEvent
import org.signal.appsettings.collie.RemoteRecoverySettingsScreen
import org.signal.appsettings.collie.RemoteRecoverySettingsState
import org.signal.appsettings.collie.RemoteRecoverySettingsTestTags
import org.signal.appsettings.collie.RemoteRecoveryStatus
import org.signal.core.ui.compose.theme.SignalTheme
import java.io.File

/** Renders the remote lock and erase screen on a device with synthetic data. */
@RunWith(AndroidJUnit4::class)
class RemoteRecoverySettingsScreenshotTest {

  @get:Rule
  val composeRule = createAndroidComposeRule<ComponentActivity>()

  @Test
  fun damagedSettingsOfferConfirmedRemovalWithoutEnablingPairing() {
    val events = mutableListOf<RemoteRecoverySettingsEvent>()
    composeRule.setContent {
      SignalTheme {
        RemoteRecoverySettingsScreen(
          state = RemoteRecoverySettingsState(isLoading = false, status = RemoteRecoveryStatus.REPAIR_REQUIRED),
          onEvent = { events += it },
        )
      }
    }

    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_SCAN).assertDoesNotExist()
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_ENTER_KEY).assertDoesNotExist()
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_REMOVE).assertIsDisplayed()
    capture("repair.png")
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_REMOVE).performClick()
    composeRule.onNodeWithText("Remove pairing?").assertIsDisplayed()
    composeRule.runOnIdle { check(events.isEmpty()) }
    composeRule.onNodeWithText("Remove").performClick()
    composeRule.runOnIdle { check(events.single() == RemoteRecoverySettingsEvent.RemoveConfirmed) }
  }

  @Test
  fun unavailableEvidenceDoesNotOfferRemovalOrPairing() {
    showRecoveryIssue(RemoteRecoveryStatus.UNAVAILABLE)
    composeRule.onNodeWithText("Pending requests are preserved.", substring = true).assertIsDisplayed()
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_REMOVE).assertDoesNotExist()
    capture("unavailable.png")
  }

  @Test
  fun pendingEraseRequiresConfirmationToCancel() {
    showRecoveryIssue(RemoteRecoveryStatus.PENDING)
    composeRule.onNodeWithText("A remote erase request is pending.", substring = true).assertIsDisplayed()
    capture("pending.png")
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_REMOVE).performClick()
    composeRule.onNodeWithText("cancels pending requests", substring = true).assertIsDisplayed()
    composeRule.onNodeWithText("Cancel").performClick()
    composeRule.onNodeWithText("Remove pairing?").assertDoesNotExist()
  }

  private fun showRecoveryIssue(status: RemoteRecoveryStatus) {
    composeRule.setContent {
      SignalTheme {
        RemoteRecoverySettingsScreen(
          state = RemoteRecoverySettingsState(isLoading = false, status = status),
          onEvent = { error("No action should have been taken") },
        )
      }
    }
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_SCAN).assertDoesNotExist()
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_ENTER_KEY).assertDoesNotExist()
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_ERASE_TOGGLE).assertDoesNotExist()
  }

  @Test
  fun newPairingShowsOutstandingEarlierPairing() {
    composeRule.setContent {
      SignalTheme {
        RemoteRecoverySettingsScreen(
          state = RemoteRecoverySettingsState(
            isLoading = false,
            status = RemoteRecoveryStatus.READY,
            earlierPairing = true,
            passphraseLockReady = true,
            lockAllowed = true,
            phoneFingerprint = "89AB-CDEF-0123-4567-89AB-CDEF",
            computerFingerprint = "0123-4567-89AB-CDEF-0123-4567",
          ),
          onEvent = {},
        )
      }
    }
    composeRule.onNodeWithText("New pairing ready").assertIsDisplayed()
    composeRule.onNodeWithText("The earlier pairing", substring = true).assertIsDisplayed()
    capture("earlier-pairing.png")
  }

  private fun capture(name: String) {
    if (InstrumentationRegistry.getArguments().getString("remoteRecoveryProof") != "true") return
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val activity = composeRule.activity
    val secure = WindowManager.LayoutParams.FLAG_SECURE
    val wasSecure = composeRule.runOnIdle {
      val secureWindow = activity.window.attributes.flags and secure != 0
      if (secureWindow) activity.window.clearFlags(secure)
      secureWindow
    }
    try {
      composeRule.waitForIdle()
      val automation = instrumentation.uiAutomation
      automation.waitForIdle(500, 5_000)
      val bitmap = checkNotNull(automation.takeScreenshot(activity.window))
      try {
        val folder = File(checkNotNull(activity.getExternalFilesDir(null)), "remote-recovery-proof")
        check(folder.mkdirs() || folder.isDirectory)
        File(folder, name).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
      } finally {
        bitmap.recycle()
      }
    } finally {
      if (wasSecure) instrumentation.runOnMainSync { activity.window.addFlags(secure) }
    }
  }

  @Test
  fun phoneWaitingForApprovalShowsItsCodeAndCanBeRemoved() {
    composeRule.setContent {
      SignalTheme {
        RemoteRecoverySettingsScreen(
          state = RemoteRecoverySettingsState(
            isLoading = false,
            status = RemoteRecoveryStatus.NEEDS_APPROVAL,
            lockAllowed = true,
            eraseAllowed = true,
            passphraseLockReady = true,
            phoneFingerprint = "89AB-CDEF-0123-4567-89AB-CDEF",
            computerFingerprint = "0123-4567-89AB-CDEF-0123-4567",
          ),
          onEvent = {},
        )
      }
    }

    composeRule.onNodeWithText("89AB-CDEF-0123-4567-89AB-CDEF").assertIsDisplayed()
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(RemoteRecoverySettingsTestTags.ROW_REMOVE))
    composeRule.onNodeWithTag(RemoteRecoverySettingsTestTags.ROW_REMOVE).assertIsDisplayed()
  }
}
