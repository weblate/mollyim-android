/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.notifications

import android.Manifest
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.appsettings.R as AppSettingsR
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.settings.app.AppSettingsActivity
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.preferences.widgets.NotificationPrivacyPreference
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35, maxSdkVersion = 35)
class NotificationsSettingsDeviceTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)

  @get:Rule
  val animations = DisableAnimationsRule()

  @get:Rule
  val compose = createEmptyComposeRule()

  private val context get() = harness.context
  private var previousScreenSecurity = true
  private var previousNotificationsEnabled = true
  private var previousPrivacy = NotificationPrivacyPreference("none")

  @Before
  fun setUp() {
    InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
      context.packageName,
      Manifest.permission.POST_NOTIFICATIONS
    )
    previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    previousNotificationsEnabled = SignalStore.settings.isMessageNotificationsEnabled
    previousPrivacy = SignalStore.settings.messageNotificationsPrivacy

    SignalStore.settings.isScreenSecurityEnabled = false
    SignalStore.settings.isMessageNotificationsEnabled = true
    if (CollieFlags.notificationMessageOnly) {
      SignalStore.settings.messageNotificationsPrivacy = NotificationPrivacyPreference("message")
    }
    NotificationChannels.getInstance()
  }

  @After
  fun tearDown() {
    SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
    SignalStore.settings.isMessageNotificationsEnabled = previousNotificationsEnabled
    SignalStore.settings.messageNotificationsPrivacy = previousPrivacy
  }

  @Test
  fun rendersTopSectionsResetOrderAndPushNotifications() {
    ActivityScenario.launch<AppSettingsActivity>(AppSettingsActivity.notifications(context)).use { scenario ->
      val enableLabel = context.getString(AppSettingsR.string.preferences__enable_notifications)
      val showLabel = context.getString(AppSettingsR.string.preferences_notifications__show)
      val notifyWhenLabel = context.getString(R.string.NotificationsSettingsFragment__notify_when)
      val lockedLabel = context.getString(R.string.NotificationsSettingsFragment__new_activity_while_locked)
      val resetLabel = context.getString(AppSettingsR.string.NotificationsSettingsFragment__reset)
      val pushHeader = context.getString(R.string.NotificationsSettingsFragment__push_notifications)
      val deliveryLabel = context.getString(R.string.NotificationsSettingsFragment__delivery_service)
      val configureUpLabel = context.getString(R.string.NotificationsSettingsFragment__configure_unifiedpush)

      compose.waitUntil(15_000) {
        compose.onAllNodesWithText(enableLabel).fetchSemanticsNodes().isNotEmpty()
      }
      compose.onNodeWithText(showLabel).assertIsDisplayed()
      if (CollieFlags.notificationMessageOnly) {
        compose.onNodeWithText(context.getString(R.string.CollieNotificationPrivacy__redact_mentions_title)).assertIsDisplayed()
      }
      if (CollieFlags.reactionNotificationRules) {
        compose.onNodeWithText(context.getString(R.string.CollieReactionNotifications__title)).assertIsDisplayed()
      }

      withScreenSecurityCleared(scenario) {
        captureScreenshot("01_notifications_top.png")

        compose.onNode(hasScrollAction()).performScrollToNode(hasText(configureUpLabel))
        compose.onNodeWithText(notifyWhenLabel).assertIsDisplayed()
        compose.onNodeWithText(lockedLabel).assertIsDisplayed()
        compose.onNodeWithText(resetLabel).assertIsDisplayed()
        compose.onNodeWithText(pushHeader).assertIsDisplayed()
        compose.onNodeWithText(deliveryLabel).assertIsDisplayed()
        compose.onNodeWithText(configureUpLabel).assertIsDisplayed()

        val lockedBounds = compose.onNodeWithText(lockedLabel).getUnclippedBoundsInRoot()
        val resetBounds = compose.onNodeWithText(resetLabel).getUnclippedBoundsInRoot()
        val pushBounds = compose.onNodeWithText(pushHeader).getUnclippedBoundsInRoot()
        assertTrue(
          "Expected Notify-while-locked above Reset ($lockedBounds vs $resetBounds)",
          lockedBounds.bottom <= resetBounds.top
        )
        assertTrue(
          "Expected Reset above Push notifications ($resetBounds vs $pushBounds)",
          resetBounds.bottom <= pushBounds.top
        )

        captureScreenshot("02_notifications_bottom.png")
      }
    }
  }

  @Test
  fun pushNotificationsIntentScrollsToHighlightCard() {
    ActivityScenario.launch<AppSettingsActivity>(AppSettingsActivity.pushNotifications(context)).use { scenario ->
      val deliveryTitle = context.getString(R.string.CollieSetup__delivery_title)
      val deliveryService = context.getString(R.string.NotificationsSettingsFragment__delivery_service)
      val configureUpLabel = context.getString(R.string.NotificationsSettingsFragment__configure_unifiedpush)

      compose.waitUntil(15_000) {
        compose.onAllNodesWithText(deliveryTitle).fetchSemanticsNodes().isNotEmpty()
      }
      compose.onNodeWithText(deliveryTitle).assertIsDisplayed()
      compose.onNodeWithText(deliveryService).assertIsDisplayed()
      compose.onNodeWithText(configureUpLabel).assertIsDisplayed()

      val toolbarTitle = compose.onNodeWithText(context.getString(R.string.preferences__notifications)).getUnclippedBoundsInRoot()
      val cardTitleBounds = compose.onNodeWithText(deliveryTitle).getUnclippedBoundsInRoot()
      val clearance = cardTitleBounds.top - toolbarTitle.bottom
      assertTrue("Expected top clearance >= 24.dp, got $clearance", clearance >= 24.dp)

      withScreenSecurityCleared(scenario) {
        captureScreenshot("03_notifications_push_focus.png")
      }
    }
  }

  private fun withScreenSecurityCleared(scenario: ActivityScenario<AppSettingsActivity>, block: () -> Unit) {
    val hadSecure = AtomicBoolean(false)
    scenario.onActivity { activity ->
      hadSecure.set(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
      activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    try {
      block()
    } finally {
      scenario.onActivity { activity ->
        if (hadSecure.get()) {
          activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
      }
    }
  }

  private fun captureScreenshot(name: String) {
    compose.waitForIdle()
    val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
    uiAutomation.waitForIdle(500, 5_000)
    val bitmap = checkNotNull(uiAutomation.takeScreenshot()) { "Failed to capture $name" }
    val dir = File(context.getExternalFilesDir(null), "screenshots/notifications_settings").apply { mkdirs() }
    try {
      FileOutputStream(File(dir, name)).use { out ->
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
      }
    } finally {
      bitmap.recycle()
    }
  }
}
