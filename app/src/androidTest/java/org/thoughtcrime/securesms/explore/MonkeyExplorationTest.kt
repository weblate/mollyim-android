/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.explore

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.TypedValue
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import io.mockk.MockKException
import io.mockk.coEvery
import io.mockk.every
import kotlinx.coroutines.flow.emptyFlow
import org.signal.core.util.billing.BillingResponseCode
import org.signal.core.util.billing.BillingPurchaseResult
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.thoughtcrime.securesms.util.ThemePalettes
import java.io.File
import java.util.Collections
import kotlin.random.Random
import org.signal.core.ui.R as CoreUiR

/**
 * Lets Android's `monkey` tap, type, swipe and go back through a registered Collie with chats in it, for a fixed time,
 * and checks the rules that must always hold:
 *
 * - Collie never crashes or stops responding (`monkey` reports both, and a crash also ends this test).
 * - Every screen that carries a palette carries the one chosen now, also after `monkey` changes it in Appearance.
 * - The database passes SQLite's integrity and reference checks afterwards.
 *
 * The server is the test fake, so nothing reaches Signal. Runs only when given a time limit, in the nightly run:
 *
 *   am instrument -w -e class org.thoughtcrime.securesms.explore.MonkeyExplorationTest -e monkeyMinutes 20 -e monkeySeed 7 ...
 *
 * The same seed gives `monkey` the same events, but screens load at different speeds, so a run can differ. The log
 * lists each round's seed and the screens it reached.
 */
@RunWith(AndroidJUnit4::class)
class MonkeyExplorationTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 5, createGroup = true)

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val arguments = InstrumentationRegistry.getArguments()
  private val visited = Collections.synchronizedSet(LinkedHashSet<String>())
  private val withoutPalette = Collections.synchronizedSet(LinkedHashSet<String>())
  private val fakeGaps = Collections.synchronizedSet(LinkedHashSet<String>())
  private val wrongPalette = Collections.synchronizedList(mutableListOf<String>())

  @Test
  fun monkeyKeepsCollieHealthy() {
    val minutes = arguments.getString("monkeyMinutes")?.toLongOrNull()
    assumeTrue("Runs only with -e monkeyMinutes, in the nightly run", minutes != null)
    val seed = arguments.getString("monkeySeed")?.toLongOrNull() ?: System.currentTimeMillis()
    val context = harness.context

    fillChats(Random(seed))
    behaveLikeTheWebsiteBuild()
    ignoreTestFakeGaps()
    ThemePalettes.setStoredId(context, PALETTE)
    harness.application.registerActivityLifecycleCallbacks(PaletteWatcher())

    val deadline = SystemClock.elapsedRealtime() + minutes!! * 60_000
    var round = 0
    // Not ActivityScenario: closing it waits for the app to go idle, which a screen with a running animation never does.
    context.startActivity(MainActivity.clearTop(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    try {
      while (SystemClock.elapsedRealtime() < deadline) {
        val roundSeed = seed * 1_000 + round++
        val output = shell("monkey -p ${context.packageName} -s $roundSeed $EVENT_MIX -v $EVENTS_PER_ROUND")
        Log.i(TAG, "Round $round, seed $roundSeed: ${output.lineSequence().lastOrNull { it.isNotBlank() }}")
        assertTrue("monkey didn't run in round $round:\n${output.takeLast(3000)}", "Events injected: " in output)
        assertTrue("monkey found a crash or a frozen screen in round $round (seed $roundSeed):\n${output.takeLast(6000)}", "// CRASH" !in output && "// NOT RESPONDING" !in output)
        assertTrue("Wrong palette in round $round (seed $roundSeed): $wrongPalette", wrongPalette.isEmpty())
        // monkey can leave the app, for example through a share sheet. Only then start again from the chat list.
        if (resumedActivities() == 0) shell("am start -W -n ${context.packageName}/${MainActivity::class.java.name}")
      }
    } finally {
      instrumentation.runOnMainSync { Stage.entries.flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }.forEach(Activity::finish) }
    }

    val report = "Seed $seed, $round rounds of $EVENTS_PER_ROUND events. Screens and parts of screens reached (${visited.size}): ${visited.joinToString()}\n" +
      "Screens without a palette (allowed, for review): ${withoutPalette.joinToString()}\n" +
      "Not tested, the test fake has no answer for: ${fakeGaps.joinToString()}"
    Log.i(TAG, report)
    context.getExternalFilesDir(null)?.let { File(it, "monkey-exploration.txt").writeText(report) }

    val db = SignalDatabase.rawDatabase
    db.rawQuery("PRAGMA integrity_check", null).use { it.moveToFirst(); assertEquals("ok", it.getString(0)) }
    db.rawQuery("PRAGMA foreign_key_check", null).use { assertEquals("Broken references after exploring", 0, it.count) }
  }

  /** The website build, which this test installs, has no Google Play billing. The test fake has no answers at all. */
  private fun behaveLikeTheWebsiteBuild() {
    val billing = AppDependencies.billingApi
    coEvery { billing.getApiAvailability() } returns BillingResponseCode.FEATURE_NOT_SUPPORTED
    coEvery { billing.queryProduct() } returns null
    coEvery { billing.queryPurchases() } returns BillingPurchaseResult.None
    coEvery { billing.launchBillingFlow(any()) } returns Unit
    every { billing.getBillingPurchaseResults() } returns emptyFlow()
  }

  /**
   * Some server APIs are strict test fakes that fail any call nobody set up. A screen that reaches one can't be tested
   * here, but that is not a bug in Collie, so it is listed in the report instead of ending the run. Any other crash
   * still ends it.
   */
  private fun ignoreTestFakeGaps() {
    val crash = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
      val gap = generateSequence(error) { it.cause }.firstOrNull { it is MockKException }
      if (gap != null) {
        Log.w(TAG, "Test fake without an answer: ${gap.message}")
        fakeGaps += gap.message.orEmpty().substringBefore(" among")
      } else {
        crash?.uncaughtException(thread, error)
      }
    }
  }

  /** Gives `monkey` chats to open: one-to-one chats and a group, with read and unread messages. */
  private fun fillChats(random: Random) {
    val chats = harness.others.map { Recipient.resolved(it) } + listOfNotNull(harness.group?.recipientId?.let { Recipient.resolved(it) })
    var time = System.currentTimeMillis() - 86_400_000
    for (chat in chats) {
      val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(chat)
      repeat(random.nextInt(5, 30)) { i ->
        time += random.nextLong(1_000, 600_000)
        val message = IncomingMessage(
          type = MessageType.NORMAL,
          from = if (chat.isGroup) harness.others[i % 2] else chat.id,
          groupId = chat.groupId.orElse(null),
          body = WORDS.shuffled(random).take(random.nextInt(1, 25)).joinToString(" "),
          sentTimeMillis = time,
          serverTimeMillis = time,
          receivedTimeMillis = time
        )
        SignalDatabase.messages.insertMessageInbox(message, threadId)
      }
    }
  }

  private fun resumedActivities(): Int {
    var count = 0
    instrumentation.runOnMainSync { count = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).size }
    return count
  }

  private fun shell(command: String): String {
    val output = instrumentation.uiAutomation.executeShellCommand(command)
    return ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes().decodeToString() }
  }

  private inner class PaletteWatcher : Application.ActivityLifecycleCallbacks {
    override fun onActivityResumed(activity: Activity) {
      val name = activity.javaClass.name
      visited += name
      val value = TypedValue()
      val palette = if (activity.theme.resolveAttribute(CoreUiR.attr.collie_palette, value, true)) value.string?.toString() else null
      val chosen = ThemePalettes.selectedId(activity)
      when {
        palette == null -> withoutPalette += name
        palette != chosen -> wrongPalette += "$name has $palette, chosen is $chosen"
      }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
      (activity as? FragmentActivity)?.supportFragmentManager?.registerFragmentLifecycleCallbacks(
        object : FragmentManager.FragmentLifecycleCallbacks() {
          override fun onFragmentResumed(manager: FragmentManager, fragment: Fragment) {
            visited += fragment.javaClass.name
          }
        },
        true
      )
    }
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
  }

  private companion object {
    val TAG = Log.tag(MonkeyExplorationTest::class)
    const val PALETTE = "teal_vibrant"
    const val EVENTS_PER_ROUND = 400

    /**
     * monkey refuses weights that don't add up to 100. Mostly taps, some swipes and the back key. No system keys or other
     * apps. No rotation: on the hosted emulator's software graphics, rebuilding the chat list after a rotation can take
     * longer than Android's 5 second limit, which would report a frozen screen every night. No pinches: Android 15's input
     * dispatcher aborts the whole system on some of monkey's two-finger events ("Split motion event has mismatching
     * downTime").
     */
    const val EVENT_MIX = "--throttle 150 --pct-touch 73 --pct-motion 15 --pct-majornav 12 --pct-pinchzoom 0 --pct-rotation 0 " +
      "--pct-nav 0 --pct-syskeys 0 --pct-appswitch 0 --pct-trackball 0 --pct-flip 0 --pct-anyevent 0 --pct-permission 0"
    val WORDS = "collie herds the sheep across a green hill while rain falls and the farmer whistles https://example.org 🐕 ok yes no".split(" ")
  }
}
