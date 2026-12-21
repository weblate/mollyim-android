/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.conversation.shared

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.font.FontStyle
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.ui.CoreUiDependenciesRule
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.settings.TextFiltersSheetTestTags

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ChatTextFiltersRowTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @get:Rule
  val coreUiDependenciesRule = CoreUiDependenciesRule(ApplicationProvider.getApplicationContext())

  private val app: Application
    get() = ApplicationProvider.getApplicationContext()

  @Test
  fun `row renders italicized title, plain scope subtitle, and Off when no rules are configured`() {
    composeTestRule.setContent {
      SignalTheme {
        ChatTextFiltersRowContent(
          stateKey = 1L,
          initialRules = "  \n\n  ",
          onSaveRules = {}
        )
      }
    }

    val title = app.getString(R.string.TextFiltersDialog__title)
    val description = app.getString(R.string.ChatTextFiltersRow__description)
    val off = app.getString(R.string.ChatTextFiltersRow__off)

    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.ROW).assertIsDisplayed()
    composeTestRule.onNodeWithText(title).assertIsDisplayed()
    composeTestRule.onNodeWithText(description).assertIsDisplayed()
    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.STATUS, useUnmergedTree = true)
      .assertIsDisplayed()
      .assertTextEquals(off)

    val texts = composeTestRule
      .onNodeWithTag(ChatTextFiltersRowTestTags.ROW)
      .fetchSemanticsNode()
      .config[SemanticsProperties.Text]

    val titleAnnotated = texts.first { it.text == title }
    val descriptionAnnotated = texts.first { it.text == description }
    val statusAnnotated = texts.first { it.text == off }

    assertTrue(titleAnnotated.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
    assertFalse(descriptionAnnotated.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
    assertFalse(statusAnnotated.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
  }

  @Test
  fun `saving rules in sheet via plain text and chips immediately updates trailing count and invokes callback`() {
    val saved = mutableListOf<String>()
    composeTestRule.setContent {
      SignalTheme {
        ChatTextFiltersRowContent(
          stateKey = 42L,
          initialRules = "",
          inheritedRules = "citrus\napricot",
          onSaveRules = { saved += it }
        )
      }
    }

    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.STATUS, useUnmergedTree = true)
      .assertTextEquals("Off")

    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.ROW).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INHERITED_SECTION).assertIsDisplayed()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.PLAIN_TEXT_TOGGLE).performScrollTo().performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.PLAIN_TEXT_INPUT)
      .performScrollTo()
      .performTextReplacement("spoiler\n  \nmatch result\nspoiler")
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.SAVE_BUTTON).performClick()

    assertEquals(listOf("spoiler\n  \nmatch result\nspoiler"), saved)
    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.STATUS, useUnmergedTree = true)
      .assertTextEquals("2 filters")

    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.ROW).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.CLEAR_ALL_BUTTON).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INPUT).performTextInput("single")
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.ADD_BUTTON).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.SAVE_BUTTON).performClick()

    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.STATUS, useUnmergedTree = true)
      .assertTextEquals("1 filter")

    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.ROW).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.chip("single")).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.SAVE_BUTTON).performClick()

    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.STATUS, useUnmergedTree = true)
      .assertTextEquals("Off")
  }

  @Test
  fun `dismissing sheet leaves active rule count unchanged`() {
    var saveCalls = 0
    composeTestRule.setContent {
      SignalTheme {
        ChatTextFiltersRowContent(
          stateKey = 7L,
          initialRules = "spoiler",
          onSaveRules = { saveCalls++ }
        )
      }
    }

    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.STATUS, useUnmergedTree = true)
      .assertTextEquals("1 filter")

    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.ROW).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INPUT).performTextInput("second")
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.ADD_BUTTON).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.CANCEL_BUTTON).performClick()

    assertEquals(0, saveCalls)
    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.STATUS, useUnmergedTree = true)
      .assertTextEquals("1 filter")
  }

  @Test
  fun `switching stateKey resets displayed rules and closes an open sheet`() {
    var activeKey by mutableStateOf(1L)

    composeTestRule.setContent {
      SignalTheme {
        ChatTextFiltersRowContent(
          stateKey = activeKey,
          initialRules = "",
          onSaveRules = {}
        )
      }
    }

    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.ROW).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INPUT).performTextInput("spoiler")
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.ADD_BUTTON).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.SAVE_BUTTON).performClick()

    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.STATUS, useUnmergedTree = true)
      .assertTextEquals("1 filter")

    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.ROW).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INPUT).assertIsDisplayed()

    composeTestRule.runOnIdle {
      activeKey = 2L
    }

    composeTestRule.onNodeWithTag(ChatTextFiltersRowTestTags.STATUS, useUnmergedTree = true)
      .assertTextEquals("Off")
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INPUT).assertDoesNotExist()
  }
}
