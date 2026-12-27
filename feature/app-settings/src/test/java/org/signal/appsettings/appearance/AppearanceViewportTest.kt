/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.appearance

import android.app.Application
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import assertk.assertThat
import assertk.assertions.isEqualTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppearanceViewportTest {

  @get:Rule
  val compose = createComposeRule()

  @Test
  fun `restoring before system bars arrive keeps the bottom row in place`() {
    val restoration = StateRestorationTester(compose)
    var restoring = false
    restoration.setContent {
      var pendingInsets by remember { mutableStateOf(restoring) }
      AppearanceSettingsScreen(
        state = AppearanceSettingsState(userThemingEnabled = true, availablePalettes = listOf("collie", "system", "blue_tonal_spot")),
        onEvent = {},
        modifier = Modifier
          .height(if (pendingInsets) 348.dp else 300.dp)
          .onGloballyPositioned { pendingInsets = false }
      )
    }
    val lastRow = compose.onNodeWithTag(AppearanceSettingsTestTags.ROW_NAVIGATION_BAR_SIZE)
    compose.onNodeWithTag(AppearanceSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(AppearanceSettingsTestTags.ROW_NAVIGATION_BAR_SIZE))
    val before = lastRow.assertIsDisplayed().fetchSemanticsNode().boundsInRoot

    restoring = true
    restoration.emulateSavedInstanceStateRestore()

    assertThat(lastRow.assertIsDisplayed().fetchSemanticsNode().boundsInRoot).isEqualTo(before)
  }

  @Test
  fun `restoring in a genuinely taller window lets the list grow`() {
    val restoration = StateRestorationTester(compose)
    var height = 300.dp
    restoration.setContent {
      AppearanceSettingsScreen(state = AppearanceSettingsState(), onEvent = {}, modifier = Modifier.height(height))
    }
    val list = compose.onNodeWithTag(AppearanceSettingsTestTags.SCROLLER)
    val before = list.fetchSemanticsNode().size.height

    height = 348.dp
    restoration.emulateSavedInstanceStateRestore()

    assertThat(list.fetchSemanticsNode().size.height).isEqualTo(before + with(compose.density) { 48.dp.roundToPx() })
  }
}
