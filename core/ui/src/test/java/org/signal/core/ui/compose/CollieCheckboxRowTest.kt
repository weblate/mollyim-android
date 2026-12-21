/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.core.ui.compose

import android.app.Application
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.ui.CoreUiDependenciesRule
import org.signal.core.ui.compose.theme.SignalTheme

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CollieCheckboxRowTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @get:Rule
  val coreUiDependenciesRule = CoreUiDependenciesRule(ApplicationProvider.getApplicationContext())

  @Test
  fun `default trailing checkbox keeps 48dp min height, horizontal gap, and toggles`() {
    var rowBounds: Rect? = null
    var labelBounds: Rect? = null
    var density = 1f

    composeTestRule.setContent {
      density = LocalDensity.current.density
      SignalTheme {
        var checked by remember { mutableStateOf(false) }
        CollieCheckboxRow(
          checked = checked,
          onCheckedChange = { checked = it },
          modifier = Modifier
            .testTag("row")
            .onGloballyPositioned { rowBounds = it.boundsInRoot() }
        ) {
          Text(
            text = "USB power",
            modifier = Modifier.onGloballyPositioned { labelBounds = it.boundsInRoot() }
          )
        }
      }
    }

    val row = composeTestRule.onNodeWithTag("row")
    row.assertIsOff()
    row.fetchSemanticsNode().let { node ->
      assertThat(node.config[SemanticsProperties.Role]).isEqualTo(Role.Checkbox)
    }
    row.performClick()
    row.assertIsOn()

    val r = requireNotNull(rowBounds)
    val l = requireNotNull(labelBounds)
    val heightDp = r.height / density
    // Material 3 Checkbox draws a 20dp box; with 16dp end padding + 16dp spacing, trailing gap >= 50dp from label.right to row.right.
    val trailingSpaceDp = (r.right - l.right) / density
    assertThat(heightDp).isGreaterThanOrEqualTo(48f)
    assertThat(trailingSpaceDp).isGreaterThanOrEqualTo(16f + 18f + 16f - 0.5f)
  }

  @Test
  fun `leading checkbox reserves horizontal spacing before label`() {
    var rowBounds: Rect? = null
    var labelBounds: Rect? = null
    var density = 1f

    composeTestRule.setContent {
      density = LocalDensity.current.density
      SignalTheme {
        var checked by remember { mutableStateOf(true) }
        CollieCheckboxRow(
          checked = checked,
          onCheckedChange = { checked = it },
          trailingCheckbox = false,
          horizontalSpacing = 12.dp,
          contentPadding = PaddingValues(vertical = 8.dp),
          modifier = Modifier
            .testTag("leading-row")
            .onGloballyPositioned { rowBounds = it.boundsInRoot() }
        ) {
          Text(
            text = "Photos and image previews",
            modifier = Modifier.onGloballyPositioned { labelBounds = it.boundsInRoot() }
          )
        }
      }
    }

    val r = requireNotNull(rowBounds)
    val l = requireNotNull(labelBounds)
    val leadingSpaceDp = (l.left - r.left) / density
    val heightDp = r.height / density
    assertThat(heightDp).isGreaterThanOrEqualTo(48f)
    // Leading 18dp+ checkbox box + 12dp horizontalSpacing.
    assertThat(leadingSpaceDp).isGreaterThanOrEqualTo(18f + 12f - 0.5f)
  }

  @Test
  fun `disabled row does not invoke callback`() {
    var called = false
    composeTestRule.setContent {
      SignalTheme {
        CollieCheckboxRow(
          checked = false,
          enabled = false,
          onCheckedChange = { called = true },
          modifier = Modifier.testTag("disabled-row")
        ) {
          Text("Disabled")
        }
      }
    }

    composeTestRule.onNodeWithTag("disabled-row").performClick()
    composeTestRule.onNodeWithTag("disabled-row").assertIsOff()
    assertThat(!called).isTrue()
    composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Disabled)).assertExists()
  }
}
