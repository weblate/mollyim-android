/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.main.setup

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File

/** Walks through "Not now", "Don't remind me", undo, and Skip in the real Chats screen. Needs an install without notification permission. */
@RunWith(AndroidJUnit4::class)
class SetupDeclineDeviceTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)
  @get:Rule val compose = createEmptyComposeRule()

  private val oldSecurity by lazy { SignalStore.settings.isScreenSecurityEnabled }

  @Before
  fun setUp() {
    assumeFalse("Install without notification permission", NotificationChannels.getInstance().areNotificationsEnabled())
    oldSecurity
    SignalStore.settings.isScreenSecurityEnabled = false
    SignalStore.settings.isMessageNotificationsEnabled = true
    reset()
  }

  @After
  fun tearDown() {
    SignalStore.settings.isScreenSecurityEnabled = oldSecurity
    reset()
  }

  @Test
  fun decliningNotificationsIsQuietUndoableAndReachableFromTheMenu() {
    openChats()
    awaitText(R.string.CollieProblem__dont_remind_me)
    screenshot("1-banner")

    compose.onNodeWithText(text(R.string.CollieProblem__dont_remind_me)).performClick()
    awaitText(R.string.CollieProblem__notifications_declined)
    screenshot("2-declined")
    compose.onNodeWithText(text(R.string.ConversationListFragment_undo)).performClick()
    awaitText(R.string.CollieProblem__dont_remind_me)
    assertEquals(SetupChoice.NONE, SignalStore.collieSetup.choice(SetupItem.NOTIFICATIONS))

    compose.onNodeWithText(text(R.string.CollieProblem__dont_remind_me)).performClick()
    awaitGone(R.string.CollieStatus__notifications_off_long)

    openSetup(R.string.CollieMenu__finish_setup)
    awaitText(R.string.CollieSetup__skipped_section)
    screenshot("3-setup")
    compose.onNodeWithContentDescription(context.getString(R.string.CollieSetup__skip_description, text(R.string.CollieSetup__backups_title)))
      .performScrollTo()
      .performClick()
    awaitText(R.string.CollieSetup__backups_skipped)
    screenshot("4-setup-backups-skipped")
  }

  @Test
  fun notNowHidesTheBannerButKeepsTheStatusLine() {
    openChats()
    awaitText(R.string.CollieProblem__dont_remind_me)
    compose.onNodeWithContentDescription(text(R.string.CollieProblem__not_now)).performClick()
    awaitText(R.string.CollieProblem__hidden_for_3_days)
    screenshot("5-not-now")
    awaitGone(R.string.CollieProblem__dont_remind_me)
    // Large text leaves room only for the shorter wording.
    compose.onNode(hasText(text(R.string.CollieStatus__notifications_off_long)) or hasText(text(R.string.CollieStatus__notifications_off_short))).assertIsDisplayed()
  }

  @Test
  fun setupStaysInTheMenuWhenEverythingIsSkipped() {
    // Staying connected is settled once it is picked on purpose, so nothing is left to do.
    SignalStore.settings.preferredNotificationMethod = SettingsValues.NotificationDeliveryMethod.WEBSOCKET
    SetupItem.entries.filter { it.canDecline }.forEach { SignalStore.collieSetup.setChoice(it, SetupChoice.DECLINED) }
    openChats()
    openSetup(R.string.CollieMenu__setup)
    awaitText(R.string.CollieSetup__skipped_section)
    compose.onNodeWithText(text(R.string.CollieSetup__title_settled)).assertIsDisplayed()
    screenshot("6-all-skipped")
  }

  @Test
  fun aBackupThatStoppedWorkingShowsTheMildLine() {
    SignalStore.collieSetup.setChoice(SetupItem.NOTIFICATIONS, SetupChoice.DECLINED)
    SignalStore.backup.newLocalBackupsEnabled = true
    SignalStore.backup.newLocalBackupsLastBackupFailed = true
    openChats()
    awaitText(R.string.CollieStatus__backups_failing_long)
    awaitText(R.string.CollieSetup__backups_failing)
    compose.onNode(hasText(text(R.string.CollieSetup__backups_title)) and hasStateDescription(text(R.string.CollieSetup__failing_description))).assertIsDisplayed()
    screenshot("7-backups-failing")

    openSetup(R.string.CollieMenu__finish_setup)
    awaitText(R.string.CollieSetup__skipped_section)
    screenshot("8-setup-backups-failing")
  }

  private val context get() = harness.context

  private fun text(id: Int) = context.getString(id)

  private fun reset() {
    SetupItem.entries.forEach { SignalStore.collieSetup.setChoice(it, SetupChoice.NONE) }
    Problem.entries.forEach { SignalStore.collieSetup.snoozeBanner(it, 0) }
    SignalStore.backup.newLocalBackupsEnabled = false
    SignalStore.backup.newLocalBackupsLastBackupFailed = false
  }

  private fun openChats() {
    context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
  }

  private fun openSetup(label: Int) {
    val overflow = text(R.string.MainToolbar__more_options_content_description)
    compose.waitUntil(20_000) { compose.onAllNodes(hasContentDescription(overflow)).fetchSemanticsNodes().isNotEmpty() }
    compose.onNodeWithContentDescription(overflow).performClick()
    awaitText(label)
    compose.onNodeWithText(text(label)).performClick()
  }

  private fun awaitText(id: Int) = compose.waitUntil(20_000) { compose.onAllNodes(hasText(text(id))).fetchSemanticsNodes().isNotEmpty() }

  private fun awaitGone(id: Int) = compose.waitUntil(20_000) { compose.onAllNodes(hasText(text(id))).fetchSemanticsNodes().isEmpty() }

  private fun screenshot(name: String) {
    compose.waitForIdle()
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    automation.waitForIdle(500, 5_000)
    val bitmap = checkNotNull(automation.takeScreenshot()) { "Could not capture $name" }
    val directory = checkNotNull(context.getExternalFilesDir("setup-decline"))
    File(directory, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    bitmap.recycle()
  }
}
