/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.search

import android.app.Activity
import android.app.UiAutomation
import android.graphics.Bitmap
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.annotation.RequiresApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.hamcrest.Matchers.allOf
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.ui.BottomSheetUtil
import org.signal.core.util.ServiceUtil
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.profiles.ProfileName
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Deterministic API 35 verification and screenshot capture for Search Filter Chips across both
 * Stable (gating negative check) and TrailBlazer Beta (inline chips, quick presets, per-field
 * clear, inverted range validation, and one-tap clear).
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
@RequiresApi(35)
class SearchFilterChipsDeviceTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 1, networkEnabled = false)

  @get:Rule
  val animations = DisableAnimationsRule()

  @get:Rule
  val compose = createEmptyComposeRule()

  private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
  private val context get() = harness.context

  @Test
  fun searchFiltersRespectEditionGateAndValidateDates() {
    val previousBetterSearch = SignalStore.labs.betterSearch
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    val seededThreadId = seedConversation()

    SignalStore.labs.betterSearch = true
    SignalStore.settings.isScreenSecurityEnabled = false

    try {
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        clearFlagSecure(scenario)

        val searchButtonDesc = context.getString(R.string.conversation_list_search_description)
        compose.waitUntil(15_000) {
          compose.onAllNodes(hasContentDescription(searchButtonDesc)).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithContentDescription(searchButtonDesc).performClick()

        val filterIconDesc = context.getString(R.string.MainToolbar__search_filter_content_description)
        compose.waitUntil(15_000) {
          compose.onAllNodes(hasContentDescription(filterIconDesc)).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        hideKeyboard(scenario)

        if (!CollieFlags.searchFilterChips) {
          // Stable edition: inline chip bar and beta sheet enhancements remain gated off.
          compose.onNodeWithTag(SearchFilterTestTags.CHIP_BAR).assertDoesNotExist()
          saveScreenshot("01-before-stable-search")

          compose.onNodeWithContentDescription(filterIconDesc).performClick()
          val sheetTitle = context.getString(R.string.SearchFilterBottomSheet__filter_search)
          compose.waitUntil(15_000) {
            compose.onAllNodesWithText(sheetTitle).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
          }
          compose.onNodeWithText(sheetTitle).assertIsDisplayed()
          compose.onNodeWithTag(SearchFilterTestTags.PRESET_7D).assertDoesNotExist()
          compose.onNodeWithTag(SearchFilterTestTags.PRESET_30D).assertDoesNotExist()
          saveScreenshot("02-before-stable-sheet")
        } else {
          // TrailBlazer Beta edition: inline chips, presets, per-field clear, and live validation.
          compose.waitUntil(15_000) {
            compose.onAllNodesWithTag(SearchFilterTestTags.CHIP_BAR).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
          }
          compose.onNodeWithTag(SearchFilterTestTags.CHIP_FROM).assertIsDisplayed()
          compose.onNodeWithTag(SearchFilterTestTags.CHIP_DATE).assertIsDisplayed()
          compose.onNodeWithTag(SearchFilterTestTags.CHIP_CLEAR).assertDoesNotExist()
          saveScreenshot("03-after-beta-search-chips-empty")

          // Tap Date chip to open SearchFilterBottomSheet with quick presets.
          compose.onNodeWithTag(SearchFilterTestTags.CHIP_DATE).performClick()
          compose.waitUntil(15_000) {
            compose.onAllNodesWithTag(SearchFilterTestTags.PRESET_7D).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
          }
          compose.onNodeWithTag(SearchFilterTestTags.PRESET_7D).assertIsDisplayed()
          compose.onNodeWithTag(SearchFilterTestTags.PRESET_30D).assertIsDisplayed()

          // Apply Last 7 days preset and verify per-field clear icons appear.
          compose.onNodeWithTag(SearchFilterTestTags.PRESET_7D).performClick()
          compose.onNodeWithTag(SearchFilterTestTags.PRESET_7D).assertIsSelected()
          compose.onNodeWithTag(SearchFilterTestTags.CLEAR_START_DATE).assertIsDisplayed()
          compose.onNodeWithTag(SearchFilterTestTags.CLEAR_END_DATE).assertIsDisplayed()
          saveScreenshot("04-after-beta-sheet-preset-7d")

          // Verify per-field clear removes only Start date and deselects the preset, then re-select.
          compose.onNodeWithTag(SearchFilterTestTags.CLEAR_START_DATE).performClick()
          compose.onNodeWithTag(SearchFilterTestTags.PRESET_7D).assertIsNotSelected()
          compose.onNodeWithTag(SearchFilterTestTags.CLEAR_START_DATE).assertDoesNotExist()
          compose.onNodeWithTag(SearchFilterTestTags.CLEAR_END_DATE).assertIsDisplayed()
          compose.onNodeWithTag(SearchFilterTestTags.PRESET_7D).performClick()
          compose.onNodeWithTag(SearchFilterTestTags.PRESET_7D).assertIsSelected()

          // Confirm Apply updates inline Date chip and reveals Clear chip.
          compose.onNodeWithTag(SearchFilterTestTags.SHEET_APPLY_BUTTON).performClick()
          compose.waitUntil(15_000) {
            compose.onAllNodesWithTag(SearchFilterTestTags.SHEET_APPLY_BUTTON).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
          }
          compose.waitUntil(15_000) {
            compose.onAllNodesWithTag(SearchFilterTestTags.CHIP_CLEAR).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
          }
          compose.onNodeWithTag(SearchFilterTestTags.CHIP_DATE).assertIsSelected()
          compose.onNodeWithTag(SearchFilterTestTags.CHIP_CLEAR).assertIsDisplayed()
          hideKeyboard(scenario)
          saveScreenshot("05-after-beta-search-chips-active")

          // Open sheet with an inverted date range and verify inline error + disabled Apply.
          val zone = ZoneId.systemDefault()
          val today = LocalDate.now(zone)
          val invertedStart = today.atStartOfDay(zone).toInstant().toEpochMilli()
          val invertedEnd = today.minusDays(5).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
          scenario.onActivity { activity ->
            SearchFilterBottomSheet.show(
              activity.supportFragmentManager,
              invertedStart,
              invertedEnd,
              null
            )
          }
          compose.waitUntil(15_000) {
            compose.onAllNodesWithTag(SearchFilterTestTags.DATE_ERROR).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
          }
          compose.onNodeWithTag(SearchFilterTestTags.DATE_ERROR)
            .assertIsDisplayed()
            .assertTextEquals(context.getString(R.string.CollieSearch__date_range_invalid))
          compose.onNodeWithTag(SearchFilterTestTags.SHEET_APPLY_BUTTON).assertIsNotEnabled()
          saveScreenshot("06-after-beta-sheet-invalid-range")

          // Dismiss the invalid-range sheet without applying, then clear active filters via Clear chip.
          scenario.onActivity { activity ->
            val sheet = activity.supportFragmentManager.findFragmentByTag(BottomSheetUtil.STANDARD_BOTTOM_SHEET_FRAGMENT_TAG)
            if (sheet is SearchFilterBottomSheet) {
              sheet.dismissAllowingStateLoss()
            }
          }
          compose.waitUntil(15_000) {
            compose.onAllNodesWithTag(SearchFilterTestTags.DATE_ERROR).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
          }
          compose.onNodeWithTag(SearchFilterTestTags.CHIP_CLEAR).performClick()
          compose.waitUntil(15_000) {
            compose.onAllNodesWithTag(SearchFilterTestTags.CHIP_CLEAR).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
          }
          compose.onNodeWithTag(SearchFilterTestTags.CHIP_DATE).assertIsNotSelected()
        }
      }
    } finally {
      if (seededThreadId > 0) {
        SignalDatabase.threads.deleteConversations(setOf(seededThreadId), syncThreadDeletes = false)
      }
      SignalStore.labs.betterSearch = previousBetterSearch
      SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
    }
  }

  /** Regression test for #546: picking an author with no date range set crashed the app. */
  @Test
  fun pickingAnAuthorWithoutADateRangeAppliesTheAuthorFilter() {
    assumeTrue(CollieFlags.searchFilterChips)
    val previousBetterSearch = SignalStore.labs.betterSearch
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    val seededThreadId = seedConversation()
    // The rule names its contacts the same way for every test, so an earlier test leaves a second "Buddy #0" in the picker.
    val author = harness.others.single()
    SignalDatabase.recipients.setProfileName(author, ProfileName.fromParts("Avery", "Author"))
    val authorName = Recipient.live(author).refresh().get().getDisplayName(context)

    SignalStore.labs.betterSearch = true
    SignalStore.settings.isScreenSecurityEnabled = false

    try {
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        clearFlagSecure(scenario)

        val searchButtonDesc = context.getString(R.string.conversation_list_search_description)
        compose.waitUntil(15_000) {
          compose.onAllNodes(hasContentDescription(searchButtonDesc)).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithContentDescription(searchButtonDesc).performClick()
        compose.waitUntil(15_000) {
          compose.onAllNodesWithTag(SearchFilterTestTags.CHIP_FROM).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithTag(SearchFilterTestTags.CHIP_FROM).performClick()

        val authorRow = allOf(withId(R.id.name), withText(authorName), isDisplayed())
        compose.waitUntil(15_000) {
          waitForResumedActivity() is SingleContactSelectionActivity && runCatching { onView(authorRow).check { _, missing -> missing?.let { throw it } } }.isSuccess
        }
        saveScreenshot("07-author-picker")
        onView(authorRow).perform(click())

        val activeLabel = context.getString(R.string.CollieSearch__from_chip_active, authorName)
        compose.waitUntil(15_000) {
          compose.onAllNodesWithText(activeLabel).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithTag(SearchFilterTestTags.CHIP_FROM).assertIsSelected()
        compose.onNodeWithTag(SearchFilterTestTags.CHIP_DATE).assertIsNotSelected()
        hideKeyboard(scenario)
        saveScreenshot("08-author-filter-active")
      }
    } finally {
      if (seededThreadId > 0) {
        SignalDatabase.threads.deleteConversations(setOf(seededThreadId), syncThreadDeletes = false)
      }
      SignalStore.labs.betterSearch = previousBetterSearch
      SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
    }
  }

  private fun seedConversation(): Long {
    val sender = harness.others.single()
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(sender, false)
    val now = System.currentTimeMillis()
    SignalDatabase.messages.insertMessageInbox(
      IncomingMessage(
        type = MessageType.NORMAL,
        from = sender,
        groupId = null,
        body = "Trail meetup plans for next weekend",
        sentTimeMillis = now,
        receivedTimeMillis = now,
        serverTimeMillis = now,
        isUnidentified = true
      ),
      threadId
    )
    SignalDatabase.threads.update(threadId, false)
    return threadId
  }

  private fun clearFlagSecure(scenario: ActivityScenario<MainActivity>) {
    scenario.onActivity { activity ->
      activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
  }

  private fun hideKeyboard(scenario: ActivityScenario<MainActivity>) {
    scenario.onActivity { activity ->
      val imm = ServiceUtil.getInputMethodManager(activity)
      imm.hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
    }
    compose.waitForIdle()
  }

  private fun saveScreenshot(name: String) {
    compose.waitForIdle()
    val resumed = waitForResumedActivity()
    val frameCommitted = CountDownLatch(1)
    val callback = Runnable { frameCommitted.countDown() }
    val decor = resumed.window.decorView
    instrumentation.runOnMainSync {
      if (decor.isHardwareAccelerated) {
        decor.viewTreeObserver.registerFrameCommitCallback(callback)
        decor.postInvalidateOnAnimation()
      } else {
        frameCommitted.countDown()
      }
    }
    try {
      assertTrue("Screen did not submit a rendered frame for $name", frameCommitted.await(15, TimeUnit.SECONDS))
    } finally {
      instrumentation.runOnMainSync {
        val observer = decor.viewTreeObserver
        if (observer.isAlive) {
          observer.unregisterFrameCommitCallback(callback)
        }
      }
    }
    instrumentation.uiAutomation.waitForIdle(500, 5_000)
    val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot()) { "Could not capture $name" }
    try {
      val png = ByteArrayOutputStream()
      check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)) { "Could not encode $name screenshot" }
      val writer = SearchFilterScreenshotWriter(instrumentation.uiAutomation)
      val staged = writer.stage(png.toByteArray())
      try {
        writer.publish(staged, name)
      } finally {
        writer.remove(staged)
      }
    } finally {
      bitmap.recycle()
    }
  }

  private fun waitForResumedActivity(): Activity {
    var activity: Activity? = null
    compose.waitUntil(10_000) {
      instrumentation.runOnMainSync {
        activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull()
      }
      activity != null
    }
    return checkNotNull(activity)
  }
}

@RequiresApi(31)
private class SearchFilterScreenshotWriter(private val automation: UiAutomation) {
  data class Staged(val path: String, val digest: String)

  private val directory = "/sdcard/${Environment.DIRECTORY_DOWNLOADS}/search-filter-chips"

  fun stage(png: ByteArray): Staged {
    val staged = Staged(
      "$directory/.${UUID.randomUUID()}.part",
      MessageDigest.getInstance("SHA-256").digest(png).joinToString("") { "%02x".format(it) }
    )
    shell("mkdir -p $directory")
    try {
      val (stdout, stdin) = automation.executeShellCommandRw("dd of=${staged.path}")
      ParcelFileDescriptor.AutoCloseInputStream(stdout).use { output ->
        ParcelFileDescriptor.AutoCloseOutputStream(stdin).use { it.write(png) }
        output.readBytes()
      }
      verify(staged.path, staged.digest)
      return staged
    } catch (failure: Exception) {
      remove(staged)
      throw failure
    }
  }

  fun publish(staged: Staged, name: String) {
    val destination = "$directory/$name.png"
    shell("mv -f ${staged.path} $destination")
    verify(destination, staged.digest)
    check(shell("ls ${staged.path}").isEmpty()) { "Screenshot staging file was not published: ${staged.path}" }
  }

  fun remove(staged: Staged) {
    shell("rm -f ${staged.path}")
  }

  private fun verify(path: String, digest: String) {
    check(shell("sha256sum $path").substringBefore(' ') == digest) { "Screenshot bytes did not match at $path" }
  }

  private fun shell(command: String): String =
    ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { String(it.readBytes()).trim() }
}
