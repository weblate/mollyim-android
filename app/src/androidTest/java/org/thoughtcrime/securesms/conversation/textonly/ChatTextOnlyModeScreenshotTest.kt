/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.textonly

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.ScreenLockController
import org.thoughtcrime.securesms.components.settings.conversation.ConversationSettingsActivity
import org.thoughtcrime.securesms.components.settings.conversation.shared.ChatTextOnlyModeRowTestTags
import org.thoughtcrime.securesms.conversation.ConversationIntents
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.profiles.ProfileName
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Verifies per-chat Text-only mode toggle in Conversation Settings and composer restrictions
 * in ConversationActivity on API 35, capturing UI screenshots for PR review.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35, maxSdkVersion = 35)
class ChatTextOnlyModeScreenshotTest {
  @get:Rule(order = 0)
  val animations = DisableAnimationsRule()

  @get:Rule(order = 1)
  val harness = SignalActivityRule(othersCount = 1, createGroup = false, networkEnabled = false)

  @get:Rule(order = 2)
  val compose = createEmptyComposeRule()

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context get() = harness.context

  @Test
  fun toggleTextOnlyModeInSettingsAndRestrictConversationComposer() {
    assumeTrue("Requires TrailBlazer Beta textOnlyMode flag", CollieFlags.textOnlyMode)

    val contact = Recipient.resolved(harness.others.first())
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    val previousAutoLock = ScreenLockController.autoLock
    val previousLockAtStart = ScreenLockController.lockScreenAtStart
    val previousTextOnly = ChatTextOnlyMode.isEnabled(contact.id)

    try {
      SignalStore.settings.isScreenSecurityEnabled = false
      ScreenLockController.enableAutoLock(false)
      ScreenLockController.lockScreenAtStart = false
      ChatTextOnlyMode.setEnabled(contact.id.toLong(), false)
      SignalDatabase.recipients.setProfileName(contact.id, ProfileName.fromParts("Jordan", ""))

      val sectionTitle = context.getString(R.string.ConversationSettings__collie_section_title)
      val textOnlyTitle = context.getString(R.string.ChatTextOnlyMode__title)

      ActivityScenario.launch<ConversationSettingsActivity>(
        ConversationSettingsActivity.forRecipient(context, Recipient.resolved(contact.id))
      ).use { scenario ->
        scrollTextOnlyRowIntoView(loadedTitle = "Jordan", sectionTitle = sectionTitle)
        compose.waitUntil(15_000) {
          compose.onAllNodesWithText(textOnlyTitle).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
        compose.onNodeWithTag(ChatTextOnlyModeRowTestTags.ROW).assertIsDisplayed()
        assertFalse(ChatTextOnlyMode.isEnabled(contact.id))
        capture(scenario, "01-settings-text-only-off.png")

        compose.onNodeWithTag(ChatTextOnlyModeRowTestTags.ROW).performClick()
        compose.waitForIdle()
        assertTrue(ChatTextOnlyMode.isEnabled(contact.id))
        capture(scenario, "02-settings-text-only-on.png")
      }

      val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(contact.id))
      val conversationIntent = ConversationIntents.createBuilder(context, contact.id, threadId).blockingGet().build()
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        scenario.onActivity { activity ->
          val launcherIntent = activity.intent
          instrumentation.callActivityOnNewIntent(activity, Intent(conversationIntent))
          activity.intent = launcherIntent
        }

        val expectedHint = context.getString(R.string.ChatTextOnlyMode__composer_hint)
        compose.waitUntil(15_000) {
          var ready = false
          scenario.onActivity { activity ->
            val composeText = activity.findViewById<EditText>(R.id.embedded_text_editor)
            ready = composeText != null && composeText.hint?.toString() == expectedHint
          }
          ready
        }
        scenario.onActivity { activity ->
          val composeText = activity.findViewById<EditText>(R.id.embedded_text_editor)
          val quickAttach = activity.findViewById<View>(R.id.quick_attachment_toggle)
          val inlineAttach = activity.findViewById<View>(R.id.inline_attachment_container)
          assertEquals(expectedHint, composeText.hint?.toString())
          assertNotEquals(View.VISIBLE, quickAttach.visibility)
          assertNotEquals(View.VISIBLE, inlineAttach.visibility)
        }
        capture(scenario, "03-conversation-text-only-composer.png")
      }
    } finally {
      ChatTextOnlyMode.setEnabled(contact.id.toLong(), previousTextOnly)
      SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
      ScreenLockController.enableAutoLock(previousAutoLock)
      ScreenLockController.lockScreenAtStart = previousLockAtStart
    }
  }

  private fun scrollTextOnlyRowIntoView(loadedTitle: String, sectionTitle: String) {
    compose.waitUntil(15_000) {
      compose.onAllNodesWithText(loadedTitle).fetchSemanticsNodes().isNotEmpty() &&
        compose.onAllNodes(hasScrollAction()).fetchSemanticsNodes().singleOrNull()?.let { node ->
          val rows = node.config.getOrNull(SemanticsProperties.CollectionInfo)?.rowCount ?: 0
          rows > 0 && node.boundsInRoot.width > 0f && node.boundsInRoot.height > 0f
        } == true
    }
    compose.onNode(hasScrollAction()).performScrollToNode(hasText(sectionTitle))
    compose.waitForIdle()
    compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag(ChatTextOnlyModeRowTestTags.ROW))
    compose.waitForIdle()
    compose.onNode(hasScrollAction()).performTouchInput {
      swipeUp(startY = bottom * 0.65f, endY = bottom * 0.45f)
    }
    compose.waitForIdle()
  }

  private fun <T : Activity> capture(scenario: ActivityScenario<T>, name: String) {
    compose.waitForIdle()
    instrumentation.waitForIdleSync()
    compose.waitUntil(5_000) { instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() == context.packageName }

    val frameCommitted = CountDownLatch(1)
    scenario.onActivity { activity ->
      assertEquals("Screen security is disabled only for evidence capture", 0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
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
        val directory = File(parent, "text-only-mode")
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
