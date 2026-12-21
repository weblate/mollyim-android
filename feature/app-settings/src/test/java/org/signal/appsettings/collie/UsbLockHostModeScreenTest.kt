/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.isEqualTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.appsettings.R

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class UsbLockHostModeScreenTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `host non-audio option is opt-in, explains limitations, and toggles independently`() {
    val context = ApplicationProvider.getApplicationContext<Application>()
    var selectedModes by mutableIntStateOf(0)
    composeTestRule.setContent {
      UsbLockSettingsScreen(
        selectedModes = selectedModes,
        passphraseConfigured = true,
        onModeChanged = { mode, selected ->
          selectedModes = if (selected) selectedModes or mode.mask else selectedModes and mode.mask.inv()
        },
        onBack = {}
      )
    }

    val tag = UsbLockSettingsTestTags.option(UsbLockMode.HOST_NON_AUDIO)
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(tag))

    composeTestRule.onNodeWithTag(tag).assertIsDisplayed().assertIsOff()
    composeTestRule.onNodeWithText(context.getString(R.string.UsbLockSettings__host_non_audio)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.UsbLockSettings__host_non_audio_description)).assertIsDisplayed()

    composeTestRule.onNodeWithTag(tag).performClick().assertIsOn()
    assertThat(selectedModes).isEqualTo(UsbLockMode.HOST_NON_AUDIO.mask)

    composeTestRule.onNodeWithTag(tag).performClick().assertIsOff()
    assertThat(selectedModes).isEqualTo(0)

    val audioTag = UsbLockSettingsTestTags.option(UsbLockMode.HOST_AUDIO)
    composeTestRule.onNodeWithTag(UsbLockSettingsTestTags.SCROLLER)
      .performScrollToNode(hasTestTag(audioTag))
    composeTestRule.onNodeWithTag(audioTag).assertIsDisplayed().assertIsOff()
    composeTestRule.onNodeWithText(context.getString(R.string.UsbLockSettings__host_audio)).assertIsDisplayed()
    composeTestRule.onNodeWithText(context.getString(R.string.UsbLockSettings__host_audio_description)).assertIsDisplayed()

    composeTestRule.onNodeWithTag(audioTag).performClick().assertIsOn()
    assertThat(selectedModes).isEqualTo(UsbLockMode.HOST_AUDIO.mask)
    composeTestRule.onNodeWithTag(audioTag).performClick().assertIsOff()
    assertThat(selectedModes).isEqualTo(0)
  }
}
