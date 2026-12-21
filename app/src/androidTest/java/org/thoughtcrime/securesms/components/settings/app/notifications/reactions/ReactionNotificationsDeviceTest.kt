/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.notifications.reactions

import android.Manifest
import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.util.ServiceUtil
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.settings.app.AppSettingsActivity
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.notifications.reactions.ReactionDeliveryTier
import org.thoughtcrime.securesms.notifications.reactions.ReactionNotificationStore
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.io.FileOutputStream

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35, maxSdkVersion = 35)
class ReactionNotificationsDeviceTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 1, networkEnabled = false)

  @get:Rule
  val animations = DisableAnimationsRule()

  @get:Rule
  val compose = createEmptyComposeRule()

  private val context get() = harness.context
  private var previousScreenSecurity = true
  private var previousReactionNotifications = true

  @Before
  fun setUp() {
    assumeTrue("Requires TrailBlazer Beta reactionNotificationRules", CollieFlags.reactionNotificationRules)
    InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
      context.packageName,
      Manifest.permission.POST_NOTIFICATIONS
    )
    previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    previousReactionNotifications = SignalStore.settings.reactionNotifications
    SignalStore.settings.isScreenSecurityEnabled = false
    SignalStore.settings.reactionNotifications = true
    ReactionNotificationStore.resetAll()
    NotificationChannels.getInstance()
  }

  @After
  fun tearDown() {
    SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
    SignalStore.settings.reactionNotifications = previousReactionNotifications
    ReactionNotificationStore.resetAll()
  }

  @Test
  fun navigateAndConfigureQuietReactionRouting() {
    val notificationManager = ServiceUtil.getNotificationManager(context)
    assertNotNull(notificationManager.getNotificationChannel(NotificationChannels.REACTIONS))
    assertNotNull(notificationManager.getNotificationChannel(NotificationChannels.REACTIONS_SILENT))
    assertEquals(
      NotificationManager.IMPORTANCE_LOW,
      notificationManager.getNotificationChannel(NotificationChannels.REACTIONS_SILENT).importance
    )

    val scenario = ActivityScenario.launch<AppSettingsActivity>(AppSettingsActivity.notifications(context))
    try {
      val rowTitle = context.getString(R.string.CollieReactionNotifications__title)
      compose.waitUntil(10_000) {
        compose.onAllNodesWithText(rowTitle).fetchSemanticsNodes().isNotEmpty()
      }
      captureScreenshot("01_notifications_settings.png")

      compose.onNodeWithText(rowTitle).performClick()

      compose.waitUntil(10_000) {
        compose.onAllNodesWithText(context.getString(R.string.CollieReactionNotifications__preset_quiet_title))
          .fetchSemanticsNodes().isNotEmpty()
      }
      compose.onNodeWithTag(ReactionNotificationsTestTags.PRESET_STANDARD).assertIsSelected()
      captureScreenshot("02_reaction_notifications_standard.png")

      compose.onNodeWithTag(ReactionNotificationsTestTags.PRESET_QUIET).performClick()
      compose.waitForIdle()
      compose.onNodeWithTag(ReactionNotificationsTestTags.PRESET_QUIET).assertIsSelected()
      compose.onNodeWithTag(ReactionNotificationsTestTags.CHANNEL_NOISY).assertIsDisplayed()
      compose.onNodeWithTag(ReactionNotificationsTestTags.CHANNEL_SILENT).assertIsDisplayed()

      val peer = harness.others.first()
      assertEquals(
        ReactionDeliveryTier.NOISY,
        ReactionNotificationStore.resolveForNotification("\uD83D\uDC4D", peer, null)
      )
      assertEquals(
        ReactionDeliveryTier.SILENT,
        ReactionNotificationStore.resolveForNotification("\u2764\uFE0F", peer, null)
      )

      compose.onNodeWithTag(ReactionNotificationsTestTags.LIST)
        .performScrollToNode(hasTestTag(ReactionNotificationsTestTags.UNASSIGNED_SEGMENTED))
      compose.waitForIdle()
      captureScreenshot("03_reaction_notifications_quiet_routing.png")

      // Custom emoji group flow: open group picker, create, route, edit, and delete
      compose.onNodeWithTag(ReactionNotificationsTestTags.LIST)
        .performScrollToNode(hasTestTag(ReactionNotificationsTestTags.ADD_GROUP_NOISY))
      compose.onNodeWithTag(ReactionNotificationsTestTags.ADD_GROUP_NOISY).performClick()
      compose.waitUntil(10_000) {
        compose.onAllNodesWithText(context.getString(R.string.CollieReactionNotifications__create_custom_group))
          .fetchSemanticsNodes().isNotEmpty()
      }
      captureScreenshot("04_group_picker_with_custom.png")

      compose.onNodeWithTag(ReactionNotificationsTestTags.CREATE_CUSTOM_GROUP).performClick()
      compose.waitUntil(10_000) {
        compose.onAllNodesWithText(context.getString(R.string.CollieReactionNotifications__custom_group_name_label))
          .fetchSemanticsNodes().isNotEmpty()
      }
      compose.onNodeWithTag(ReactionNotificationsTestTags.CUSTOM_GROUP_NAME_INPUT).performTextInput("Work")
      compose.onNodeWithTag(ReactionNotificationsTestTags.CUSTOM_GROUP_ADD_EMOJI).performClick()
      val pickedEmoji = "\uD83D\uDE00"
      compose.waitUntil(10_000) {
        compose.onAllNodesWithContentDescription(pickedEmoji).fetchSemanticsNodes().isNotEmpty()
      }
      compose.onAllNodesWithContentDescription(pickedEmoji)[0].performClick()
      compose.waitForIdle()
      captureScreenshot("05_custom_group_editor.png")

      compose.onNodeWithTag(ReactionNotificationsTestTags.CUSTOM_GROUP_SAVE).performClick()
      compose.waitUntil(10_000) {
        compose.onAllNodesWithText("$pickedEmoji Work (1)").fetchSemanticsNodes().isNotEmpty()
      }
      compose.onNodeWithTag(ReactionNotificationsTestTags.LIST)
        .performScrollToNode(hasText("$pickedEmoji Work (1)"))
      compose.waitForIdle()
      captureScreenshot("06_custom_group_chip_routed.png")
      assertEquals(
        ReactionDeliveryTier.NOISY,
        ReactionNotificationStore.resolveForNotification(pickedEmoji, peer, null)
      )

      // Edit custom group name to VIP
      compose.onNodeWithText("$pickedEmoji Work (1)").performClick()
      compose.waitUntil(10_000) {
        compose.onAllNodesWithText(context.getString(R.string.CollieReactionNotifications__edit_custom_group))
          .fetchSemanticsNodes().isNotEmpty()
      }
      compose.onNodeWithTag(ReactionNotificationsTestTags.CUSTOM_GROUP_NAME_INPUT).performTextClearance()
      compose.onNodeWithTag(ReactionNotificationsTestTags.CUSTOM_GROUP_NAME_INPUT).performTextInput("VIP")
      compose.onNodeWithTag(ReactionNotificationsTestTags.CUSTOM_GROUP_SAVE).performClick()
      compose.waitUntil(10_000) {
        compose.onAllNodesWithText("$pickedEmoji VIP (1)").fetchSemanticsNodes().isNotEmpty()
      }
      compose.onNodeWithTag(ReactionNotificationsTestTags.LIST)
        .performScrollToNode(hasText("$pickedEmoji VIP (1)"))
      compose.waitForIdle()

      // Delete custom group
      compose.onNodeWithText("$pickedEmoji VIP (1)").performClick()
      compose.waitUntil(10_000) {
        compose.onAllNodesWithText(context.getString(R.string.CollieReactionNotifications__custom_group_delete))
          .fetchSemanticsNodes().isNotEmpty()
      }
      compose.onNodeWithTag(ReactionNotificationsTestTags.CUSTOM_GROUP_DELETE).performClick()
      compose.waitUntil(10_000) {
        compose.onAllNodesWithText("$pickedEmoji VIP (1)").fetchSemanticsNodes().isEmpty()
      }
      assertEquals(
        ReactionDeliveryTier.SILENT,
        ReactionNotificationStore.resolveForNotification(pickedEmoji, peer, null)
      )
    } finally {
      scenario.close()
    }
  }

  private fun captureScreenshot(fileName: String) {
    val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
    val bitmap = uiAutomation.takeScreenshot() ?: return
    val outDir = File(context.getExternalFilesDir(null), "reaction-notifications-screenshots")
    outDir.mkdirs()
    FileOutputStream(File(outDir, fileName)).use { out ->
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    }
    bitmap.recycle()
  }
}
