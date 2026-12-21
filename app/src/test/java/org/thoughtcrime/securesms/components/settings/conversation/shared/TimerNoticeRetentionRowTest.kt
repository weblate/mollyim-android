/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.conversation.shared

import android.app.Application
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.font.FontStyle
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
import org.signal.core.ui.CoreUiDependenciesRule
import org.signal.core.ui.compose.theme.SignalTheme

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TimerNoticeRetentionRowTest {

  @get:Rule
  val coreUiDependenciesRule = CoreUiDependenciesRule(ApplicationProvider.getApplicationContext())

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `default resolves effective device value in subtitle and emits explicit overrides`() {
    val changes = mutableListOf<Boolean?>()
    composeTestRule.setContent {
      SignalTheme {
        TimerNoticeRetentionRowContent(
          selectedOverride = null,
          deviceDefaultExpires = false,
          onOverrideSelected = changes::add
        )
      }
    }

    composeTestRule.onNodeWithTag(TimerNoticeRetentionTestTags.DEFAULT).assertIsSelected()
    composeTestRule.onNodeWithText("Use device default · Keep notices").assertIsDisplayed()

    val titleText = composeTestRule.onNodeWithText("Timer-change notices").fetchSemanticsNode().config[SemanticsProperties.Text].single()
    assertThat(titleText.spanStyles.first().item.fontStyle).isEqualTo(FontStyle.Italic)

    val subtitleText = composeTestRule.onNodeWithText("Use device default · Keep notices").fetchSemanticsNode().config[SemanticsProperties.Text].single()
    assertThat(subtitleText.spanStyles).isEmpty()

    composeTestRule.onNodeWithTag(TimerNoticeRetentionTestTags.KEEP).performClick()
    composeTestRule.onNodeWithTag(TimerNoticeRetentionTestTags.EXPIRE).performClick()

    assertThat(changes).containsExactly(false, true)
  }

  @Test
  fun `switching back to default emits null override and reflects expiring device default`() {
    val changes = mutableListOf<Boolean?>()
    composeTestRule.setContent {
      SignalTheme {
        TimerNoticeRetentionRowContent(
          selectedOverride = true,
          deviceDefaultExpires = true,
          onOverrideSelected = changes::add
        )
      }
    }

    composeTestRule.onNodeWithTag(TimerNoticeRetentionTestTags.EXPIRE).assertIsSelected()
    composeTestRule.onNodeWithText("Auto-delete notices").assertIsDisplayed()

    composeTestRule.onNodeWithTag(TimerNoticeRetentionTestTags.DEFAULT).performClick()
    assertThat(changes).containsExactly(null)
  }
}
