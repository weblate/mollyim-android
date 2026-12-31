package org.thoughtcrime.securesms.conversation.v2

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import androidx.annotation.VisibleForTesting
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.RecyclerView
import org.signal.core.ui.util.ThemeUtil
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.util.DateUtils
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** A lightweight thumb for seeking long conversation histories without requesting pages while dragging. */
class ConversationHistoryScrubber @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null
) : View(context, attrs) {

  private val density = resources.displayMetrics.density
  private val thumbHeight = 42f * density
  private val targetSize = 48f * density
  private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
  private val accessibility = requireNotNull(context.getSystemService(AccessibilityManager::class.java))
  private val explorationListener = AccessibilityManager.TouchExplorationStateChangeListener { enabled ->
    if (enabled && isEnabled) {
      animate().cancel()
      alpha = 1f
    } else {
      scheduleHide()
    }
  }
  private val location = IntArray(2)
  private var backInsets = Insets.NONE
  private val track = RectF()
  private val touchTarget = RectF()
  private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = ThemeUtil.getThemedColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant)
    alpha = 180
  }
  private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = ThemeUtil.getThemedColor(context, com.google.android.material.R.attr.colorSurfaceVariant)
  }
  private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
    color = ThemeUtil.getThemedColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant)
    textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics)
  }
  private val thumb = RectF()
  private val bubble = RectF()
  private var recyclerView: RecyclerView? = null
  internal var timestampRange: LongRange? = null
    private set
  private var fraction = 1f
  private val dragging: Boolean get() = gestureSnapshot != null
  private var downY = 0f
  private var moved = false
  private var gestureSnapshot: ConversationHistoryScrubSnapshot? = null
  private var selectedTimestamp: Long? = null
  private val hideRunnable = Runnable {
    if (!dragging && !accessibility.isTouchExplorationEnabled && !isAccessibilityFocused) {
      animate().alpha(0f).setDuration(250).start()
    }
  }

  var keyboardVisible: Boolean = false
    set(value) {
      if (field != value) {
        field = value
        refresh()
      }
    }

  var topInsetPx: Int = 0
    set(value) {
      if (field != value) {
        field = value
        updateTrack()
      }
    }

  var bottomInsetPx: Int = 0
    set(value) {
      val clamped = max(0, value)
      if (field != clamped) {
        field = clamped
        updateTrack()
      }
    }

  var formatDate: (Long) -> String = { timestamp ->
    DateUtils.getConversationDateHeaderString(context, Locale.getDefault(), timestamp)
  }
  var onCommitTimestamp: ((Long) -> Unit)? = null
  var onCancelScrub: (() -> Unit)? = null

  @VisibleForTesting
  internal val thumbBounds: RectF
    get() = RectF(thumb)

  @VisibleForTesting
  internal val bubbleBounds: RectF
    get() = RectF(bubble)

  @VisibleForTesting
  internal var lastDrawnLabel: String? = null
    private set

  init {
    isEnabled = false
    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    contentDescription = context.getString(R.string.Conversation_history_scrubber)
    alpha = 0f
  }

  fun attachTo(recyclerView: RecyclerView, timestampRange: LongRange?) {
    if (dragging && this.recyclerView !== recyclerView) cancelActiveScrub()
    this.recyclerView = recyclerView
    this.timestampRange = timestampRange?.takeIf { it.first < it.last }
    updateTrack()
    refresh()
  }

  fun updateFromScroll() {
    if (dragging || keyboardVisible || timestampRange == null) return
    refresh()
    if (isEnabled) {
      if (alpha < 1f) {
        animate().cancel()
        alpha = 1f
      }
      scheduleHide()
    }
  }

  override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
    if (Build.VERSION.SDK_INT >= 29) {
      val gestures = WindowInsetsCompat.toWindowInsetsCompat(insets, this).getInsets(WindowInsetsCompat.Type.systemGestures())
      if (gestures != backInsets) {
        backInsets = gestures
        updateTrack()
      }
    }
    return super.onApplyWindowInsets(insets)
  }

  override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
    super.onLayout(changed, left, top, right, bottom)
    if (Build.VERSION.SDK_INT >= 29) {
      ViewCompat.getRootWindowInsets(this)?.let { backInsets = it.getInsets(WindowInsetsCompat.Type.systemGestures()) }
    }
    updateTrack()
  }

  private fun updateTrack() {
    // Insets belong to the window. An inner pane edge is not a Back edge.
    getLocationInWindow(location)
    val left = (backInsets.left - location[0]).coerceAtLeast(0).toFloat()
    val right = minOf(width, rootView.width - location[0] - backInsets.right).toFloat()
    val top = max(topInsetPx, recyclerView?.paddingTop ?: 0).toFloat()
    val bottom = height - bottomInsetPx.toFloat()
    if (track.left != left || track.right != right || track.top != top || track.bottom != bottom) {
      track.set(left, top, right, bottom)
      if (dragging) cancelActiveScrub() else refresh()
    }
  }

  private fun refresh() {
    val list = recyclerView ?: return
    val scrollable = list.computeVerticalScrollRange() - list.computeVerticalScrollExtent()
    val usable = timestampRange != null && !keyboardVisible && scrollable > 0 && track.width() >= targetSize && track.height() >= targetSize
    if (isEnabled != usable) {
      isEnabled = usable
      importantForAccessibility = if (usable) IMPORTANT_FOR_ACCESSIBILITY_YES else IMPORTANT_FOR_ACCESSIBILITY_NO
      if (!usable) {
        if (dragging) {
          finishScrub()
          onCancelScrub?.invoke()
        }
        removeCallbacks(hideRunnable)
        animate().cancel()
        alpha = 0f
      } else if (accessibility.isTouchExplorationEnabled) {
        alpha = 1f
      }
    }
    if (usable && !dragging) {
      fraction = (list.computeVerticalScrollOffset().toFloat() / scrollable).coerceIn(0f, 1f)
    }
    invalidate()
  }

  internal fun trackTop(): Float = track.top

  internal fun trackBottom(): Float = track.bottom

  private fun thumbTravel() = track.height() - thumbHeight

  internal fun thumbCenterY(): Float = track.top + thumbHeight / 2f + fraction * thumbTravel()

  internal fun thumbCenterX(): Float = if (layoutDirection == LAYOUT_DIRECTION_RTL) track.left + 7f * density else track.right - 7f * density

  private fun targetBounds(): RectF {
    val left = if (layoutDirection == LAYOUT_DIRECTION_RTL) track.left else track.right - targetSize
    val top = (thumbCenterY() - targetSize / 2f).coerceIn(track.top, track.bottom - targetSize)
    touchTarget.set(left, top, left + targetSize, top + targetSize)
    return touchTarget
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    lastDrawnLabel = null
    if (!isEnabled) return

    val centerX = thumbCenterX()
    val centerY = thumbCenterY()
    val halfWidth = 3f * density
    thumb.set(centerX - halfWidth, centerY - thumbHeight / 2f, centerX + halfWidth, centerY + thumbHeight / 2f)
    canvas.drawRoundRect(thumb, halfWidth, halfWidth, thumbPaint)

    val timestamp = selectedTimestamp ?: return
    val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
    val left = track.left + (if (rtl) 18f else 8f) * density
    val right = track.right - (if (rtl) 8f else 18f) * density
    val padding = 12f * density
    val available = right - left - 2f * padding
    if (available <= 0f) return
    val label = TextUtils.ellipsize(formatDate(timestamp), textPaint, available, TextUtils.TruncateAt.END).toString()
    if (label.isEmpty()) return
    val bubbleWidth = textPaint.measureText(label) + 2f * padding
    val bubbleHeight = max(32f * density, textPaint.descent() - textPaint.ascent() + 8f * density).coerceAtMost(track.height())
    val x = if (rtl) left else right - bubbleWidth
    val y = (centerY - bubbleHeight / 2f).coerceIn(track.top, track.bottom - bubbleHeight)
    bubble.set(x, y, x + bubbleWidth, y + bubbleHeight)
    lastDrawnLabel = label
    canvas.drawRoundRect(bubble, bubbleHeight / 2f, bubbleHeight / 2f, bubblePaint)
    val baseline = bubble.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f
    canvas.drawText(label, bubble.left + padding, baseline, textPaint)
  }

  // Accessibility uses range actions instead of a click on the full conversation overlay.
  @SuppressLint("ClickableViewAccessibility")
  override fun onTouchEvent(event: MotionEvent): Boolean {
    if (!isEnabled) return false
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        if (alpha <= 0.05f || !targetBounds().contains(event.x, event.y)) return false
        val range = timestampRange ?: return false
        gestureSnapshot = ConversationHistoryScrubSnapshot(range.first, range.last)
        recyclerView?.stopScroll()
        parent?.requestDisallowInterceptTouchEvent(true)
        downY = event.y
        removeCallbacks(hideRunnable)
        animate().cancel()
        alpha = 1f
        selectedTimestamp = gestureSnapshot?.timestampAt(fraction)
        invalidate()
      }
      MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
        if (!dragging) return false
        if (moved || abs(event.y - downY) > touchSlop) {
          moved = true
          fraction = ((event.y - track.top - thumbHeight / 2f) / thumbTravel()).coerceIn(0f, 1f)
          selectedTimestamp = gestureSnapshot?.timestampAt(fraction)
          invalidate()
        }
        if (event.actionMasked == MotionEvent.ACTION_UP) {
          val target = selectedTimestamp.takeIf { moved }
          finishScrub()
          if (target != null) onCommitTimestamp?.invoke(target)
        }
      }
      MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
        if (!dragging) return false
        cancelActiveScrub()
      }
      else -> return dragging
    }
    return true
  }

  private fun finishScrub() {
    moved = false
    gestureSnapshot = null
    selectedTimestamp = null
    parent?.requestDisallowInterceptTouchEvent(false)
    scheduleHide()
    invalidate()
  }

  private fun cancelActiveScrub() {
    finishScrub()
    refresh()
    onCancelScrub?.invoke()
  }

  private fun scheduleHide() {
    removeCallbacks(hideRunnable)
    postDelayed(hideRunnable, 900)
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    accessibility.addTouchExplorationStateChangeListener(explorationListener)
  }

  override fun onDetachedFromWindow() {
    accessibility.removeTouchExplorationStateChangeListener(explorationListener)
    if (dragging) cancelActiveScrub()
    removeCallbacks(hideRunnable)
    animate().cancel()
    super.onDetachedFromWindow()
  }

  override fun dispatchHoverEvent(event: MotionEvent): Boolean {
    if (event.actionMasked == MotionEvent.ACTION_HOVER_EXIT) return super.dispatchHoverEvent(event)
    // Returning false outside the thumb makes the parent send HOVER_EXIT and try the message below.
    if (!isEnabled || !targetBounds().contains(event.x, event.y)) return false
    return super.dispatchHoverEvent(event) || accessibility.isTouchExplorationEnabled
  }

  override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
    super.onInitializeAccessibilityNodeInfo(info)
    if (!isEnabled) return

    // The overlay fills the conversation, but only the thumb is an accessibility target.
    getLocationOnScreen(location)
    val bounds = Rect()
    targetBounds().roundOut(bounds)
    bounds.offset(location[0], location[1])
    info.setBoundsInScreen(bounds)
    info.className = SeekBar::class.java.name
    info.isScrollable = true
    info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, 0f, 100f, fraction * 100f)
    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
    if (recyclerView?.canScrollVertically(1) == true) info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    if (recyclerView?.canScrollVertically(-1) == true) info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
  }

  override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
    val progress = when (action) {
      AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> {
        // A page of messages can span minutes or years. Only explicit date seeks use the time range.
        val list = recyclerView ?: return false
        val direction = if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) 1 else -1
        if (!isEnabled || dragging || !list.canScrollVertically(direction)) return false
        list.stopScroll()
        list.scrollBy(0, direction * track.height().toInt())
        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
        return true
      }
      AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id ->
        (arguments?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, Float.NaN) ?: return false) / 100f
      else -> return super.performAccessibilityAction(action, arguments)
    }

    val range = timestampRange ?: return false
    if (!isEnabled || dragging || !progress.isFinite()) return false
    val next = progress.coerceIn(0f, 1f)
    if (next == fraction) return false
    fraction = next
    onCommitTimestamp?.invoke(ConversationHistoryScrubSnapshot(range.first, range.last).timestampAt(next))
    sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
    invalidate()
    return true
  }
}

/** Immutable timestamp bounds captured at gesture start; database positions are resolved at release. */
internal data class ConversationHistoryScrubSnapshot(val oldestTimestamp: Long, val newestTimestamp: Long) {
  fun timestampAt(fraction: Float): Long {
    val progress = fraction.coerceIn(0f, 1f).toDouble()
    return (oldestTimestamp.toDouble() + (newestTimestamp.toDouble() - oldestTimestamp.toDouble()) * progress).toLong()
      .coerceIn(oldestTimestamp, newestTimestamp)
  }
}
