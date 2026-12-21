/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import android.app.Application
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.ui.CoreUiDependenciesRule
import org.signal.core.ui.compose.theme.SignalTheme

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CollieSegmentedSettingRowTest {

  @get:Rule
  val coreUiDependenciesRule = CoreUiDependenciesRule(ApplicationProvider.getApplicationContext())

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `selects options inline without opening a dialog and ignores re-selecting current value`() {
    val selected = mutableListOf<String>()
    composeTestRule.setContent {
      SignalTheme {
        CollieSegmentedSettingRow(
          title = "Incoming calls",
          options = listOf(
            CollieSegmentedOption("inherit", "Default", contentDescription = "Use device default · Allow incoming calls", testTag = "opt-inherit"),
            CollieSegmentedOption("allow", "Allow", contentDescription = "Allow incoming calls", testTag = "opt-allow"),
            CollieSegmentedOption("block", "Block", contentDescription = "Block incoming calls", testTag = "opt-block")
          ),
          selectedValue = "inherit",
          onSelected = selected::add
        )
      }
    }

    composeTestRule.onNodeWithTag("opt-inherit").assertIsSelected()
    composeTestRule.onNodeWithTag("opt-inherit").performClick()
    assertThat(selected).isEmpty()

    composeTestRule.onNodeWithTag("opt-allow").performClick()
    assertThat(selected).containsExactly("allow")
  }

  @Test
  fun `exposes radio role, contentDescription, and 48dp minimum touch targets`() {
    composeTestRule.setContent {
      SignalTheme {
        CollieSegmentedSettingRow(
          title = "Incoming calls".asCollieSettingTitle(),
          subtitle = AnnotatedString("Use device default · Allow incoming calls"),
          options = listOf(
            CollieSegmentedOption("inherit", "Default", contentDescription = "Use device default · Allow incoming calls", testTag = "opt-inherit"),
            CollieSegmentedOption("allow", "Allow", contentDescription = "Allow incoming calls", testTag = "opt-allow"),
            CollieSegmentedOption("block", "Block", contentDescription = "Block incoming calls", testTag = "opt-block")
          ),
          selectedValue = "inherit",
          onSelected = {}
        )
      }
    }

    listOf(
      "opt-inherit" to "Use device default · Allow incoming calls",
      "opt-allow" to "Allow incoming calls",
      "opt-block" to "Block incoming calls"
    ).forEach { (tag, description) ->
      composeTestRule.onNodeWithTag(tag)
        .assertIsDisplayed()
        .assertHeightIsAtLeast(48.dp)
        .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(description)))
    }

    val titleNode = composeTestRule.onNodeWithText("Incoming calls").fetchSemanticsNode()
    val titleText = titleNode.config[SemanticsProperties.Text].single()
    assertThat(titleText.spanStyles.first().item.fontStyle).isEqualTo(FontStyle.Italic)

    val subtitleNode = composeTestRule.onNodeWithText("Use device default · Allow incoming calls").fetchSemanticsNode()
    val subtitleText = subtitleNode.config[SemanticsProperties.Text].single()
    assertThat(subtitleText.spanStyles).isEmpty()

    val layoutResults = mutableListOf<TextLayoutResult>()
    composeTestRule.onNodeWithText("Default").fetchSemanticsNode().config.getOrNull(
      SemanticsActions.GetTextLayoutResult
    )?.action?.invoke(layoutResults)
    if (layoutResults.isNotEmpty()) {
      assertThat(layoutResults.first().layoutInput.style.fontStyle).isEqualTo(FontStyle.Normal)
    }
  }

  @Test
  fun `disabled row marks container and every option disabled and blocks selection`() {
    val selected = mutableListOf<String>()
    composeTestRule.setContent {
      SignalTheme {
        CollieSegmentedSettingRow(
          title = "Incoming calls",
          options = listOf(
            CollieSegmentedOption("allow", "Allow", testTag = "opt-allow"),
            CollieSegmentedOption("block", "Block", testTag = "opt-block")
          ),
          selectedValue = "allow",
          enabled = false,
          onSelected = selected::add,
          modifier = Modifier.testTag("row")
        )
      }
    }

    composeTestRule.onNodeWithTag("row").assertIsNotEnabled()
    composeTestRule.onNodeWithTag("opt-allow").assertIsNotEnabled()
    composeTestRule.onNodeWithTag("opt-block").assertIsNotEnabled()
    composeTestRule.onNodeWithTag("opt-block").performClick()
    assertThat(selected).isEmpty()
  }
}
