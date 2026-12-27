/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.notifications

import android.Manifest
import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35, maxSdkVersion = 35)
class NotificationMessageOnlyDeviceTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)

  @get:Rule
  val animations = DisableAnimationsRule()

  @get:Rule
  val compose = createEmptyComposeRule()

  private val context get() = harness.context
  private var previousScreenSecurity = true
  private var previousPrivacy = NotificationPrivacyPreference("none")
  private var previousRedactMentions = false
  private var previousNotificationsEnabled = true

  @Before
  fun setUp() {
    assumeTrue("Requires TrailBlazer Beta notificationMessageOnly", CollieFlags.notificationMessageOnly)
    InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
      context.packageName,
      Manifest.permission.POST_NOTIFICATIONS
    )
    previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    previousPrivacy = SignalStore.settings.messageNotificationsPrivacy
    previousRedactMentions = SignalStore.settings.redactNotificationMentions
    previousNotificationsEnabled = SignalStore.settings.isMessageNotificationsEnabled

    SignalStore.settings.isScreenSecurityEnabled = false
    SignalStore.settings.isMessageNotificationsEnabled = true
    SignalStore.settings.messageNotificationsPrivacy = NotificationPrivacyPreference("none")
    SignalStore.settings.redactNotificationMentions = false
    NotificationChannels.getInstance()
  }

  @After
  fun tearDown() {
    SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
    SignalStore.settings.messageNotificationsPrivacy = previousPrivacy
    SignalStore.settings.redactNotificationMentions = previousRedactMentions
    SignalStore.settings.isMessageNotificationsEnabled = previousNotificationsEnabled
  }

  @Test
  fun selectMessageOnlyAndToggleMentionRedaction() {
    val scenario = ActivityScenario.launch<AppSettingsActivity>(AppSettingsActivity.notifications(context))
    try {
      val showLabel = context.getString(AppSettingsR.string.preferences_notifications__show)
      val messageOnlyLabel = context.getString(R.string.CollieNotificationPrivacy__message_only)
      val redactTitle = context.getString(R.string.CollieNotificationPrivacy__redact_mentions_title)
      val nameOnlyLabel = context.getString(AppSettingsR.string.arrays__name_only)

      compose.waitUntil(10_000) {
        compose.onAllNodesWithText(showLabel).fetchSemanticsNodes().isNotEmpty()
      }
      assertTrue(compose.onAllNodesWithText(redactTitle).fetchSemanticsNodes().isEmpty())

      compose.onNodeWithText(showLabel).performClick()
      compose.waitUntil(10_000) {
        compose.onAllNodesWithText(messageOnlyLabel).fetchSemanticsNodes().isNotEmpty()
      }
      compose.onNodeWithText(messageOnlyLabel).assertIsDisplayed()
      captureScreenshot("01_show_dialog_message_only.png")

      compose.onNodeWithText(messageOnlyLabel).performClick()
      compose.waitUntil(10_000) {
        compose.onAllNodesWithText(redactTitle).fetchSemanticsNodes().isNotEmpty()
      }
      assertEquals("message", SignalStore.settings.messageNotificationsPrivacy.toString())
      assertTrue(SignalStore.settings.messageNotificationsPrivacy.isDisplayMessageOnly)
      compose.onNodeWithText(redactTitle).assertIsDisplayed()
      captureScreenshot("02_notifications_settings_message_only.png")

      compose.onNodeWithText(redactTitle).performClick()
      compose.waitUntil(5_000) { SignalStore.settings.redactNotificationMentions }
      assertTrue(SignalStore.settings.redactNotificationMentions)
      captureScreenshot("03_notifications_settings_redact_mentions_on.png")

      compose.onNodeWithText(showLabel).performClick()
      compose.waitUntil(10_000) {
        compose.onAllNodesWithText(nameOnlyLabel).fetchSemanticsNodes().isNotEmpty()
      }
      compose.onNodeWithText(nameOnlyLabel).performClick()
      compose.waitUntil(10_000) {
        compose.onAllNodesWithText(redactTitle).fetchSemanticsNodes().isEmpty()
      }
      assertFalse(SignalStore.settings.messageNotificationsPrivacy.isDisplayMessageOnly)
    } finally {
      scenario.close()
    }
  }

  private fun captureScreenshot(name: String) {
    compose.waitForIdle()
    val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
    val dir = File(context.getExternalFilesDir(null), "screenshots/notification_message_only").apply { mkdirs() }
    FileOutputStream(File(dir, name)).use { out ->
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    }
  }
}
