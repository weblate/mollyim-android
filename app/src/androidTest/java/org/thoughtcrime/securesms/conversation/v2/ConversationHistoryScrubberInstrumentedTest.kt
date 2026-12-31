/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.v2

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.widget.TextView
import androidx.core.view.children
import androidx.core.view.descendants
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.conversation.ConversationIntents
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ConversationHistoryScrubberInstrumentedTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 1, networkEnabled = false)

  private val instrumentation = InstrumentationRegistry.getInstrumentation()

  @Test
  fun draggingTowardOlderDatesLoadsAnOlderPage() {
    assumeTrue("Requires TrailBlazer Beta conversationHistoryScrubber", CollieFlags.conversationHistoryScrubber)
    val recipientId = harness.others.single()
    SignalDatabase.recipients.setProfileSharing(recipientId, true)
    val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(recipientId))
    val firstDay = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(MESSAGE_COUNT.toLong())
    val day = TimeUnit.DAYS.toMillis(1)
    fun insert(index: Int) {
      val date = firstDay + day * index
      val body = if (index % 2 == 0) "History message $index" else "History message $index\nA second line"
      val message = IncomingMessage(
        type = MessageType.NORMAL,
        from = recipientId,
        sentTimeMillis = date,
        serverTimeMillis = date,
        receivedTimeMillis = date,
        body = body
      )
      SignalDatabase.messages.insertMessageInbox(message, threadId).get()
    }
    repeat(49, ::insert)
    SignalDatabase.threads.setRead(threadId)

    val capture = InstrumentationRegistry.getArguments().getString("scrubberCapture") == "true"
    val proof = InstrumentationRegistry.getArguments().getString("historyScrubberProof") == "true"
    val disableScreenSecurity = capture || proof
    val preferences = SignalStore.settings
    val previousScreenSecurity = preferences.isScreenSecurityEnabled
    var activity: MainActivity? = null

    try {
      if (disableScreenSecurity) preferences.isScreenSecurityEnabled = false
      val intent = ConversationIntents.createBuilderSync(harness.context, recipientId, threadId)
        .build().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      harness.context.startActivity(intent)

      val views = await("scrubber and newest messages") {
        val current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
          .filterIsInstance<MainActivity>().singleOrNull() ?: return@await null
        activity = current
        val list = current.findViewById<RecyclerView>(R.id.conversation_item_recycler) ?: return@await null
        val layout = list.layoutManager as? LinearLayoutManager ?: return@await null
        val frame = current.findViewById<ViewGroup>(R.id.conversation_item_recycler_frame) ?: return@await null
        val scrubber = frame.children.filterIsInstance<ConversationHistoryScrubber>().singleOrNull() ?: return@await null
        if (scrubber.height == 0 || layout.findViewByPosition(0) == null) return@await null
        if (capture) current.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        Views(current, frame, list, scrubber)
      }

      instrumentation.runOnMainSync {
        assertTrue("A 49-message conversation must not show a scrubber", !views.scrubber.isEnabled)
      }
      insert(49)
      await("scrubber to enable at 50 messages") { Unit.takeIf { views.scrubber.isEnabled } }
      for (index in 50 until MESSAGE_COUNT) {
        insert(index)
      }
      val newest = firstDay + day * (MESSAGE_COUNT - 1)
      await("range to include new messages") { Unit.takeIf { views.scrubber.timestampRange == firstDay..newest } }
      var committedTimestamp: Long? = null
      instrumentation.runOnMainSync {
        val commit = views.scrubber.onCommitTimestamp
        views.scrubber.onCommitTimestamp = { timestamp ->
          committedTimestamp = timestamp
          commit?.invoke(timestamp)
        }
      }

      instrumentation.runOnMainSync {
        val scrubber = views.scrubber
        scrubber.alpha = 1f
        val insets = requireNotNull(ViewCompat.getRootWindowInsets(scrubber)).getInsets(WindowInsetsCompat.Type.systemGestures())
        val at = IntArray(2)
        scrubber.getLocationInWindow(at)
        var cancels = 0
        val onCancel = scrubber.onCancelScrub
        scrubber.onCancelScrub = {
          cancels++
          onCancel?.invoke()
        }
        for (rtl in listOf(true, false)) {
          scrubber.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
          val x = scrubber.thumbCenterX() + at[0]
          assertTrue(x >= insets.left && x < scrubber.rootView.width - insets.right)
          val time = SystemClock.uptimeMillis()
          val y = scrubber.thumbCenterY()
          val before = cancels
          fun route(action: Int, x: Float, y: Float) {
            val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, x, y, 0)
            try {
              views.frame.dispatchTouchEvent(event)
            } finally {
              event.recycle()
            }
          }
          val backInset = if (rtl) insets.left else insets.right
          if (backInset > 0) {
            val edge = if (rtl) 1f else scrubber.width - 1f
            route(MotionEvent.ACTION_DOWN, edge, y)
            route(MotionEvent.ACTION_CANCEL, edge, y)
            assertEquals(before, cancels)
          }
          route(MotionEvent.ACTION_DOWN, scrubber.thumbCenterX(), y)
          route(MotionEvent.ACTION_MOVE, scrubber.thumbCenterX(), scrubber.height / 2f)
          route(MotionEvent.ACTION_CANCEL, scrubber.thumbCenterX(), scrubber.height / 2f)
          assertEquals(before + 1, cancels)
          assertEquals(null, committedTimestamp)
        }
        scrubber.onCancelScrub = onCancel
      }

      val downTime = startDragToOldest(views)
      insert(-1)
      await("older message to refresh the live range during the drag") {
        Unit.takeIf { views.scrubber.timestampRange == (firstDay - day)..newest }
      }
      val firstLabel = await("localized date pill during first drag") {
        views.scrubber.lastDrawnLabel?.takeIf { it.isNotBlank() }
      }
      assertFalse("Date pill must be localized, not raw ISO-8601: $firstLabel", ISO_DATE_REGEX.matches(firstLabel))
      if (proof) {
        captureProof(views.activity, "00-history-scrubber-oldest.png")
      }
      capturePause(capture, "dragging")

      finishDrag(views, downTime)
      assertEquals(firstDay, committedTimestamp ?: error("No timestamp selected"))
      await("oldest portion of the history to load") {
        views.list.descendants.filterIsInstance<TextView>().firstOrNull { text ->
          val messageNumber = text.text.toString().substringBefore('\n').removePrefix("History message ").toIntOrNull()
          text.isShown && messageNumber != null && messageNumber in 0..24
        }
      }
      val scrollToBottom = await("scroll-to-bottom button and scrubber clearance") {
        val button = views.activity.findViewById<View>(R.id.scroll_to_bottom) ?: return@await null
        if (!button.isShown || button.height <= 0 || views.frame.bottom <= 0) return@await null
        val minInset = views.frame.bottom - button.top
        if (views.scrubber.bottomInsetPx < minInset) return@await null
        button
      }
      capturePause(capture, "older-page")

      insert(-2)
      await("older message to refresh the range after the drag") {
        Unit.takeIf { views.scrubber.timestampRange == (firstDay - 2 * day)..newest }
      }
      instrumentation.runOnMainSync { views.scrubber.layoutDirection = View.LAYOUT_DIRECTION_RTL }
      val secondDownTime = startDragToOldest(views)
      val localizedY = dragToFraction(views, secondDownTime, 0.90f)
      val localizedLabel = await("localized date pill above scroll-to-bottom FAB") {
        views.scrubber.lastDrawnLabel?.takeIf {
          it.isNotBlank() && kotlin.math.abs(views.scrubber.thumbBounds.centerY() - localizedY) <= 4f
        }
      }
      assertFalse("Date pill must be localized, not raw ISO-8601: $localizedLabel", ISO_DATE_REGEX.matches(localizedLabel))
      assertThumbAboveScrollToBottom(views, scrollToBottom)
      if (proof) {
        captureProof(views.activity, "01-history-scrubber-localized-date-pill.png")
      }

      moveDrag(views, secondDownTime, views.scrubber.height.toFloat())
      await("clamped bottom date pill above scroll-to-bottom FAB") {
        Unit.takeIf { views.scrubber.thumbBounds.bottom >= views.scrubber.trackBottom() - 1f }
      }
      assertThumbAboveScrollToBottom(views, scrollToBottom)
      if (proof) {
        captureProof(views.activity, "02-history-scrubber-fab-clearance.png")
      }

      moveDrag(views, secondDownTime, 21f * views.scrubber.resources.displayMetrics.density)
      finishDrag(views, secondDownTime)
      assertEquals(firstDay - 2 * day, committedTimestamp ?: error("No timestamp selected"))
      assertTrue(localizedY > 0f)

      instrumentation.runOnMainSync {
        assertTrue(views.activity.findViewById<View>(R.id.emoji_toggle).performClick())
      }
      await("media keyboard to suppress history scrubbing") {
        Unit.takeIf { views.scrubber.keyboardVisible && !views.scrubber.isEnabled && views.scrubber.alpha == 0f }
      }
    } finally {
      instrumentation.runOnMainSync { activity?.finish() }
      preferences.isScreenSecurityEnabled = previousScreenSecurity
      SignalStore.blockUntilAllWritesFinished()
    }
  }

  private fun startDragToOldest(views: Views): Long {
    val downTime = SystemClock.uptimeMillis()
    instrumentation.runOnMainSync {
      val scrubber = views.scrubber
      val density = scrubber.resources.displayMetrics.density
      scrubber.updateFromScroll()
      scrubber.animate().cancel()
      scrubber.alpha = 1f
      val thumbY = scrubber.thumbCenterY()
      dispatch(scrubber, downTime, MotionEvent.ACTION_DOWN, thumbY)
      dispatch(scrubber, downTime, MotionEvent.ACTION_MOVE, 21f * density)
    }
    return downTime
  }

  private fun dragToFraction(views: Views, downTime: Long, fraction: Float): Float {
    var targetY = 0f
    instrumentation.runOnMainSync {
      val scrubber = views.scrubber
      val thumbHeight = 42f * scrubber.resources.displayMetrics.density
      val usableSpan = maxOf(0f, scrubber.trackBottom() - scrubber.trackTop() - thumbHeight)
      targetY = scrubber.trackTop() + thumbHeight / 2f + fraction.coerceIn(0f, 1f) * usableSpan
      dispatch(scrubber, downTime, MotionEvent.ACTION_MOVE, targetY)
    }
    return targetY
  }

  private fun moveDrag(views: Views, downTime: Long, y: Float) {
    instrumentation.runOnMainSync {
      dispatch(views.scrubber, downTime, MotionEvent.ACTION_MOVE, y)
    }
  }

  private fun assertThumbAboveScrollToBottom(views: Views, scrollToBottom: View) {
    instrumentation.runOnMainSync {
      val scrubberLocation = IntArray(2)
      val buttonLocation = IntArray(2)
      views.scrubber.getLocationOnScreen(scrubberLocation)
      scrollToBottom.getLocationOnScreen(buttonLocation)
      val buttonTopInScrubber = (buttonLocation[1] - scrubberLocation[1]).toFloat()
      assertTrue(
        "Scrubber thumb bottom (${views.scrubber.thumbBounds.bottom}) must stay above scroll-to-bottom FAB top ($buttonTopInScrubber)",
        views.scrubber.thumbBounds.bottom < buttonTopInScrubber
      )
    }
  }

  private fun captureProof(activity: MainActivity, name: String) {
    instrumentation.waitForIdleSync()
    var hadSecureFlag = false
    val frameCommitted = CountDownLatch(1)
    instrumentation.runOnMainSync {
      hadSecureFlag = (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
      if (hadSecureFlag) {
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
      }
      val decorView = activity.window.decorView
      assertTrue("Proof capture requires an attached hardware-rendered window", decorView.isAttachedToWindow && decorView.isHardwareAccelerated)
      decorView.viewTreeObserver.registerFrameCommitCallback { frameCommitted.countDown() }
      decorView.invalidate()
    }
    try {
      assertTrue("Frame must commit before proof capture", frameCommitted.await(5, TimeUnit.SECONDS))
      val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "Failed to capture screenshot $name" }
      try {
        var visible = 0
        for (y in 0 until bitmap.height step 8) {
          for (x in 0 until bitmap.width step 8) {
            if (bitmap.getPixel(x, y) != Color.BLACK) visible++
          }
        }
        assertTrue("Screenshot $name must contain visible app content", visible > 100)
        val additionalOutput = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
        val outputParents = listOfNotNull(harness.context.getExternalFilesDir(null), additionalOutput).distinct()
        assertTrue("No output directory available for proof screenshots", outputParents.isNotEmpty())
        for (parent in outputParents) {
          val dir = File(parent, PROOF_DIR_NAME)
          assertTrue("Could not create proof directory ${dir.absolutePath}", dir.isDirectory || dir.mkdirs())
          File(dir, name).outputStream().use { out ->
            assertTrue("Failed to write $name", bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
          }
        }
      } finally {
        bitmap.recycle()
      }
    } finally {
      if (hadSecureFlag) {
        instrumentation.runOnMainSync {
          activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
      }
    }
  }

  private fun finishDrag(views: Views, downTime: Long) {
    instrumentation.runOnMainSync {
      val scrubber = views.scrubber
      dispatch(scrubber, downTime, MotionEvent.ACTION_UP, 21f * scrubber.resources.displayMetrics.density)
    }
  }

  private fun dispatch(view: ConversationHistoryScrubber, downTime: Long, action: Int, y: Float) {
    val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, view.thumbCenterX(), y, 0)
    try {
      assertTrue("The scrubber must handle the gesture", view.dispatchTouchEvent(event))
    } finally {
      event.recycle()
    }
  }

  private fun <T : Any> await(description: String, read: () -> T?): T {
    val deadline = SystemClock.uptimeMillis() + 20_000
    while (SystemClock.uptimeMillis() < deadline) {
      var result: T? = null
      instrumentation.runOnMainSync { result = read() }
      result?.let { return it }
      SystemClock.sleep(100)
    }
    error("Timed out waiting for $description")
  }

  private fun capturePause(capture: Boolean, state: String) {
    if (capture) {
      println("SCRUBBER_CAPTURE_READY state=$state holdSeconds=25")
      TimeUnit.SECONDS.sleep(25)
    }
  }

  private data class Views(
    val activity: MainActivity,
    val frame: ViewGroup,
    val list: RecyclerView,
    val scrubber: ConversationHistoryScrubber
  )

  companion object {
    private const val MESSAGE_COUNT = 120
    private const val PROOF_DIR_NAME = "history-scrubber-proof"
    private val ISO_DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
  }
}
