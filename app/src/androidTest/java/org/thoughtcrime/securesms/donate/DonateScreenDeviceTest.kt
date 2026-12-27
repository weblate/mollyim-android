/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.donate

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.ui.compose.theme.SignalTheme
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class DonateScreenDeviceTest {
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val opened = mutableListOf<String>()
  private var donated = 0
  private var browserAvailable = true

  private fun show() = compose.setContent {
    SignalTheme {
      DonateScreen(
        progress = DonateProgress(111, LocalDate.of(2026, 11, 4)),
        onOpenLink = {
          opened += it
          browserAvailable
        },
        onDonated = { donated++ },
        onClose = {}
      )
    }
  }

  private fun press(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()

  private fun leaveAndReturn() {
    compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
    compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
  }

  @Test
  fun buttonsOpenTheChosenAmountAndFrequency() {
    browserAvailable = false
    show()

    press(DonateScreenTestTags.PRIMARY)
    press(DonateScreenTestTags.amount(10))
    press(DonateScreenTestTags.ALTERNATE)
    compose.onNodeWithText("Once").performScrollTo().performClick()
    press(DonateScreenTestTags.PRIMARY)
    press(DonateScreenTestTags.ALTERNATE)

    compose.runOnIdle {
      assertEquals(
        listOf(
          "https://github.com/sponsors/0cwa?frequency=recurring&amount=5",
          "https://liberapay.com/Collie/donate?currency=USD&period=monthly&amount=10.00",
          "https://github.com/sponsors/0cwa?frequency=one-time&amount=10",
          "https://collie.im/#donate-title"
        ),
        opened
      )
    }
  }

  @Test
  fun returningFromTheBrowserTakesTheDonorsWord() {
    show()
    press(DonateScreenTestTags.PRIMARY)
    leaveAndReturn()

    compose.onNodeWithText("I donated").performScrollTo().performClick()
    compose.onNodeWithText("Thank you!").assertExists()
    compose.runOnIdle { assertEquals(1, donated) }
  }

  @Test
  fun nothingIsAskedWhenNoBrowserOpened() {
    browserAvailable = false
    show()
    press(DonateScreenTestTags.PRIMARY)
    leaveAndReturn()

    compose.onNodeWithText("Did you donate?").assertDoesNotExist()
    compose.onNodeWithTag(DonateScreenTestTags.PRIMARY).assertExists()
  }
}
