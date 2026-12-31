/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.notifications

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NotificationsSettingsScreenSlotsTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `optional host slots replace privacy and reaction rows and bracket reset`() {
    composeTestRule.setContent {
      NotificationsSettingsScreen(
        state = notificationsSettingsPreviewState,
        onEvent = {},
        privacyContent = { item { Text("Custom privacy slot") } },
        reactionRowContent = { Text("Custom reaction slot") },
        beforeResetContent = { item { Text("Before reset slot") } },
        afterResetContent = { item { Text("After reset slot") } }
      )
    }

    composeTestRule.onNodeWithText("Custom privacy slot").assertIsDisplayed()
    composeTestRule.onNodeWithTag(NotificationsSettingsTestTags.ROW_PRIVACY).assertDoesNotExist()
    composeTestRule.onNodeWithText("Custom reaction slot").assertIsDisplayed()
    composeTestRule.onNodeWithTag(NotificationsSettingsTestTags.ROW_REACTIONS).assertDoesNotExist()

    composeTestRule.onNodeWithTag(NotificationsSettingsTestTags.SCROLLER)
      .performScrollToNode(hasText("After reset slot"))

    val beforeBounds = composeTestRule.onNodeWithText("Before reset slot").getUnclippedBoundsInRoot()
    val resetBounds = composeTestRule.onNodeWithTag(NotificationsSettingsTestTags.ROW_RESET).getUnclippedBoundsInRoot()
    val afterBounds = composeTestRule.onNodeWithText("After reset slot").getUnclippedBoundsInRoot()

    assert(beforeBounds.bottom <= resetBounds.top) { "Expected beforeResetContent above reset ($beforeBounds vs $resetBounds)" }
    assert(resetBounds.bottom <= afterBounds.top) { "Expected afterResetContent below reset ($resetBounds vs $afterBounds)" }
  }
}
