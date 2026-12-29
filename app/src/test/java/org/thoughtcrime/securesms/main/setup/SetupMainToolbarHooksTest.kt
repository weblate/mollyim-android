/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.main.setup

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasNoClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.flags.CollieFlags

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SetupMainToolbarHooksTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  private lateinit var context: Context

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    mockkObject(CollieFlags)
    every { CollieFlags.setupChecklist } returns true
  }

  @After
  fun tearDown() {
    unmockkObject(CollieFlags)
  }

  @Test
  fun `shouldSuppressBackupHeadsUpDot returns true only on Chats with BackupsFailing and no unread payments`() {
    assertTrue(SetupMainToolbarHooks.shouldSuppressBackupHeadsUpDot(isChats = true, statusLine = StatusLine.BackupsFailing, hasUnreadPayments = false))

    assertFalse(SetupMainToolbarHooks.shouldSuppressBackupHeadsUpDot(isChats = false, statusLine = StatusLine.BackupsFailing, hasUnreadPayments = false))
    assertFalse(SetupMainToolbarHooks.shouldSuppressBackupHeadsUpDot(isChats = true, statusLine = StatusLine.BackupsFailing, hasUnreadPayments = true))
    assertFalse(SetupMainToolbarHooks.shouldSuppressBackupHeadsUpDot(isChats = true, statusLine = StatusLine.None, hasUnreadPayments = false))
    assertFalse(SetupMainToolbarHooks.shouldSuppressBackupHeadsUpDot(isChats = true, statusLine = StatusLine.Updated, hasUnreadPayments = false))
    assertFalse(SetupMainToolbarHooks.shouldSuppressBackupHeadsUpDot(isChats = true, statusLine = StatusLine.Setup(1), hasUnreadPayments = false))
    assertFalse(SetupMainToolbarHooks.shouldSuppressBackupHeadsUpDot(isChats = true, statusLine = StatusLine.Issue(Problem.PUSH_FAILING), hasUnreadPayments = false))
  }

  @Test
  fun `ChatDropdownItems shows Finish setup and Whats new when setup items remain and invokes callbacks`() {
    var finishSetupClicks = 0
    var whatsNewClicks = 0

    composeTestRule.setContent {
      SignalTheme(isDarkMode = false, incognitoKeyboardEnabled = false) {
        Column {
          SetupMainToolbarHooks.ChatDropdownItems(
            hasSetupItems = true,
            hasSkippedSetupItems = false,
            onFinishSetupClick = { finishSetupClicks++ },
            onWhatsNewClick = { whatsNewClicks++ }
          )
        }
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.CollieMenu__finish_setup)).assertIsDisplayed().performClick()
    composeTestRule.onNodeWithText(context.getString(R.string.CollieMenu__whats_new)).assertIsDisplayed().performClick()

    assertEquals(1, finishSetupClicks)
    assertEquals(1, whatsNewClicks)
  }

  @Test
  fun `ChatDropdownItems shows Setup instead of Finish setup when only skipped items remain`() {
    var finishSetupClicks = 0

    composeTestRule.setContent {
      SignalTheme(isDarkMode = false, incognitoKeyboardEnabled = false) {
        Column {
          SetupMainToolbarHooks.ChatDropdownItems(
            hasSetupItems = false,
            hasSkippedSetupItems = true,
            onFinishSetupClick = { finishSetupClicks++ },
            onWhatsNewClick = {}
          )
        }
      }
    }

    assertTrue(composeTestRule.onAllNodesWithText(context.getString(R.string.CollieMenu__finish_setup)).fetchSemanticsNodes().isEmpty())
    composeTestRule.onNodeWithText(context.getString(R.string.CollieMenu__setup)).assertIsDisplayed().performClick()
    composeTestRule.onNodeWithText(context.getString(R.string.CollieMenu__whats_new)).assertIsDisplayed()

    assertEquals(1, finishSetupClicks)
  }

  @Test
  fun `ChatDropdownItems prefers Finish setup over Setup when both remaining and skipped items exist`() {
    var finishSetupClicks = 0

    composeTestRule.setContent {
      SignalTheme(isDarkMode = false, incognitoKeyboardEnabled = false) {
        Column {
          SetupMainToolbarHooks.ChatDropdownItems(
            hasSetupItems = true,
            hasSkippedSetupItems = true,
            onFinishSetupClick = { finishSetupClicks++ },
            onWhatsNewClick = {}
          )
        }
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.CollieMenu__finish_setup)).assertIsDisplayed().performClick()
    assertTrue(composeTestRule.onAllNodesWithText(context.getString(R.string.CollieMenu__setup)).fetchSemanticsNodes().isEmpty())
    composeTestRule.onNodeWithText(context.getString(R.string.CollieMenu__whats_new)).assertIsDisplayed()

    assertEquals(1, finishSetupClicks)
  }

  @Test
  fun `ChatDropdownItems hides setup item when none remain or are skipped while keeping Whats new`() {
    composeTestRule.setContent {
      SignalTheme(isDarkMode = false, incognitoKeyboardEnabled = false) {
        Column {
          SetupMainToolbarHooks.ChatDropdownItems(
            hasSetupItems = false,
            hasSkippedSetupItems = false,
            onFinishSetupClick = {},
            onWhatsNewClick = {}
          )
        }
      }
    }

    assertTrue(composeTestRule.onAllNodesWithText(context.getString(R.string.CollieMenu__finish_setup)).fetchSemanticsNodes().isEmpty())
    assertTrue(composeTestRule.onAllNodesWithText(context.getString(R.string.CollieMenu__setup)).fetchSemanticsNodes().isEmpty())
    composeTestRule.onNodeWithText(context.getString(R.string.CollieMenu__whats_new)).assertIsDisplayed()
  }

  @Test
  fun `ChatDropdownItems renders nothing when setupChecklist flag is disabled`() {
    every { CollieFlags.setupChecklist } returns false

    composeTestRule.setContent {
      SignalTheme(isDarkMode = false, incognitoKeyboardEnabled = false) {
        Column {
          SetupMainToolbarHooks.ChatDropdownItems(
            hasSetupItems = true,
            hasSkippedSetupItems = true,
            onFinishSetupClick = {},
            onWhatsNewClick = {}
          )
        }
      }
    }

    assertTrue(composeTestRule.onAllNodesWithText(context.getString(R.string.CollieMenu__finish_setup)).fetchSemanticsNodes().isEmpty())
    assertTrue(composeTestRule.onAllNodesWithText(context.getString(R.string.CollieMenu__setup)).fetchSemanticsNodes().isEmpty())
    assertTrue(composeTestRule.onAllNodesWithText(context.getString(R.string.CollieMenu__whats_new)).fetchSemanticsNodes().isEmpty())
  }

  @Test
  fun `Title shows status line on Chats and invokes onStatusLineClick`() {
    var clicks = 0

    composeTestRule.setContent {
      SignalTheme(isDarkMode = false, incognitoKeyboardEnabled = false) {
        SetupMainToolbarHooks.Title(
          isChats = true,
          statusLine = StatusLine.BackupsFailing,
          onStatusLineClick = { clicks++ }
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.app_name)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.CollieStatus__backups_failing_long)).assertIsDisplayed().performClick()

    assertEquals(1, clicks)
  }

  @Test
  fun `Title hides status line outside Chats`() {
    var clicks = 0

    composeTestRule.setContent {
      SignalTheme(isDarkMode = false, incognitoKeyboardEnabled = false) {
        SetupMainToolbarHooks.Title(
          isChats = false,
          statusLine = StatusLine.BackupsFailing,
          onStatusLineClick = { clicks++ }
        )
      }
    }

    composeTestRule.onNodeWithText(context.getString(R.string.app_name)).assertIsDisplayed().assert(hasNoClickAction())
    assertTrue(composeTestRule.onAllNodesWithText(context.getString(R.string.CollieStatus__backups_failing_long)).fetchSemanticsNodes().isEmpty())
    assertTrue(composeTestRule.onAllNodesWithText(context.getString(R.string.CollieStatus__backups_failing_short)).fetchSemanticsNodes().isEmpty())
    assertEquals(0, clicks)
  }
}
