/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.v2

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Environment
import android.provider.MediaStore
import android.view.WindowManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.font.FontStyle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matchers.allOf
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.appsettings.collie.CollieSettingsTestTags
import org.signal.appsettings.routes.AppSettingsRoute
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.settings.TextFiltersSheetTestTags
import org.thoughtcrime.securesms.components.settings.app.AppSettingsNavigationActivity
import org.thoughtcrime.securesms.components.settings.conversation.ConversationSettingsActivity
import org.thoughtcrime.securesms.components.settings.conversation.shared.ChatTextFiltersRowTestTags
import org.thoughtcrime.securesms.conversation.ConversationIntents
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.util.DynamicTheme
import org.thoughtcrime.securesms.util.ThemePalettes
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.mms.QuoteMissingState
import org.thoughtcrime.securesms.mms.QuoteModel
import org.thoughtcrime.securesms.profiles.ProfileName
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.thoughtcrime.securesms.testing.actions.scrollToDescendant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.signal.appsettings.R as AppSettingsR

@RunWith(AndroidJUnit4::class)
class ConversationTextFiltersDeviceTest {

  @get:Rule(order = 0)
  val animations = DisableAnimationsRule()

  @get:Rule(order = 1)
  val harness = SignalActivityRule(othersCount = 1, networkEnabled = false)

  @get:Rule(order = 2)
  val compose = createEmptyComposeRule()

  @Test
  fun originalMessageCollapsesAndItsQuotedTextRemainsVisible() {
    assumeTrue("Requires TrailBlazer Beta textFilters", CollieFlags.textFilters)
    val author = harness.others.single()
    SignalDatabase.recipients.setProfileName(author, ProfileName.fromParts("Alex", ""))
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(author))
    val originalTimestamp = System.currentTimeMillis() - 1_000
    val originalText = "citrus orchard example"
    val replyText = "Thanks for the example"
    val previousRules = SignalStore.settings.globalTextFilters
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    val insertedIds = mutableListOf<Long>()

    fun insert(timestamp: Long, body: String, quote: QuoteModel? = null) {
      val message = IncomingMessage(
        type = MessageType.NORMAL,
        from = author,
        sentTimeMillis = timestamp,
        serverTimeMillis = timestamp,
        receivedTimeMillis = timestamp,
        body = body,
        quote = quote
      )
      insertedIds += SignalDatabase.messages.insertMessageInbox(message, threadId).get().messageId
    }

    try {
      SignalStore.settings.isScreenSecurityEnabled = false
      SignalStore.settings.globalTextFilters = "citrus"
      insert(originalTimestamp, originalText)
      insert(
        originalTimestamp + 1,
        replyText,
        QuoteModel(
          id = originalTimestamp,
          author = author,
          text = originalText,
          missingState = QuoteMissingState.None,
          attachment = null,
          mentions = emptyList(),
          type = QuoteModel.Type.NORMAL,
          bodyRanges = null
        )
      )
      SignalDatabase.threads.setRead(threadId)

      val conversationIntent = ConversationIntents.createBuilder(harness.context, author, threadId).blockingGet().build()
      val instrumentation = InstrumentationRegistry.getInstrumentation()
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        scenario.onActivity { activity ->
          val launcherIntent = activity.intent
          instrumentation.callActivityOnNewIntent(activity, Intent(conversationIntent))
          activity.intent = launcherIntent
        }

        scrollToDescendant(R.id.conversation_item_recycler, withText(R.string.ConversationTextFilters__reveal), timeoutMs = 20_000)
        onView(allOf(withId(R.id.filtered_message_reveal_button), withText(R.string.ConversationTextFilters__reveal)))
          .check(matches(isDisplayed()))
        scrollToDescendant(R.id.conversation_item_recycler, withText(replyText), timeoutMs = 20_000)
        onView(withText(replyText)).check(matches(isDisplayed()))
        onView(withText(originalText)).check(matches(isDisplayed()))
        withScreenSecurityTemporarilyDisabled(scenario) {
          captureScreenshot(scenario, "filtered-timeline-pill", waitForCompose = false)
        }
      }
    } finally {
      SignalStore.settings.globalTextFilters = previousRules
      SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
      insertedIds.asReversed().forEach { SignalDatabase.messages.deleteMessage(it) }
    }
  }

  @Test
  fun textFiltersRowsDisplayScopeSubtitleAndActiveCounts() {
    assumeTrue("Requires TrailBlazer Beta textFilters", CollieFlags.textFilters)
    val author = harness.others.single()
    val authorId = author.toLong()
    SignalDatabase.recipients.setProfileName(author, ProfileName.fromParts("Alex", ""))
    val previousGlobalRules = SignalStore.settings.globalTextFilters
    val previousChatRules = SignalStore.settings.getChatTextFilters(authorId)
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled

    try {
      SignalStore.settings.isScreenSecurityEnabled = false
      SignalStore.settings.setChatTextFilters(authorId, "")
      SignalStore.settings.globalTextFilters = "citrus\napricot"

      ActivityScenario.launch<ConversationSettingsActivity>(
        ConversationSettingsActivity.forRecipient(harness.context, Recipient.resolved(author))
      ).use { scenario ->
        compose.waitUntil(15_000) { compose.onAllNodes(hasScrollAction()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag(ChatTextFiltersRowTestTags.ROW))
        compose.waitUntil(15_000) {
          compose.onAllNodesWithTag(ChatTextFiltersRowTestTags.ROW).fetchSemanticsNodes().isNotEmpty()
        }

        compose.onNodeWithTag(ChatTextFiltersRowTestTags.ROW).assertIsDisplayed()
        compose.onNodeWithText(harness.context.getString(R.string.ChatTextFiltersRow__description)).assertIsDisplayed()
        compose.onNodeWithTag(ChatTextFiltersRowTestTags.STATUS, useUnmergedTree = true)
          .assertIsDisplayed()
          .assertTextEquals(harness.context.getString(R.string.ChatTextFiltersRow__off))

        val chatRowTexts = compose.onNodeWithTag(ChatTextFiltersRowTestTags.ROW)
          .fetchSemanticsNode()
          .config[SemanticsProperties.Text]
        val chatTitle = chatRowTexts.first { it.text == harness.context.getString(R.string.TextFiltersDialog__title) }
        assertTrue(
          "Conversation settings Text filters title should be italicized",
          chatTitle.spanStyles.any { it.item.fontStyle == FontStyle.Italic }
        )

        compose.onNodeWithTag(ChatTextFiltersRowTestTags.ROW).performClick()
        compose.waitUntil(10_000) {
          compose.onAllNodesWithTag(TextFiltersSheetTestTags.INHERITED_SECTION).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(TextFiltersSheetTestTags.INHERITED_SECTION).assertIsDisplayed()
        withScreenSecurityTemporarilyDisabled(scenario) {
          captureScreenshot(scenario, "text-filters-chip-sheet", waitForCompose = true)
        }
        compose.onNodeWithTag(TextFiltersSheetTestTags.PLAIN_TEXT_TOGGLE).performScrollTo().performClick()
        compose.onNodeWithTag(TextFiltersSheetTestTags.PLAIN_TEXT_INPUT)
          .performScrollTo()
          .performTextReplacement("citrus\napricot")
        compose.onNodeWithTag(TextFiltersSheetTestTags.SAVE_BUTTON).performClick()

        val expectedTwoFilters = harness.context.resources.getQuantityString(R.plurals.ChatTextFiltersRow__active_count, 2, 2)
        compose.onNodeWithTag(ChatTextFiltersRowTestTags.STATUS, useUnmergedTree = true)
          .assertIsDisplayed()
          .assertTextEquals(expectedTwoFilters)

        withScreenSecurityTemporarilyDisabled(scenario) {
          captureScreenshot(scenario, "chat-text-filters-row", waitForCompose = true)
        }
      }

      ActivityScenario.launch<AppSettingsNavigationActivity>(
        AppSettingsNavigationActivity.createIntent(harness.context, AppSettingsRoute.Collie)
      ).use { scenario ->
        compose.waitUntil(15_000) {
          compose.onAllNodesWithTag(CollieSettingsTestTags.SCROLLER).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(CollieSettingsTestTags.SCROLLER)
          .performScrollToNode(hasTestTag(CollieSettingsTestTags.ROW_TEXT_FILTERS))
        compose.onNodeWithTag(CollieSettingsTestTags.ROW_TEXT_FILTERS).assertIsDisplayed()

        val collieTitleText = harness.context.getString(AppSettingsR.string.CollieSettings__text_filters)
        val collieSummaryText = harness.context.getString(AppSettingsR.string.CollieSettings__text_filters_summary)
        val expectedGlobalCount = harness.context.resources.getQuantityString(
          AppSettingsR.plurals.CollieSettings__text_filters_active_count,
          2,
          2
        )
        compose.onNodeWithText(collieSummaryText).assertIsDisplayed()
        compose.onNodeWithText(expectedGlobalCount).assertIsDisplayed()

        val collieRowTexts = compose.onNodeWithTag(CollieSettingsTestTags.ROW_TEXT_FILTERS)
          .fetchSemanticsNode()
          .config[SemanticsProperties.Text]
        val collieTitle = collieRowTexts.first { it.text == collieTitleText }
        assertFalse(
          "Collie settings Text filters title should not be italicized",
          collieTitle.spanStyles.any { it.item.fontStyle == FontStyle.Italic }
        )

        withScreenSecurityTemporarilyDisabled(scenario) {
          captureScreenshot(scenario, "collie-settings-text-filters-row", waitForCompose = true)
        }
      }
    } finally {
      SignalStore.settings.globalTextFilters = previousGlobalRules
      SignalStore.settings.setChatTextFilters(authorId, previousChatRules)
      SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
    }
  }

  @Test
  fun textFiltersChipSheetRendersInLightDarkAndPureBlack() {
    assumeTrue("Requires TrailBlazer Beta textFilters", CollieFlags.textFilters)
    val author = harness.others.single()
    val authorId = author.toLong()
    SignalDatabase.recipients.setProfileName(author, ProfileName.fromParts("Alex", ""))
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val previousGlobalRules = SignalStore.settings.globalTextFilters
    val previousChatRules = SignalStore.settings.getChatTextFilters(authorId)
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    val previousTheme = SignalStore.settings.theme
    val previousPureBlack = SignalStore.settings.isPureBlackEnabled

    val modes = listOf(
      Triple("light", SettingsValues.Theme.LIGHT, false),
      Triple("dark", SettingsValues.Theme.DARK, false),
      Triple("pure-black", SettingsValues.Theme.DARK, true)
    )

    try {
      SignalStore.settings.isScreenSecurityEnabled = false
      SignalStore.settings.globalTextFilters = "citrus\napricot"
      SignalStore.settings.setChatTextFilters(authorId, "spoiler\nmatch result")

      modes.forEach { (label, theme, pureBlack) ->
        instrumentation.runOnMainSync {
          SignalStore.settings.setTheme(theme, false)
          ThemePalettes.setPureBlack(harness.context, pureBlack)
          DynamicTheme.setDefaultDayNightMode(harness.context)
        }

        ActivityScenario.launch<ConversationSettingsActivity>(
          ConversationSettingsActivity.forRecipient(harness.context, Recipient.resolved(author))
        ).use { scenario ->
          compose.waitUntil(15_000) { compose.onAllNodes(hasScrollAction()).fetchSemanticsNodes().isNotEmpty() }
          compose.onNode(hasScrollAction()).performScrollToNode(hasTestTag(ChatTextFiltersRowTestTags.ROW))
          compose.waitUntil(15_000) {
            compose.onAllNodesWithTag(ChatTextFiltersRowTestTags.ROW).fetchSemanticsNodes().isNotEmpty()
          }
          compose.onNodeWithTag(ChatTextFiltersRowTestTags.ROW).performClick()
          compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(TextFiltersSheetTestTags.INHERITED_SECTION).fetchSemanticsNodes().isNotEmpty()
          }
          compose.onNodeWithTag(TextFiltersSheetTestTags.chip("spoiler")).assertIsDisplayed()
          compose.onNodeWithTag(TextFiltersSheetTestTags.chip("match result")).assertIsDisplayed()
          compose.onNodeWithTag(TextFiltersSheetTestTags.INHERITED_SECTION).assertIsDisplayed()
          withScreenSecurityTemporarilyDisabled(scenario) {
            captureScreenshot(scenario, "text-filters-chip-sheet-$label", waitForCompose = true)
          }
        }
      }
    } finally {
      instrumentation.runOnMainSync {
        SignalStore.settings.setTheme(previousTheme, false)
        ThemePalettes.setPureBlack(harness.context, previousPureBlack)
        DynamicTheme.setDefaultDayNightMode(harness.context)
      }
      SignalStore.settings.globalTextFilters = previousGlobalRules
      SignalStore.settings.setChatTextFilters(authorId, previousChatRules)
      SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
    }
  }

  private fun <T : Activity> withScreenSecurityTemporarilyDisabled(
    scenario: ActivityScenario<T>,
    block: () -> Unit
  ) {
    val hadSecureFlag = AtomicBoolean()
    scenario.onActivity { activity ->
      hadSecureFlag.set(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
      activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    try {
      block()
    } finally {
      scenario.onActivity { activity ->
        if (hadSecureFlag.get()) {
          activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
          activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
      }
    }
  }

  private fun <T : Activity> captureScreenshot(
    scenario: ActivityScenario<T>,
    name: String,
    waitForCompose: Boolean
  ) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    if (waitForCompose) {
      compose.waitForIdle()
    }
    instrumentation.waitForIdleSync()

    val frameCommitted = CountDownLatch(1)
    val callback = Runnable { frameCommitted.countDown() }
    scenario.onActivity { activity ->
      val decor = activity.window.decorView
      assertTrue("Screenshot capture requires hardware rendering", decor.isHardwareAccelerated)
      decor.viewTreeObserver.registerFrameCommitCallback(callback)
      decor.postInvalidateOnAnimation()
    }
    try {
      assertTrue("Activity did not submit its rendered frame", frameCommitted.await(15, TimeUnit.SECONDS))
    } finally {
      scenario.onActivity { activity ->
        val observer = activity.window.decorView.viewTreeObserver
        if (observer.isAlive) observer.unregisterFrameCommitCallback(callback)
      }
    }
    instrumentation.uiAutomation.waitForIdle(500, 5_000)

    val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot()) {
      "Could not capture $name screenshot"
    }
    val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/text-filters/"
    try {
      var nonBlackPixels = 0
      for (y in 0 until bitmap.height step 8) {
        for (x in 0 until bitmap.width step 8) {
          if (bitmap.getPixel(x, y) != Color.BLACK) nonBlackPixels++
        }
      }
      assertTrue("Screenshot $name must contain visible app content", nonBlackPixels > 100)

      scenario.onActivity { activity ->
        val resolver = activity.contentResolver
        resolver.delete(
          MediaStore.Downloads.EXTERNAL_CONTENT_URI,
          "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
          arrayOf("$name.png", relativePath)
        )
        val uri = checkNotNull(
          resolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
              put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.png")
              put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
              put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
              put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
          )
        )
        checkNotNull(resolver.openOutputStream(uri)).use {
          assertTrue("Could not encode $name screenshot", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
      }
    } finally {
      bitmap.recycle()
    }
  }
}
