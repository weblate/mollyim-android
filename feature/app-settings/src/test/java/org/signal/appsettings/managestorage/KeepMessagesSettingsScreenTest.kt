/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.managestorage

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.font.FontStyle
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.signal.core.models.storage.KeepMessagesDuration
import org.signal.core.ui.compose.Dialogs

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class KeepMessagesSettingsScreenTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  private val events = mutableListOf<KeepMessagesSettingsEvent>()

  @Test
  fun `clicking the navigation icon emits NavigateBackClicked`() {
    setContent(KeepMessagesSettingsState())

    composeTestRule.onNodeWithContentDescription("Close").performClick()

    assertThat(events).containsExactly(KeepMessagesSettingsEvent.NavigateBackClicked)
  }

  @Test
  fun `picking a duration emits DurationSelected`() {
    setContent(KeepMessagesSettingsState())

    composeTestRule.onNodeWithTag(KeepMessagesSettingsTestTags.ROW_DURATION_PREFIX + KeepMessagesDuration.THIRTY_DAYS.name).performClick()

    assertThat(events).containsExactly(KeepMessagesSettingsEvent.DurationSelected(KeepMessagesDuration.THIRTY_DAYS))
  }

  @Test
  fun `confirming the duration emits only DurationConfirmed`() {
    setContent(KeepMessagesSettingsState(dialog = KeepMessagesSettingsState.Dialog.ConfirmDuration(KeepMessagesDuration.THIRTY_DAYS)))

    composeTestRule.onNodeWithText("older than 30 days", substring = true).assertIsDisplayed()
    composeTestRule.onNodeWithText("Delete").performClick()

    assertThat(events).containsExactly(KeepMessagesSettingsEvent.DurationConfirmed)
  }

  @Test
  fun `cancelling the confirmation emits DialogDismissed`() {
    setContent(KeepMessagesSettingsState(dialog = KeepMessagesSettingsState.Dialog.ConfirmDuration(KeepMessagesDuration.THIRTY_DAYS)))

    composeTestRule.onNodeWithText("Cancel").performClick()

    assertThat(events).containsExactly(KeepMessagesSettingsEvent.DialogDismissed)
  }

  @Test
  fun `custom duration is hidden when allowCustomDuration is false`() {
    setContent(KeepMessagesSettingsState(allowCustomDuration = false))

    composeTestRule.onNodeWithText("Custom duration").assertDoesNotExist()
  }

  @Test
  fun `custom duration rejects zero and submits positive days`() {
    setContent(KeepMessagesSettingsState(allowCustomDuration = true))

    composeTestRule.onNodeWithText("Custom duration").performClick()
    val days = composeTestRule.onNodeWithText("Number of days")
    val apply = composeTestRule.onNodeWithText("OK")

    days.performTextReplacement("0")
    apply.assertIsNotEnabled()

    days.performTextReplacement("14")
    apply.performClick()

    assertThat(events).containsExactly(KeepMessagesSettingsEvent.DurationSelected(KeepMessagesDuration.Custom(14)))
  }

  @Test
  fun `custom duration row title is italicized as a Collie setting`() {
    setContent(KeepMessagesSettingsState(allowCustomDuration = true))

    val customTitle = composeTestRule.onNodeWithText("Custom duration")
      .fetchSemanticsNode().config[SemanticsProperties.Text].single()
    assertThat(customTitle.spanStyles.any { it.start == 0 && it.end == customTitle.length && it.item.fontStyle == FontStyle.Italic }).isTrue()
  }

  @Test
  fun `custom duration dialog focuses the days input on open`() {
    setContent(KeepMessagesSettingsState(allowCustomDuration = true))

    composeTestRule.onNodeWithText("Custom duration").performClick()
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithText("Number of days").assertIsFocused()
  }

  @Test
  fun `custom duration IME Done submits valid days and ignores empty or invalid input`() {
    setContent(KeepMessagesSettingsState(allowCustomDuration = true))

    composeTestRule.onNodeWithText("Custom duration").performClick()
    val days = composeTestRule.onNodeWithText("Number of days")

    days.performImeAction()
    assertThat(events).isEmpty()
    days.assertIsDisplayed()

    days.performTextReplacement("0")
    days.performImeAction()
    assertThat(events).isEmpty()
    days.assertIsDisplayed()

    days.performTextReplacement("abc")
    days.performImeAction()
    assertThat(events).isEmpty()
    days.assertIsDisplayed()

    days.performTextReplacement("45")
    days.performImeAction()

    assertThat(events).containsExactly(KeepMessagesSettingsEvent.DurationSelected(KeepMessagesDuration.Custom(45)))
    days.assertDoesNotExist()
  }

  @Test
  fun `custom duration rejects values above MAX_CUSTOM_DAYS and accepts MAX_CUSTOM_DAYS`() {
    setContent(KeepMessagesSettingsState(allowCustomDuration = true))

    composeTestRule.onNodeWithText("Custom duration").performClick()
    val days = composeTestRule.onNodeWithText("Number of days")
    val apply = composeTestRule.onNodeWithText("OK")

    for (tooLarge in listOf("100000001", "106751992", "2147483647", "9999999999")) {
      days.performTextReplacement(tooLarge)
      apply.assertIsNotEnabled()
      composeTestRule.onNodeWithText("Enter at most 100,000,000 days.").assertIsDisplayed()
      days.performImeAction()
      assertThat(events).isEmpty()
    }

    days.performTextReplacement(KeepMessagesDuration.MAX_CUSTOM_DAYS.toString())
    apply.performClick()

    assertThat(events).containsExactly(
      KeepMessagesSettingsEvent.DurationSelected(KeepMessagesDuration.Custom(KeepMessagesDuration.MAX_CUSTOM_DAYS))
    )
  }

  @Test
  @GraphicsMode(GraphicsMode.Mode.NATIVE)
  fun `confirmation dialog uses error color for the delete action`() {
    val errorColor = Color(0xFFFF0000)
    val primaryColor = Color(0xFF0000FF)

    composeTestRule.setContent {
      MaterialTheme(
        colorScheme = lightColorScheme(
          primary = primaryColor,
          error = errorColor
        )
      ) {
        KeepMessagesSettingsScreen(
          state = KeepMessagesSettingsState(
            dialog = KeepMessagesSettingsState.Dialog.ConfirmDuration(KeepMessagesDuration.THIRTY_DAYS)
          ),
          onEvent = { events += it }
        )
      }
    }

    val confirmPixels = composeTestRule.onNodeWithTag(Dialogs.TEST_TAG_ALERT_DIALOG_CONFIRM_BUTTON)
      .captureToImage()
      .toPixelMap()
    val dismissPixels = composeTestRule.onNodeWithTag(Dialogs.TEST_TAG_ALERT_DIALOG_DISMISS_BUTTON)
      .captureToImage()
      .toPixelMap()

    fun PixelMap.hasPixel(predicate: (Color) -> Boolean): Boolean =
      (0 until width).any { x -> (0 until height).any { y -> predicate(this[x, y]) } }

    val isErrorTinted: (Color) -> Boolean = { it.red > 0.7f && it.green < 0.3f && it.blue < 0.3f }
    val isPrimaryTinted: (Color) -> Boolean = { it.blue > 0.7f && it.red < 0.3f && it.green < 0.3f }

    assertThat(confirmPixels.hasPixel(isErrorTinted)).isTrue()
    assertThat(confirmPixels.hasPixel(isPrimaryTinted)).isFalse()
    assertThat(dismissPixels.hasPixel(isPrimaryTinted)).isTrue()
    assertThat(dismissPixels.hasPixel(isErrorTinted)).isFalse()
  }

  private fun setContent(state: KeepMessagesSettingsState) {
    composeTestRule.setContent {
      KeepMessagesSettingsScreen(
        state = state,
        onEvent = { events += it }
      )
    }
  }
}
