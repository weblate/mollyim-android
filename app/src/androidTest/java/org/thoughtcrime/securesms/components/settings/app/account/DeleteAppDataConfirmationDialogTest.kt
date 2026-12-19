/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.components.settings.app.account

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.ui.compose.Dialogs
import org.signal.core.ui.compose.theme.SignalTheme

@RunWith(AndroidJUnit4::class)
class DeleteAppDataConfirmationDialogTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  @Test
  fun deleteOnlyConfirms() = checkAction(Dialogs.TEST_TAG_ALERT_DIALOG_CONFIRM_BUTTON, "confirm")

  @Test
  fun cancelOnlyDismisses() = checkAction(Dialogs.TEST_TAG_ALERT_DIALOG_DISMISS_BUTTON, "dismiss")

  private fun checkAction(tag: String, expected: String) {
    val events = mutableListOf<String>()
    compose.setContent {
      SignalTheme {
        DeleteAppDataConfirmationDialog(onConfirm = { events.add("confirm") }, onDismiss = { events.add("dismiss") })
      }
    }

    compose.onNodeWithTag(tag).performClick()
    compose.runOnIdle { assertEquals(listOf(expected), events) }
  }
}
