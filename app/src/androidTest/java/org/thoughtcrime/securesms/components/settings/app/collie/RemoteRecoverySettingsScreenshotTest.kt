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
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.appsettings.collie.RemoteRecoverySettingsScreen
import org.signal.appsettings.collie.RemoteRecoverySettingsState
import org.signal.appsettings.collie.RemoteRecoverySettingsTestTags
import org.signal.appsettings.collie.RemoteRecoveryStatus
import org.signal.core.ui.compose.theme.SignalTheme

/** Renders the remote lock and erase screen on a device with synthetic data. */
@RunWith(AndroidJUnit4::class)
class RemoteRecoverySettingsScreenshotTest {

  @get:Rule
  val composeRule = createComposeRule()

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
