/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.view.ViewGroup
import android.view.WindowManager
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.ui.platform.ComposeView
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
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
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
 * Verifies the Collieglot setup dialog download link and expected signing certificate fingerprint
 * inside Collie Settings on TrailBlazer Beta (API 35) in Light and Pure Black themes.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35, maxSdkVersion = 35)
class CollieglotSetupDialogScreenshotTest {

  @get:Rule(order = 0)
  val animations = DisableAnimationsRule()

  @get:Rule(order = 1)
  val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)

  @get:Rule(order = 2)
  val compose = createEmptyComposeRule()

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context get() = harness.context

  @Test
  fun offlineTranslationRowAndLiveSetupDialogRenderInLightAndPureBlack() {
    assertTrue("Requires TrailBlazer Beta", CollieFlags.inlineTranslation)
    val policy = CollieglotPolicy.configured()
    assertTrue("Requires configured Collieglot signer pin", policy.isConfigured())

    withUnsecuredScreenAndThemeRestored {
      captureLiveSettingsFlow(
        theme = SettingsValues.Theme.LIGHT,
        pureBlack = false,
        policy = policy,
        settingsShot = "01-collie-settings-light.png",
        dialogShot = "02-live-dialog-light.png",
        verifySystemClipboard = false
      )

      // Exercise the real Android clipboard only on the final live dialog after all screenshots
      // have been captured so Android 15's clipboard overlay never overlaps later captures.
      captureLiveSettingsFlow(
        theme = SettingsValues.Theme.DARK,
        pureBlack = true,
        policy = policy,
        settingsShot = "03-collie-settings-pure-black.png",
        dialogShot = "04-live-dialog-pure-black.png",
        verifySystemClipboard = true
      )
    }
  }

  @Test
  fun notInstalledSetupDialogRendersInLightAndPureBlack() {
    assertTrue("Requires TrailBlazer Beta", CollieFlags.inlineTranslation)
    val policy = CollieglotPolicy.configured()
    assertTrue("Requires configured Collieglot signer pin", policy.isConfigured())

    withUnsecuredScreenAndThemeRestored {
      captureDialogState(
        theme = SettingsValues.Theme.LIGHT,
        pureBlack = false,
        status = CollieglotStatus.NOT_INSTALLED,
        expectedSigner = policy.signer,
        dialogShot = "05-not-installed-dialog-light.png"
      )

      captureDialogState(
        theme = SettingsValues.Theme.DARK,
        pureBlack = true,
        status = CollieglotStatus.NOT_INSTALLED,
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
    policy: CollieglotPolicy,
    settingsShot: String,
    dialogShot: String,
    verifySystemClipboard: Boolean
  ) {
    applyTheme(theme, pureBlack)

    val liveInstallState = CollieglotIdentity(context, policy).installState()
    val expectedStatusText = when (liveInstallState) {
      CollieglotInstallState.NOT_INSTALLED -> context.getString(R.string.InlineTranslation__status_not_installed)
      CollieglotInstallState.UNAPPROVED_VERSION -> context.getString(R.string.InlineTranslation__status_incompatible)
      CollieglotInstallState.VERIFIED -> null
    }
    val expectedFormattedSigner = formatCollieglotSignerFingerprint(policy.signer)

    ActivityScenario.launch<AppSettingsNavigationActivity>(
      AppSettingsNavigationActivity.createIntent(context, AppSettingsRoute.Collie)
    ).use { scenario ->
      compose.waitUntil(15_000) {
        compose.onAllNodesWithTag(CollieSettingsTestTags.SCROLLER)
          .fetchSemanticsNodes(atLeastOneRootRequired = false)
          .isNotEmpty()
      }
      compose.onNodeWithTag(CollieSettingsTestTags.SCROLLER)
        .performScrollToNode(hasTestTag(CollieSettingsTestTags.ROW_OFFLINE_TRANSLATION))
      if (expectedStatusText != null) {
        compose.waitUntil(15_000) {
          compose.onAllNodesWithText(expectedStatusText)
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
            .isNotEmpty()
        }
      }
      compose.onNodeWithTag(CollieSettingsTestTags.ROW_OFFLINE_TRANSLATION).assertIsDisplayed()
      capture(scenario, settingsShot)

      compose.onNodeWithTag(CollieSettingsTestTags.ROW_OFFLINE_TRANSLATION).performClick()
      compose.waitUntil(15_000) {
        compose.onAllNodesWithTag(CollieglotSetupDialogTestTags.STATUS_CARD)
          .fetchSemanticsNodes(atLeastOneRootRequired = false)
          .isNotEmpty()
      }
      compose.onNodeWithTag(CollieglotSetupDialogTestTags.STATUS_CARD).assertIsDisplayed()
      if (liveInstallState != CollieglotInstallState.VERIFIED) {
        compose.onNodeWithTag(CollieglotSetupDialogTestTags.SIGNER_FINGERPRINT).assertIsDisplayed()
        compose.onNodeWithText(expectedFormattedSigner).assertIsDisplayed()
        compose.onNodeWithTag(CollieglotSetupDialogTestTags.RELEASES_LINK).assertIsDisplayed()
      }
      capture(scenario, dialogShot)

      if (verifySystemClipboard && liveInstallState != CollieglotInstallState.VERIFIED) {
        compose.onNodeWithTag(CollieglotSetupDialogTestTags.COPY_FINGERPRINT_BUTTON).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.InlineTranslation__copied)).assertIsDisplayed()
        instrumentation.runOnMainSync {
          val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
          assertEquals(
            canonicalCollieglotSignerFingerprint(policy.signer),
            clipboard.primaryClip?.getItemAt(0)?.text?.toString()
          )
          clipboard.clearPrimaryClip()
        }
        UiDevice.getInstance(instrumentation)
          .findObject(By.res("com.android.systemui:id/dismiss_button"))
          ?.click()
      }

      compose.onNodeWithTag(CollieglotSetupDialogTestTags.CLOSE_BUTTON).performClick()
    }
  }

  private fun captureDialogState(
    theme: SettingsValues.Theme,
    pureBlack: Boolean,
    status: CollieglotStatus,
    expectedSigner: String,
    dialogShot: String
  ) {
    applyTheme(theme, pureBlack)
    val expectedFormattedSigner = formatCollieglotSignerFingerprint(expectedSigner)
    val copiedText = context.getString(R.string.InlineTranslation__copied)
    var copiedHex: String? = null

    ActivityScenario.launch<AppSettingsNavigationActivity>(
      AppSettingsNavigationActivity.createIntent(context, AppSettingsRoute.Collie)
    ).use { scenario ->
      scenario.onActivity { activity ->
        val host = ComposeView(activity)
        activity.addContentView(host, ViewGroup.LayoutParams(1, 1))
        host.setContent {
          SignalTheme(isDarkMode = theme == SettingsValues.Theme.DARK) {
            CollieglotSetupDialog(
              choices = ProviderChoices(status = status),
              onLaunchOnboarding = {},
              onRetry = {},
              onDismiss = {},
              expectedSignerSha256 = expectedSigner,
              onOpenReleases = {},
              onCopyFingerprint = {
                copiedHex = it
                true
              }
            )
          }
        }
      }

      compose.waitUntil(15_000) {
        compose.onAllNodesWithTag(CollieglotSetupDialogTestTags.SIGNER_FINGERPRINT)
          .fetchSemanticsNodes(atLeastOneRootRequired = false)
          .isNotEmpty()
      }
      compose.onNodeWithTag(CollieglotSetupDialogTestTags.STATUS_CARD).assertIsDisplayed()
      compose.onNodeWithTag(CollieglotSetupDialogTestTags.SIGNER_FINGERPRINT).assertIsDisplayed()
      compose.onNodeWithText(expectedFormattedSigner).assertIsDisplayed()
      compose.onNodeWithTag(CollieglotSetupDialogTestTags.RELEASES_LINK).assertIsDisplayed()
      capture(scenario, dialogShot)

      compose.onNodeWithTag(CollieglotSetupDialogTestTags.COPY_FINGERPRINT_BUTTON).performScrollTo().performClick()
      compose.onNodeWithText(copiedText).assertIsDisplayed()
      assertEquals(expectedSigner.lowercase(), copiedHex)
    }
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
        val directory = File(parent, "collieglot-setup-dialog")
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
