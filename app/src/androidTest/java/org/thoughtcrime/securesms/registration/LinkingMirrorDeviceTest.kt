/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.registration

import android.Manifest
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.signal.core.ui.compose.QrCodeData
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.registration.R
import org.signal.registration.screens.linkaccount.LinkAccountScreen
import org.signal.registration.screens.linkaccount.LinkAccountScreenState
import org.signal.registration.screens.quickrestore.QrState
import org.thoughtcrime.securesms.testing.SignalActivityRule

class LinkingMirrorDeviceTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)
  @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context = instrumentation.targetContext

  @Test
  fun scannerCanBeCancelledAndClosesWhenLinkExpires() {
    instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
    val synthetic = "sgnl://linkdevice?uuid=fixture&pub_key=fixture"
    val state = mutableStateOf(
      LinkAccountScreenState(
        qrCodeState = QrState.Loaded(QrCodeData.forData(synthetic, supportIconOverlay = false)),
        linkingCode = synthetic
      )
    )
    compose.setContent {
      SignalTheme { LinkAccountScreen(state.value, {}) }
    }
    val action = compose.onNodeWithText(context.getString(R.string.LinkAccountScreen__mirror))
    val scanner = compose.onNodeWithText(context.getString(R.string.LinkAccountScreen__mirror_scan))
    action.performScrollTo().assertIsDisplayed()
    capture("mirror-action")
    action.performClick()
    scanner.assertIsDisplayed()
    capture("mirror-scanner")
    compose.onNodeWithText(context.getString(android.R.string.cancel)).performClick()
    scanner.assertDoesNotExist()
    action.performClick()
    scanner.assertIsDisplayed()
    compose.runOnIdle { state.value = LinkAccountScreenState(qrCodeState = QrState.Failed) }
    scanner.assertDoesNotExist()
    action.assertIsNotEnabled()
  }

  private fun capture(name: String) {
    compose.waitForIdle()
    instrumentation.uiAutomation.waitForIdle(500, 5000)
    val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
    context.openFileOutput("$name.png", 0).use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) }
    screenshot.recycle()
  }
}
