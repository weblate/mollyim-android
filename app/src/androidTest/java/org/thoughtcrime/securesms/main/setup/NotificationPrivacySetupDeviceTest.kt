/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.main.setup

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.appsettings.R as AppSettingsR
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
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
class NotificationPrivacySetupDeviceTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)

  @get:Rule
  val animations = DisableAnimationsRule()

  @get:Rule
  val compose = createEmptyComposeRule()

  private val context get() = harness.context
  private var previousScreenSecurity = true
  private lateinit var previousPrivacy: NotificationPrivacyPreference
  private var previousRedactMentions = false
  private var previousChosen = true

  @Before
  fun setUp() {
    InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
      context.packageName,
      Manifest.permission.POST_NOTIFICATIONS
    )
    previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    previousPrivacy = SignalStore.settings.messageNotificationsPrivacy
    previousRedactMentions = SignalStore.settings.redactNotificationMentions
    previousChosen = SignalStore.collieSetup.notificationPrivacyChosen

    SignalStore.settings.isScreenSecurityEnabled = false
    SignalStore.settings.isMessageNotificationsEnabled = true
    SignalStore.settings.redactNotificationMentions = false
    SignalStore.collieSetup.notificationPrivacyChosen = false
    SetupItem.entries.forEach { SignalStore.collieSetup.setChoice(it, SetupChoice.NONE) }
    NotificationChannels.getInstance()
    SetupStatusRepository.refresh()
  }

  @After
  fun tearDown() {
    SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
    SignalStore.settings.messageNotificationsPrivacy = previousPrivacy
    SignalStore.settings.redactNotificationMentions = previousRedactMentions
    SignalStore.collieSetup.notificationPrivacyChosen = previousChosen
    SetupStatusRepository.refresh()
  }

  @Test
  fun pickNotificationPrivacyFromFinishSetupInlineSheet() {
    // The smoke runner clears app data before this class. Exercise the real first-launch default.
    assertEquals("none", SignalStore.settings.messageNotificationsPrivacy.toString())
    val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val scenario = ActivityScenario.launch<MainActivity>(intent)
    try {
      scenario.onActivity { activity ->
        FinishSetupBottomSheet.show(activity.supportFragmentManager)
      }

      val rowTitle = context.getString(R.string.CollieSetup__notification_privacy_title)
      val doneLabel = context.getString(R.string.CollieSetup__notification_privacy_done)

      compose.waitUntil(10_000) {
        compose.onAllNodesWithText(rowTitle).fetchSemanticsNodes().isNotEmpty()
      }
      compose.onAllNodesWithText(rowTitle).onLast().performScrollTo()
      captureScreenshot("01_finish_setup_todo.png")

      compose.onAllNodesWithText(rowTitle).onLast().performClick()
      compose.waitUntil(10_000) {
        compose.onAllNodesWithText(doneLabel).fetchSemanticsNodes().isNotEmpty()
      }
      val hiddenLabel = context.getString(AppSettingsR.string.arrays__no_name_or_message)
      compose.onAllNodesWithText(hiddenLabel).onLast().performScrollTo().assertIsSelected()
      captureScreenshot("02_notification_privacy_picker.png")

      if (CollieFlags.notificationMessageOnly) {
        val messageOnlyLabel = context.getString(R.string.CollieNotificationPrivacy__message_only)
        val redactTitle = context.getString(R.string.CollieNotificationPrivacy__redact_mentions_title)
        compose.onAllNodesWithText(messageOnlyLabel).onLast().performClick()
        compose.waitUntil(10_000) {
          compose.onAllNodesWithText(redactTitle).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodesWithText(redactTitle).onLast().performClick()
        captureScreenshot("03_notification_privacy_picker_message_only.png")
      } else {
        val nameAndMessage = context.getString(AppSettingsR.string.arrays__name_and_message)
        compose.onAllNodesWithText(nameAndMessage).onLast().performScrollTo().performClick()
      }

      compose.onAllNodesWithText(doneLabel).onLast().performScrollTo().performClick()
      val sheetBody = context.getString(R.string.CollieSetup__notification_privacy_sheet_body)
      compose.waitUntil(10_000) {
        SignalStore.collieSetup.notificationPrivacyChosen &&
          compose.onAllNodesWithText(sheetBody).fetchSemanticsNodes().isEmpty()
      }
      assertTrue(SignalStore.collieSetup.notificationPrivacyChosen)
      if (CollieFlags.notificationMessageOnly) {
        assertEquals("message", SignalStore.settings.messageNotificationsPrivacy.toString())
        assertTrue(SignalStore.settings.redactNotificationMentions)
        val messageOnlyLabel = context.getString(R.string.CollieNotificationPrivacy__message_only)
        compose.waitUntil(10_000) {
          compose.onAllNodesWithText(messageOnlyLabel).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodesWithText(messageOnlyLabel).onLast().assertExists()
      } else {
        assertEquals("all", SignalStore.settings.messageNotificationsPrivacy.toString())
      }
      captureScreenshot("04_finish_setup_done.png")
    } finally {
      scenario.close()
    }
  }

  private fun captureScreenshot(name: String) {
    compose.waitForIdle()
    val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
    val dir = File(context.getExternalFilesDir(null), "screenshots/setup_notification_privacy").apply { mkdirs() }
    FileOutputStream(File(dir, name)).use { out ->
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    }
  }
}
