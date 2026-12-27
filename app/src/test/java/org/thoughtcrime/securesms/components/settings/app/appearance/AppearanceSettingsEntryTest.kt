/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.appearance

import android.app.Activity
import android.app.Application
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewmodel.compose.viewModel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.appsettings.appearance.AppearanceSettingsEvent
import org.signal.appsettings.appearance.AppearanceSettingsState
import org.signal.appsettings.appearance.AppearanceSettingsTestTags

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppearanceSettingsEntryTest {

  @get:Rule
  val compose = createComposeRule()

  @Test
  fun `the checkmark and System note change only in the recreated host`() {
    val state = MutableStateFlow(AppearanceSettingsState(userThemingEnabled = true, availablePalettes = listOf("collie", "system")))
    val retained = mockk<AppearanceSettingsViewModel>(relaxUnitFun = true)
    every { retained.state } returns state
    every { retained.actions } returns emptyFlow()
    every { retained.onEvent(AppearanceSettingsEvent.PaletteSelected("system")) } answers {
      state.value = state.value.copy(palette = "system", dynamicColors = true)
    }
    var currentActivity by mutableStateOf(Activity())
    compose.setContent {
      CompositionLocalProvider(LocalActivity provides currentActivity) {
        viewModel { retained }
        AppearanceSettingsEntry {}
      }
    }
    val note = compose.onNodeWithTag(AppearanceSettingsTestTags.PALETTE_SYSTEM_NOTE)
    val collie = compose.onNodeWithTag(AppearanceSettingsTestTags.paletteOption("collie"))
    collie.assertIsSelected()

    val system = compose.onNodeWithTag(AppearanceSettingsTestTags.paletteOption("system"))
    system.performClick()
    collie.assertIsSelected()
    note.assertDoesNotExist()

    compose.runOnIdle { currentActivity = Activity() }
    system.assertIsSelected()
    note.assertExists()
  }
}
