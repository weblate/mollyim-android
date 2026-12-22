/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import android.app.Application
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.appsettings.R

/**
 * Uses the v2 Compose rule, which queues coroutines as a device does. The v1 rule resumes them immediately and hides
 * ordering bugs between the slider's drag interactions and its finish callback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class UsbLockSliderCancelTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `cancelled slider drag discards preview without committing`() {
    val committedMasks = mutableListOf<Int>()
    val context = ApplicationProvider.getApplicationContext<Application>()
    composeTestRule.setContent {
      UsbLockSettingsScreen(
        selectedModes = 0,
        passphraseConfigured = true,
        onModeChanged = { _, _ -> },
        onPresetSelected = { committedMasks.add(it) },
        onBack = {}
      )
    }

    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.PRESET_SLIDER).performTouchInput {
      val y = centerY
      down(Offset(left + 16f, y))
      for (step in 1..16) {
        moveTo(Offset(left + 16f + (width - 32f) * (step / 20f), y))
      }
      cancel()
    }
    composeTestRule.waitForIdle()

    assertThat(committedMasks).isEmpty()
    val titleAfterCancel = composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.PRESET_TITLE)
      .fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("")
    assertThat(titleAfterCancel).isEqualTo(context.getString(R.string.UsbLockSettings__preset_off))
  }
}
