package org.thoughtcrime.securesms.conversation.v2

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Insets
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.testutil.EmptyLogger
import org.thoughtcrime.securesms.util.DateUtils
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ConversationHistoryScrubberTest {

  private lateinit var originalLocale: Locale

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
    originalLocale = Locale.getDefault()
    Locale.setDefault(Locale.US)
  }

  @After
  fun tearDown() {
    Locale.setDefault(originalLocale)
  }

  @Test
  fun defaultDatePillUsesLocalizedConversationDateFormat() {
    val zone = ZoneId.systemDefault()
    val todayDate = LocalDate.now(zone)
    val today = todayDate.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    val yesterday = todayDate.minusDays(1).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    val withinSixMonths = todayDate.minusDays(14).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    val olderYear = todayDate.minusDays(400).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    SystemClock.setCurrentTimeMillis(today)

    val scrubber = createScrubber(width = 360, height = 600, range = olderYear..today)

    val isoDateRegex = Regex("^\\d{4}-\\d{2}-\\d{2}$")

    val todayLabel = scrubber.formatDate(today)
    val yesterdayLabel = scrubber.formatDate(yesterday)
    val sameYearLabel = scrubber.formatDate(withinSixMonths)
    val olderYearLabel = scrubber.formatDate(olderYear)

    assertEquals("Today", todayLabel)
    assertEquals("Yesterday", yesterdayLabel)
    assertEquals(DateUtils.formatDateWithDayOfWeek(Locale.US, withinSixMonths), sameYearLabel)
    assertEquals(DateUtils.formatDateWithYear(Locale.US, olderYear), olderYearLabel)

    listOf(todayLabel, yesterdayLabel, sameYearLabel, olderYearLabel).forEach { label ->
      assertFalse("Expected localized label, not raw ISO date: $label", isoDateRegex.matches(label))
    }

    val downTime = SystemClock.uptimeMillis()
    val thumbY = scrubber.thumbCenterY()
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_DOWN, scrubber.width - 4f, thumbY))
    draw(scrubber)
    assertEquals("Today", scrubber.lastDrawnLabel)

    val topY = 21f * scrubber.resources.displayMetrics.density
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_MOVE, scrubber.width - 4f, topY))
    draw(scrubber)
    assertEquals(olderYearLabel, scrubber.lastDrawnLabel)

    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_CANCEL, scrubber.width - 4f, topY))
  }

  @Test
  fun injectedFormatDateControlsRenderedPillLabel() {
    val scrubber = createScrubber(width = 360, height = 600, range = 1_000L..9_000L)
    scrubber.formatDate = { ts -> "Custom-$ts" }

    val downTime = SystemClock.uptimeMillis()
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_DOWN, scrubber.width - 4f, scrubber.thumbCenterY()))
    draw(scrubber)

    assertEquals("Custom-9000", scrubber.lastDrawnLabel)
    dispatchTouch(scrubber, downTime, MotionEvent.ACTION_CANCEL, scrubber.width - 4f, scrubber.thumbCenterY())
  }

  @Test
  fun bottomInsetKeepsThumbAboveFabZoneAndDoesNotInterceptTouchesBelowTrackBottom() {
    val scrubber = createScrubber(width = 360, height = 600, range = 10_000L..20_000L)
    scrubber.bottomInsetPx = -50
    assertEquals(0, scrubber.bottomInsetPx)

    val inset = 120
    scrubber.bottomInsetPx = inset
    assertEquals(inset, scrubber.bottomInsetPx)

    draw(scrubber)
    val expectedTrackBottom = 600f - inset
    assertEquals(expectedTrackBottom, scrubber.trackBottom(), 0.01f)
    assertEquals(expectedTrackBottom, scrubber.thumbBounds.bottom, 0.01f)
    assertTrue("Thumb must stay above reserved bottom zone", scrubber.thumbBounds.bottom <= expectedTrackBottom)

    var committed: Long? = null
    scrubber.onCommitTimestamp = { committed = it }

    val downTime = SystemClock.uptimeMillis()
    // 1px inside the reserved bottom FAB zone: previously within 24dp of thumbCenter, must now be ignored.
    assertFalse(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_DOWN, scrubber.width - 4f, expectedTrackBottom + 1f))
    // Deep inside the reserved bottom FAB zone.
    assertFalse(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_DOWN, scrubber.width - 4f, expectedTrackBottom + 60f))
    assertEquals(null, committed)
  }

  @Test
  fun draggingAcrossInsetTrackMapsEndpointsAndMidpointAccurately() {
    val scrubber = createScrubber(width = 360, height = 600, range = 10_000L..20_000L)
    val density = scrubber.resources.displayMetrics.density
    val thumbHeight = 42f * density
    scrubber.bottomInsetPx = 120

    val trackBottom = scrubber.trackBottom()
    val topY = thumbHeight / 2f
    val bottomY = trackBottom - thumbHeight / 2f
    val midY = (topY + bottomY) / 2f

    var committed: Long? = null
    scrubber.onCommitTimestamp = { committed = it }

    // Drag from bottom (fraction 1.0) to top (fraction 0.0).
    var downTime = SystemClock.uptimeMillis()
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_DOWN, scrubber.width - 4f, bottomY))
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_MOVE, scrubber.width - 4f, topY))
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_UP, scrubber.width - 4f, topY))
    assertEquals(10_000L, committed)

    // Drag from top (fraction 0.0) to midpoint (fraction 0.5).
    downTime += 100
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_DOWN, scrubber.width - 4f, topY))
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_MOVE, scrubber.width - 4f, midY))
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_UP, scrubber.width - 4f, midY))
    assertEquals(15_000L, committed)

    // Drag from midpoint to bottom of inset track (fraction 1.0) and verify thumb stays above trackBottom.
    downTime += 100
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_DOWN, scrubber.width - 4f, midY))
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_MOVE, scrubber.width - 4f, bottomY))
    draw(scrubber)
    assertTrue(scrubber.thumbBounds.bottom <= trackBottom + 0.01f)
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_UP, scrubber.width - 4f, bottomY))
    assertEquals(20_000L, committed)
  }

  @Test
  fun dateBubbleClampsLeadingEdgeOnNarrowScreens() {
    val scrubber = createScrubber(width = 120, height = 400, range = 1_000L..9_000L)
    val density = scrubber.resources.displayMetrics.density
    scrubber.formatDate = { "Wednesday, September 30, 2026 (Localized Long Date)" }

    val downTime = SystemClock.uptimeMillis()
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_DOWN, scrubber.width - 4f, scrubber.thumbCenterY()))
    draw(scrubber)

    val bubble = scrubber.bubbleBounds
    assertTrue("Bubble left (${bubble.left}) must be >= 8dp (${8f * density})", bubble.left >= 8f * density)
    assertTrue("Bubble right (${bubble.right}) must stay clear of thumb (${scrubber.width - 18f * density})", bubble.right <= scrubber.width - 18f * density + 0.01f)

    dispatchTouch(scrubber, downTime, MotionEvent.ACTION_CANCEL, scrubber.width - 4f, scrubber.thumbCenterY())
  }

  @Test
  fun degenerateTrackWithLargeBottomInsetSkipsDrawingAndRejectsDrag() {
    val scrubber = createScrubber(width = 360, height = 200, range = 10_000L..20_000L)
    scrubber.bottomInsetPx = 180 // height - bottomInsetPx (20) < thumbHeight (42)

    val downTime = SystemClock.uptimeMillis()
    assertFalse(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_DOWN, scrubber.width - 4f, 10f))
    draw(scrubber)
    assertNull(scrubber.lastDrawnLabel)

    scrubber.bottomInsetPx = 200 // reservedTop == 0
    assertFalse(dispatchTouch(scrubber, downTime + 100, MotionEvent.ACTION_DOWN, scrubber.width - 4f, 0f))
    draw(scrubber)
    assertNull(scrubber.lastDrawnLabel)
  }

  @Test
  fun changingBottomInsetDuringActiveDragCancelsScrubAndKeepsNewClearance() {
    val scrubber = createScrubber(width = 360, height = 600, range = 10_000L..20_000L)
    scrubber.bottomInsetPx = 73

    var cancelCount = 0
    var committed: Long? = null
    scrubber.onCancelScrub = { cancelCount++ }
    scrubber.onCommitTimestamp = { committed = it }

    val downTime = SystemClock.uptimeMillis()
    val startY = scrubber.thumbCenterY()
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_DOWN, scrubber.width - 4f, startY))
    assertTrue(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_MOVE, scrubber.width - 4f, 263.5f))

    // Raising clearance mid-drag must cancel the active scrub instead of committing against a shifted track.
    scrubber.bottomInsetPx = 134
    assertEquals(134, scrubber.bottomInsetPx)
    assertEquals(1, cancelCount)
    draw(scrubber)
    assertNull(scrubber.lastDrawnLabel)

    assertFalse(dispatchTouch(scrubber, downTime, MotionEvent.ACTION_UP, scrubber.width - 4f, 263.5f))
    assertNull(committed)

    // Subsequent gesture uses the updated clearance.
    val nextDownTime = downTime + 100
    val newBottomY = scrubber.trackBottom() - 21f * scrubber.resources.displayMetrics.density
    assertTrue(dispatchTouch(scrubber, nextDownTime, MotionEvent.ACTION_DOWN, scrubber.width - 4f, scrubber.thumbCenterY()))
    assertTrue(dispatchTouch(scrubber, nextDownTime, MotionEvent.ACTION_MOVE, scrubber.width - 4f, newBottomY / 2f))
    assertTrue(dispatchTouch(scrubber, nextDownTime, MotionEvent.ACTION_UP, scrubber.width - 4f, newBottomY))
    assertEquals(20_000L, committed)
  }

  @Test
  fun backEdgesStayFreeAndTheThumbMirrorsWithLayout() {
    val scrubber = createScrubber(360, 600, 1_000L..9_000L)
    val insets = WindowInsets.Builder().setInsets(WindowInsets.Type.systemGestures(), Insets.of(20, 0, 30, 0)).build()
    scrubber.dispatchApplyWindowInsets(insets)
    val time = SystemClock.uptimeMillis()
    val y = scrubber.thumbCenterY()
    for (rtl in listOf(false, true)) {
      scrubber.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
      draw(scrubber)
      val thumb = scrubber.thumbBounds
      assertTrue(thumb.left >= 20f && thumb.right <= 330f)
      assertEquals(rtl, thumb.centerX() < 180f)
      assertFalse(dispatchTouch(scrubber, time, MotionEvent.ACTION_DOWN, 19f, y))
      assertFalse(dispatchTouch(scrubber, time, MotionEvent.ACTION_DOWN, 330f, y))
      assertTrue(dispatchTouch(scrubber, time, MotionEvent.ACTION_DOWN, thumb.centerX(), y))
      draw(scrubber)
      assertTrue(if (rtl) scrubber.bubbleBounds.left > thumb.right else scrubber.bubbleBounds.right < thumb.left)
      assertTrue(dispatchTouch(scrubber, time, MotionEvent.ACTION_CANCEL, thumb.centerX(), y))
    }
  }

  @Test
  fun losingHistoryDuringDragCancelsWithoutSeeking() {
    val scrubber = createScrubber(360, 600, 1_000L..9_000L)
    val time = SystemClock.uptimeMillis()
    var cancels = 0
    scrubber.onCancelScrub = { cancels++ }
    scrubber.onCommitTimestamp = { error("Stale seek") }
    assertTrue(dispatchTouch(scrubber, time, MotionEvent.ACTION_DOWN, 356f, scrubber.thumbCenterY()))
    scrubber.attachTo(mockk<RecyclerView>(relaxed = true), null)
    assertFalse(scrubber.isEnabled)
    assertEquals(1, cancels)
    assertFalse(dispatchTouch(scrubber, time, MotionEvent.ACTION_UP, 356f, 20f))
  }

  @Test
  fun historyThatFitsTheViewportDoesNotInterceptMessages() {
    val scrubber = createScrubber(360, 600, 1_000L..9_000L, scrollRange = 100, scrollExtent = 100)
    assertFalse(dispatchTouch(scrubber, 0, MotionEvent.ACTION_DOWN, 356f, scrubber.thumbCenterY()))
    assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, scrubber.importantForAccessibility)
  }

  @Test
  fun accessibilityCanSeekWithoutDragging() {
    val scrubber = createScrubber(360, 600, 1_000L..9_000L)
    val commits = mutableListOf<Long>()
    scrubber.onCommitTimestamp = { commits.add(it) }
    val node = scrubber.createAccessibilityNodeInfo()
    val bounds = Rect().also { node.getBoundsInScreen(it) }
    val targetSize = 48f * scrubber.resources.displayMetrics.density
    assertEquals(targetSize, bounds.width().toFloat(), 1f)
    assertEquals(targetSize, bounds.height().toFloat(), 1f)
    assertTrue(node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS))
    assertFalse(node.isClickable)
    assertFalse(scrubber.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
    assertFalse(scrubber.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, Bundle()))
    val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 50f) }
    assertTrue(scrubber.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args))
    assertEquals(listOf(5_000L), commits)
  }

  @Test
  fun accessibilityStepsFollowTheListWhenMostMessagesAreRecent() {
    // At the halfway point in the list, the visible date is already 95% through the history.
    val dates = listOf(0L) + (901L..1_000L)
    val range = dates.first()..dates.last()
    val scrubber = createScrubber(360, 600, range)
    var offset = 5_000
    val list = mockk<RecyclerView>(relaxed = true) {
      every { computeVerticalScrollRange() } returns 10_600
      every { computeVerticalScrollExtent() } returns 600
      every { computeVerticalScrollOffset() } answers { offset }
      every { canScrollVertically(1) } answers { offset < 10_000 }
      every { canScrollVertically(-1) } answers { offset > 0 }
      every { scrollBy(0, any()) } answers { offset += secondArg<Int>() }
    }
    scrubber.attachTo(list, range)
    scrubber.onCommitTimestamp = { time -> offset = dates.indexOfLast { it <= time } * 100 }

    assertTrue(scrubber.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
    scrubber.updateFromScroll()
    assertTrue("Forward must move toward newer messages", offset > 5_000)
    val afterForward = offset
    assertTrue(scrubber.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null))
    scrubber.updateFromScroll()
    assertTrue("Backward must move toward older messages", offset < afterForward)

    val forward = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD
    val backward = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD
    for ((edge, unavailable, available) in listOf(Triple(0, backward, forward), Triple(10_000, forward, backward))) {
      offset = edge
      scrubber.updateFromScroll()
      val actions = scrubber.createAccessibilityNodeInfo().actionList
      assertTrue(available in actions)
      assertFalse(unavailable in actions)
      assertFalse(scrubber.performAccessibilityAction(unavailable.id, null))
      assertEquals(edge, offset)
    }
  }

  @Test
  fun keyboardOrResizeDuringDragDiscardsTheOldRelease() {
    val scrubber = createScrubber(360, 600, 1_000L..9_000L)
    val time = SystemClock.uptimeMillis()
    var cancellations = 0
    scrubber.onCancelScrub = { cancellations++ }
    scrubber.onCommitTimestamp = { error("Gesture no longer has a valid track") }
    for (keyboard in listOf(true, false)) {
      scrubber.alpha = 1f
      assertTrue(dispatchTouch(scrubber, time, MotionEvent.ACTION_DOWN, 356f, scrubber.thumbCenterY()))
      assertTrue(dispatchTouch(scrubber, time, MotionEvent.ACTION_MOVE, 356f, 260f))
      if (keyboard) {
        scrubber.keyboardVisible = true
        scrubber.updateFromScroll()
        assertFalse(scrubber.isEnabled)
        assertFalse(scrubber.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
        assertEquals(0f, scrubber.alpha, 0f)
        scrubber.keyboardVisible = false
      } else {
        scrubber.layout(0, 0, 360, 400)
      }
      assertFalse(dispatchTouch(scrubber, time, MotionEvent.ACTION_UP, 356f, 260f))
      assertTrue(scrubber.isEnabled)
    }
    assertEquals(2, cancellations)
  }

  @Test
  fun tapAndCancelledDragNeverSeekAndTheNextDragSeeksOnce() {
    val scrubber = createScrubber(360, 600, 1_000L..9_000L)
    val commits = mutableListOf<Long>()
    scrubber.onCommitTimestamp = { commits.add(it) }
    val time = SystemClock.uptimeMillis()
    val start = scrubber.thumbCenterY() - 10f
    assertTrue(dispatchTouch(scrubber, time, MotionEvent.ACTION_DOWN, 350f, start))
    assertTrue(dispatchTouch(scrubber, time, MotionEvent.ACTION_UP, 350f, start))
    assertTrue(dispatchTouch(scrubber, time, MotionEvent.ACTION_DOWN, 350f, start))
    assertTrue(dispatchTouch(scrubber, time, MotionEvent.ACTION_MOVE, 350f, 200f))
    assertTrue(dispatchTouch(scrubber, time, MotionEvent.ACTION_CANCEL, 350f, 200f))
    assertTrue(commits.isEmpty())

    assertTrue(dispatchTouch(scrubber, time, MotionEvent.ACTION_DOWN, 350f, scrubber.thumbCenterY()))
    assertTrue(dispatchTouch(scrubber, time, MotionEvent.ACTION_MOVE, 350f, 180f))
    assertTrue(commits.isEmpty())
    assertTrue(dispatchTouch(scrubber, time, MotionEvent.ACTION_UP, 350f, 0f))
    assertEquals(listOf(1_000L), commits)
  }

  @Test
  fun draggingStopsFlingAndKeepsTheOldestDateBelowBanners() {
    val scrubber = createScrubber(360, 600, 1_000L..9_000L)
    val list = mockk<RecyclerView>(relaxed = true) {
      every { computeVerticalScrollRange() } returns 1000
      every { computeVerticalScrollExtent() } returns 100
    }
    scrubber.attachTo(list, 1_000L..9_000L)
    scrubber.topInsetPx = 140
    assertFalse(dispatchTouch(scrubber, 0, MotionEvent.ACTION_DOWN, 350f, 139f))
    assertTrue(dispatchTouch(scrubber, 0, MotionEvent.ACTION_DOWN, 350f, scrubber.thumbCenterY()))
    verify(exactly = 1) { list.stopScroll() }
    draw(scrubber)
    assertTrue(scrubber.thumbBounds.top >= 140f)
    assertTrue(scrubber.bubbleBounds.top >= 140f)
    scrubber.topInsetPx = 200
    assertFalse(dispatchTouch(scrubber, 0, MotionEvent.ACTION_UP, 350f, 400f))
  }

  private fun createScrubber(
    width: Int,
    height: Int,
    range: LongRange,
    scrollOffset: Int = 900,
    scrollRange: Int = 1_000,
    scrollExtent: Int = 100
  ): ConversationHistoryScrubber {
    val appContext = ApplicationProvider.getApplicationContext<Application>()
    val themedContext = ContextThemeWrapper(appContext, R.style.TextSecure_LightNoActionBar)
    val recyclerView = mockk<RecyclerView>(relaxed = true) {
      every { computeVerticalScrollOffset() } returns scrollOffset
      every { computeVerticalScrollRange() } returns scrollRange
      every { computeVerticalScrollExtent() } returns scrollExtent
    }
    return ConversationHistoryScrubber(themedContext).apply {
      layout(0, 0, width, height)
      attachTo(recyclerView, range)
      alpha = 1f
    }
  }

  private fun draw(scrubber: ConversationHistoryScrubber) {
    val bitmap = Bitmap.createBitmap(scrubber.width.coerceAtLeast(1), scrubber.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    scrubber.draw(Canvas(bitmap))
    bitmap.recycle()
  }

  private fun dispatchTouch(
    view: ConversationHistoryScrubber,
    downTime: Long,
    action: Int,
    x: Float,
    y: Float
  ): Boolean {
    val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
    return try {
      view.onTouchEvent(event)
    } finally {
      event.recycle()
    }
  }
}
