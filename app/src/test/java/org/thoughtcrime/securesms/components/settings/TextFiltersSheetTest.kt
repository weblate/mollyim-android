/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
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

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TextFiltersSheetTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @get:Rule
  val coreUiDependenciesRule = CoreUiDependenciesRule(ApplicationProvider.getApplicationContext())

  private val app: Application
    get() = ApplicationProvider.getApplicationContext()

  @Test
  fun `adding rules via Add button and IME Done adds chips and rejects duplicates inline`() {
    var saved = ""
    composeTestRule.setContent {
      SignalTheme {
        TextFiltersSheetContent(
          initialRules = "",
          onSave = { saved = it },
          onDismiss = {}
        )
      }
    }

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.EMPTY_STATE).assertIsDisplayed()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.CLEAR_ALL_BUTTON).assertDoesNotExist()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INHERITED_SECTION).assertDoesNotExist()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.ADD_BUTTON).assertIsNotEnabled()

    val disabledState = composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.ADD_BUTTON)
      .fetchSemanticsNode()
      .config[SemanticsProperties.StateDescription]
    assertEquals(app.getString(R.string.TextFiltersDialog__add_button_disabled_state), disabledState)

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INPUT).performTextInput("  spoiler  ")
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.ADD_BUTTON).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.chip("spoiler")).assertIsDisplayed()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.EMPTY_STATE).assertDoesNotExist()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.CLEAR_ALL_BUTTON).assertIsDisplayed()

    // Duplicate rule shows inline notice instead of adding a second chip.
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INPUT).performTextInput("spoiler")
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.ADD_BUTTON).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.DUPLICATE_NOTICE).assertIsDisplayed()

    // IME Done adds a phrase rule.
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INPUT).performTextReplacement("match result")
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INPUT).performImeAction()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.chip("match result")).assertIsDisplayed()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.DUPLICATE_NOTICE).assertDoesNotExist()

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.SAVE_BUTTON).performClick()
    assertEquals("spoiler\nmatch result", saved)
  }

  @Test
  fun `adding differently cased duplicate triggers duplicate notice and preserves first-seen casing`() {
    var saved = ""
    composeTestRule.setContent {
      SignalTheme {
        TextFiltersSheetContent(
          initialRules = "Spoiler\nspoiler",
          onSave = { saved = it },
          onDismiss = {}
        )
      }
    }

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.chip("Spoiler")).assertIsDisplayed()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.chip("spoiler")).assertDoesNotExist()

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INPUT).performTextInput("spoiler")
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.ADD_BUTTON).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.DUPLICATE_NOTICE).assertIsDisplayed()

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INPUT).performTextReplacement("SPOILER")
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.ADD_BUTTON).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.DUPLICATE_NOTICE).assertIsDisplayed()

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INPUT).performTextReplacement("Match")
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.ADD_BUTTON).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.DUPLICATE_NOTICE).assertDoesNotExist()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.chip("Match")).assertIsDisplayed()

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.SAVE_BUTTON).performClick()
    assertEquals("Spoiler\nMatch", saved)
  }

  @Test
  fun `chips expose TalkBack remove description and 48dp touch targets and remove on click`() {
    var saved = ""
    composeTestRule.setContent {
      SignalTheme {
        TextFiltersSheetContent(
          initialRules = "alpha\nbeta",
          onSave = { saved = it },
          onDismiss = {}
        )
      }
    }

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.chip("alpha"))
      .assertIsDisplayed()
      .assertHeightIsAtLeast(48.dp)
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.ADD_BUTTON).assertHeightIsAtLeast(48.dp)
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.CLEAR_ALL_BUTTON).assertHeightIsAtLeast(48.dp)
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.PLAIN_TEXT_TOGGLE).assertHeightIsAtLeast(48.dp)
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.CANCEL_BUTTON).assertHeightIsAtLeast(48.dp)
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.SAVE_BUTTON).assertHeightIsAtLeast(48.dp)

    val chipDescription = composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.chip("alpha"))
      .fetchSemanticsNode()
      .config[SemanticsProperties.ContentDescription]
    assertEquals(listOf(app.getString(R.string.TextFiltersDialog__remove_rule_cd, "alpha")), chipDescription)

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.chip("alpha")).performClick()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.chip("alpha")).assertDoesNotExist()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.chip("beta")).assertIsDisplayed()

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.SAVE_BUTTON).performClick()
    assertEquals("beta", saved)
  }

  @Test
  fun `plain text toggle starts collapsed, reports state, and syncs edits live with chips`() {
    composeTestRule.setContent {
      SignalTheme {
        TextFiltersSheetContent(
          initialRules = "one",
          onSave = {},
          onDismiss = {}
        )
      }
    }

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.PLAIN_TEXT_INPUT).assertDoesNotExist()
    val collapsedState = composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.PLAIN_TEXT_TOGGLE)
      .fetchSemanticsNode()
      .config[SemanticsProperties.StateDescription]
    assertEquals(app.getString(R.string.TextFiltersDialog__plain_text_collapsed_state), collapsedState)

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.PLAIN_TEXT_TOGGLE).performScrollTo().performClick()
    val expandedState = composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.PLAIN_TEXT_TOGGLE)
      .fetchSemanticsNode()
      .config[SemanticsProperties.StateDescription]
    assertEquals(app.getString(R.string.TextFiltersDialog__plain_text_expanded_state), expandedState)

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.PLAIN_TEXT_INPUT)
      .performScrollTo()
      .performTextReplacement("one\ntwo\nthree")

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.chip("two")).performScrollTo().assertIsDisplayed()
    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.chip("three")).performScrollTo().assertIsDisplayed()
  }

  @Test
  @Config(qualifiers = "w360dp-h640dp-mdpi", fontScale = 1.3f)
  fun `inherited global rules strip is read-only and sheet remains usable at 360dp and 1_3x font scale`() {
    var saved = ""
    composeTestRule.setContent {
      SignalTheme(isDarkMode = true) {
        TextFiltersSheetContent(
          initialRules = "local-filter-with-a-very-long-name-to-check-wrapping",
          inheritedRules = "citrus\napricot",
          onSave = { saved = it },
          onDismiss = {}
        )
      }
    }

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.INHERITED_SECTION)
      .performScrollTo()
      .assertIsDisplayed()
    val inheritedNode = composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.inheritedChip("citrus"))
      .fetchSemanticsNode()
    assertFalse(inheritedNode.config.contains(SemanticsActions.OnClick))
    assertEquals(
      listOf(app.getString(R.string.TextFiltersDialog__inherited_rule_cd, "citrus")),
      inheritedNode.config[SemanticsProperties.ContentDescription]
    )

    composeTestRule.onNodeWithTag(TextFiltersSheetTestTags.SAVE_BUTTON).assertIsDisplayed().performClick()
    assertTrue(saved.contains("local-filter-with-a-very-long-name-to-check-wrapping"))
  }
}
