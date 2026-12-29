/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.transcription

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.appsettings.collie.CollieSettingsTestTags
import org.signal.appsettings.routes.AppSettingsRoute
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.ScreenLockController
import org.thoughtcrime.securesms.components.settings.app.AppSettingsNavigationActivity
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.thoughtcrime.securesms.util.DynamicTheme
import org.thoughtcrime.securesms.util.ThemePalettes
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Verifies the SpeechDog offline transcription row and setup dialog inside Collie Settings on
 * TrailBlazer Beta (API 35) and captures Light and Pure Black screenshots for review.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35, maxSdkVersion = 35)
class SpeechDogCollieSettingsScreenshotTest {

  @get:Rule(order = 0)
  val animations = DisableAnimationsRule()

  @get:Rule(order = 1)
  val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)

  @get:Rule(order = 2)
  val compose = createEmptyComposeRule()

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context get() = harness.context

  @Test
  fun offlineTranscriptionRowAndLiveDialogRenderInLightAndPureBlack() {
    assertTrue("Requires TrailBlazer Beta", CollieFlags.voiceTranscription)
    val policy = SpeechDogPolicy.configured()
    assertTrue("Requires configured SpeechDog signer pin", policy.isConfigured())

    withUnsecuredScreenAndThemeRestored {
      captureLiveSettingsFlow(
        theme = SettingsValues.Theme.LIGHT,
        pureBlack = false,
        policy = policy,
        settingsShot = "01-collie-settings-light.png",
        dialogShot = "02-live-dialog-light.png"
      )

      captureLiveSettingsFlow(
        theme = SettingsValues.Theme.DARK,
        pureBlack = true,
        policy = policy,
        settingsShot = "03-collie-settings-pure-black.png",
        dialogShot = "04-live-dialog-pure-black.png"
      )
    }
  }

  @Test
  fun notInstalledSetupDialogShowsWrappedFingerprintAndReleasesLink() {
    assertTrue("Requires TrailBlazer Beta", CollieFlags.voiceTranscription)
    val policy = SpeechDogPolicy.configured()
    assertTrue("Requires configured SpeechDog signer pin", policy.isConfigured())

    withUnsecuredScreenAndThemeRestored {
      captureNotInstalledDialog(
        theme = SettingsValues.Theme.LIGHT,
        pureBlack = false,
        expectedSigner = policy.signer,
        dialogShot = "05-not-installed-dialog-light.png"
      )

      captureNotInstalledDialog(
        theme = SettingsValues.Theme.DARK,
        pureBlack = true,
        expectedSigner = policy.signer,
        dialogShot = "06-not-installed-dialog-pure-black.png"
      )
    }
  }

  private fun withUnsecuredScreenAndThemeRestored(block: () -> Unit) {
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    val previousAutoLock = ScreenLockController.autoLock
    val previousLockAtStart = ScreenLockController.lockScreenAtStart
    val previousTheme = SignalStore.settings.theme
    val previousDynamicColors = SignalStore.settings.isDynamicColorsEnabled
    val previousPureBlack = ThemePalettes.isPureBlackEnabled(context)
    val previousNightMode = AppCompatDelegate.getDefaultNightMode()

    try {
      SignalStore.settings.isScreenSecurityEnabled = false
      ScreenLockController.enableAutoLock(false)
      ScreenLockController.lockScreenAtStart = false
      block()
    } finally {
      instrumentation.runOnMainSync {
        SignalStore.settings.setTheme(previousTheme, previousDynamicColors)
        ThemePalettes.setPureBlack(context, previousPureBlack)
        AppCompatDelegate.setDefaultNightMode(previousNightMode)
        SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
        ScreenLockController.enableAutoLock(previousAutoLock)
        ScreenLockController.lockScreenAtStart = previousLockAtStart
      }
    }
  }

  private fun applyTheme(theme: SettingsValues.Theme, pureBlack: Boolean) {
    instrumentation.runOnMainSync {
      SignalStore.settings.setTheme(theme, false)
      ThemePalettes.setPureBlack(context, pureBlack)
      DynamicTheme.setDefaultDayNightMode(context)
    }
  }

  private fun captureLiveSettingsFlow(
    theme: SettingsValues.Theme,
    pureBlack: Boolean,
    policy: SpeechDogPolicy,
    settingsShot: String,
    dialogShot: String
  ) {
    applyTheme(theme, pureBlack)

    val liveStatus = SpeechDogIdentity(context, policy).status()
    val expectedStatusText = expectedRowLabel(liveStatus)
    val expectedFormattedSigner = formatSpeechDogSignerFingerprint(policy.signer)

    ActivityScenario.launch<AppSettingsNavigationActivity>(
      AppSettingsNavigationActivity.createIntent(context, AppSettingsRoute.Collie)
    ).use { scenario ->
      compose.waitUntil(15_000) {
        compose.onAllNodesWithTag(CollieSettingsTestTags.SCROLLER)
          .fetchSemanticsNodes(atLeastOneRootRequired = false)
          .isNotEmpty()
      }
      compose.onNodeWithTag(CollieSettingsTestTags.SCROLLER)
        .performScrollToNode(hasTestTag(CollieSettingsTestTags.ROW_OFFLINE_TRANSCRIPTION))
      compose.waitUntil(15_000) {
        compose.onAllNodesWithText(expectedStatusText)
          .fetchSemanticsNodes(atLeastOneRootRequired = false)
          .isNotEmpty()
      }
      compose.onNodeWithTag(CollieSettingsTestTags.ROW_OFFLINE_TRANSCRIPTION).assertIsDisplayed()
      capture(scenario, settingsShot)

      compose.onNodeWithTag(CollieSettingsTestTags.ROW_OFFLINE_TRANSCRIPTION).performClick()
      compose.waitUntil(15_000) {
        compose.onAllNodesWithTag(SpeechDogSetupDialogTestTags.STATUS_CARD)
          .fetchSemanticsNodes(atLeastOneRootRequired = false)
          .isNotEmpty()
      }
      compose.onNodeWithTag(SpeechDogSetupDialogTestTags.STATUS_CARD).assertIsDisplayed()
      if (liveStatus is SpeechDogInstallStatus.Verified) {
        compose.onNodeWithTag(SpeechDogSetupDialogTestTags.OPEN_BUTTON).assertIsDisplayed()
      } else {
        compose.onNodeWithTag(SpeechDogSetupDialogTestTags.SIGNER_FINGERPRINT).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(expectedFormattedSigner).assertIsDisplayed()
        compose.onNodeWithTag(SpeechDogSetupDialogTestTags.RELEASES_LINK).performScrollTo().assertIsDisplayed()
      }
      capture(scenario, dialogShot)

      compose.onNodeWithTag(SpeechDogSetupDialogTestTags.CLOSE_BUTTON).performClick()
    }
  }

  private fun captureNotInstalledDialog(
    theme: SettingsValues.Theme,
    pureBlack: Boolean,
    expectedSigner: String,
    dialogShot: String
  ) {
    applyTheme(theme, pureBlack)
    val expectedFormattedSigner = formatSpeechDogSignerFingerprint(expectedSigner)
    val copiedText = context.getString(R.string.CollieVoiceTranscription__copied)
    var copiedHex: String? = null

    ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
      scenario.onActivity { activity ->
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        activity.setContent {
          SignalTheme(isDarkMode = theme == SettingsValues.Theme.DARK) {
            SpeechDogSetupDialog(
              status = SpeechDogInstallStatus.NotInstalled,
              expectedSignerSha256 = expectedSigner,
              onOpenSpeechDog = {},
              onOpenReleases = {},
              onDismiss = {},
              onCopyFingerprint = {
                copiedHex = it
                true
              }
            )
          }
        }
      }

      compose.waitUntil(15_000) {
        compose.onAllNodesWithTag(SpeechDogSetupDialogTestTags.SIGNER_FINGERPRINT)
          .fetchSemanticsNodes(atLeastOneRootRequired = false)
          .isNotEmpty()
      }
      compose.onNodeWithTag(SpeechDogSetupDialogTestTags.STATUS_CARD).assertIsDisplayed()
      compose.onNodeWithTag(SpeechDogSetupDialogTestTags.SIGNER_FINGERPRINT).performScrollTo().assertIsDisplayed()
      compose.onNodeWithText(expectedFormattedSigner).assertIsDisplayed()
      compose.onNodeWithTag(SpeechDogSetupDialogTestTags.RELEASES_LINK).performScrollTo().assertIsDisplayed()
      capture(scenario, dialogShot)

      compose.onNodeWithTag(SpeechDogSetupDialogTestTags.COPY_FINGERPRINT_BUTTON).performScrollTo().performClick()
      compose.onNodeWithText(copiedText).assertIsDisplayed()
      assertEquals(expectedSigner.lowercase(), copiedHex)
    }
  }

  private fun expectedRowLabel(status: SpeechDogInstallStatus): String = when (status) {
    SpeechDogInstallStatus.NotInstalled -> context.getString(R.string.CollieVoiceTranscription__status_not_installed)
    is SpeechDogInstallStatus.UpdateRequired -> context.getString(R.string.CollieVoiceTranscription__status_update_required)
    is SpeechDogInstallStatus.WrongKey -> context.getString(R.string.CollieVoiceTranscription__status_wrong_key)
    is SpeechDogInstallStatus.Verified -> context.getString(R.string.CollieVoiceTranscription__status_ready)
  }

  private fun <T : Activity> capture(scenario: ActivityScenario<T>, name: String) {
    compose.waitForIdle()
    instrumentation.waitForIdleSync()
    compose.waitUntil(5_000) {
      instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() == context.packageName
    }

    val frameCommitted = CountDownLatch(1)
    scenario.onActivity { activity ->
      assertEquals(
        "Screen security is disabled only for evidence capture",
        0,
        activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE
      )
      val view = activity.window.decorView
      assertTrue("Evidence capture requires an attached hardware-rendered window", view.isAttachedToWindow && view.isHardwareAccelerated)
      view.viewTreeObserver.registerFrameCommitCallback { frameCommitted.countDown() }
      view.invalidate()
    }
    assertTrue("Frame must commit before capture", frameCommitted.await(5, TimeUnit.SECONDS))

    val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
    try {
      var visible = 0
      for (y in 0 until screenshot.height step 8) {
        for (x in 0 until screenshot.width step 8) {
          if (screenshot.getPixel(x, y) != Color.BLACK) visible++
        }
      }
      assertTrue("The screenshot must contain actual app content", visible > 100)
      val additionalOutput = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
      for (parent in listOfNotNull(context.getExternalFilesDir(null), additionalOutput).distinct()) {
        val directory = File(parent, "speechdog-settings-row")
        assertTrue(directory.isDirectory || directory.mkdirs())
        File(directory, name).outputStream().use { output ->
          assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
      }
    } finally {
      screenshot.recycle()
    }
  }
}
