/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.appcompat.widget.PopupMenu
import androidx.core.graphics.ColorUtils
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import androidx.core.widget.ImageViewCompat
import org.signal.core.ui.util.ThemeUtil
import org.signal.core.util.dp
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.databinding.CollieInlineTranslationBlockBinding
import kotlin.math.roundToInt
import com.google.android.material.R as MaterialR
import org.signal.core.ui.R as CoreUiR

private const val MIN_ERROR_CONTRAST_RATIO = 4.5

@ColorInt
internal fun resolveBubbleErrorColor(
  @ColorInt baseErrorColor: Int,
  @ColorInt bubbleBackgroundColor: Int,
  @ColorInt fallbackTextColor: Int
): Int {
  val opaqueFallback = ColorUtils.setAlphaComponent(fallbackTextColor, 255)
  val opaqueBase = ColorUtils.setAlphaComponent(baseErrorColor, 255)
  if (Color.alpha(bubbleBackgroundColor) == 0) {
    return opaqueFallback
  }

  val opaqueBubbleBg = ColorUtils.setAlphaComponent(bubbleBackgroundColor, 255)
  if (ColorUtils.calculateContrast(opaqueBase, opaqueBubbleBg) >= MIN_ERROR_CONTRAST_RATIO) {
    return opaqueBase
  }

  for (step in 1..20) {
    val candidate = ColorUtils.blendARGB(opaqueBase, opaqueFallback, step / 20f)
    if (ColorUtils.calculateContrast(candidate, opaqueBubbleBg) >= MIN_ERROR_CONTRAST_RATIO) {
      return candidate
    }
  }
  return opaqueFallback
}

sealed interface InlineTranslationUiState {
  data object Hidden : InlineTranslationUiState
  data object Pending : InlineTranslationUiState
  data class Translated(val text: String, val collapsed: Boolean = false, val source: String? = null) : InlineTranslationUiState
  data object Unavailable : InlineTranslationUiState
}

interface InlineTranslationRowView {
  fun render(
    state: InlineTranslationUiState,
    onHideOrCancel: () -> Unit = {},
    onRetry: () -> Unit = {},
    onDismiss: () -> Unit = {},
    announceResult: Boolean = false
  )
}

/** Binds and styles the structured inline translation block inside an incoming text message bubble. */
class InlineTranslationBlockViews(
  val container: LinearLayout,
  private val divider: View,
  private val header: LinearLayout,
  private val headerLabel: TextView,
  private val hideButton: ImageView,
  val translatedBody: TextView,
  private val errorContainer: LinearLayout,
  private val errorIcon: ImageView,
  private val errorLabel: TextView,
  private val retryButton: TextView,
  private val dismissButton: TextView
) : InlineTranslationRowView {

  constructor(binding: CollieInlineTranslationBlockBinding) : this(
    container = binding.root,
    divider = binding.conversationItemTranslationDivider,
    header = binding.conversationItemTranslationHeader,
    headerLabel = binding.conversationItemTranslationLabel,
    hideButton = binding.conversationItemTranslationHide,
    translatedBody = binding.conversationItemTranslation,
    errorContainer = binding.conversationItemTranslationError,
    errorIcon = binding.conversationItemTranslationErrorIcon,
    errorLabel = binding.conversationItemTranslationErrorLabel,
    retryButton = binding.conversationItemTranslationRetry,
    dismissButton = binding.conversationItemTranslationDismiss
  )

  var canInteract: () -> Boolean = { true }
  var onInteractionBlocked: () -> Unit = {}

  private var translationMenu: PopupMenu? = null
  private var currentState: InlineTranslationUiState = InlineTranslationUiState.Hidden
  private var onHideOrCancelAction: () -> Unit = {}
  private var onRetryAction: () -> Unit = {}
  private var onDismissAction: () -> Unit = {}

  private val retryPillBackground = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = 12f.dp
  }
  private val retryRipple = RippleDrawable(
    ColorStateList.valueOf(Color.TRANSPARENT),
    retryPillBackground,
    roundedMask(12f.dp)
  )
  private val hideRipple = RippleDrawable(
    ColorStateList.valueOf(Color.TRANSPARENT),
    null,
    roundedMask(8f.dp)
  )
  private val dismissRipple = RippleDrawable(
    ColorStateList.valueOf(Color.TRANSPARENT),
    null,
    roundedMask(8f.dp)
  )

  init {
    setButtonRole(retryButton)
    setButtonRole(dismissButton)

    hideButton.background = hideRipple
    retryButton.background = retryRipple
    dismissButton.background = dismissRipple
  }

  fun applyBubbleColors(@ColorInt bodyTextColor: Int, @ColorInt bubbleBackgroundColor: Int) {
    val dividerColor = ColorUtils.setAlphaComponent(bodyTextColor, (255 * 0.20f).roundToInt())
    val captionColor = ColorUtils.setAlphaComponent(bodyTextColor, (255 * 0.74f).roundToInt())
    val actionColor = ColorUtils.setAlphaComponent(bodyTextColor, 235)
    val pillColor = ColorUtils.setAlphaComponent(bodyTextColor, (255 * 0.12f).roundToInt())
    val rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(bodyTextColor, (255 * 0.16f).roundToInt()))
    val errorColor = resolveBubbleErrorColor(
      baseErrorColor = ThemeUtil.getThemedColor(container.context, MaterialR.attr.colorError),
      bubbleBackgroundColor = bubbleBackgroundColor,
      fallbackTextColor = bodyTextColor
    )

    divider.setBackgroundColor(dividerColor)
    ImageViewCompat.setImageTintList(hideButton, ColorStateList.valueOf(captionColor))
    headerLabel.setTextColor(captionColor)
    hideRipple.setColor(rippleColor)
    translatedBody.setTextColor(bodyTextColor)

    ImageViewCompat.setImageTintList(errorIcon, ColorStateList.valueOf(errorColor))
    errorLabel.setTextColor(errorColor)
    retryButton.setTextColor(actionColor)
    retryPillBackground.setColor(pillColor)
    retryRipple.setColor(rippleColor)
    dismissButton.setTextColor(actionColor)
    dismissRipple.setColor(rippleColor)
  }

  override fun render(
    state: InlineTranslationUiState,
    onHideOrCancel: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    announceResult: Boolean
  ) {
    if (state == InlineTranslationUiState.Hidden) {
      onHideOrCancelAction = {}
      onRetryAction = {}
      onDismissAction = {}
      hideButton.setOnClickListener(null)
      retryButton.setOnClickListener(null)
      dismissButton.setOnClickListener(null)
    } else {
      onHideOrCancelAction = onHideOrCancel
      onRetryAction = onRetry
      onDismissAction = onDismiss
    }

    if (state == currentState) {
      if (announceResult) {
        announceTerminalState(state)
      }
      return
    }

    translationMenu?.dismiss()
    headerLabel.setOnClickListener(null)
    headerLabel.isClickable = false
    headerLabel.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    currentState = state
    hideButton.setOnLongClickListener(null)
    hideButton.isLongClickable = false

    when (state) {
      InlineTranslationUiState.Hidden -> {
        container.isVisible = false
        header.isVisible = false
        translatedBody.isVisible = false
        translatedBody.text = null
        errorContainer.isVisible = false
      }

      InlineTranslationUiState.Pending -> {
        container.isVisible = true
        header.isVisible = true
        headerLabel.isVisible = true
        headerLabel.setText(R.string.InlineTranslation__header_translating)
        hideButton.setImageResource(CoreUiR.drawable.symbol_x_24)
        hideButton.contentDescription = container.context.getString(R.string.InlineTranslation__cancel)
        hideButton.setOnClickListener {
          if (canInteract()) onHideOrCancelAction() else onInteractionBlocked()
        }
        retryButton.setOnClickListener(null)
        dismissButton.setOnClickListener(null)
        translatedBody.isVisible = false
        translatedBody.text = null
        errorContainer.isVisible = false
      }

      is InlineTranslationUiState.Translated -> {
        container.isVisible = true
        header.isVisible = true
        headerLabel.isVisible = state.collapsed
        if (state.collapsed) {
          headerLabel.setText(R.string.InlineTranslation__show)
          headerLabel.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
          headerLabel.setOnClickListener { hideButton.performClick() }
        }
        hideButton.setImageResource(R.drawable.collie_symbol_globe_24)
        val toggle = if (state.collapsed) R.string.InlineTranslation__show else R.string.InlineTranslation__hide
        hideButton.contentDescription = container.context.getString(toggle)
        hideButton.setOnLongClickListener {
          if (canInteract()) showTranslationMenu(state, toggle) else onInteractionBlocked()
          true
        }
        hideButton.setOnClickListener {
          if (canInteract()) onHideOrCancelAction() else onInteractionBlocked()
        }
        retryButton.setOnClickListener(null)
        dismissButton.setOnClickListener(null)
        translatedBody.text = state.text
        translatedBody.isVisible = !state.collapsed
        errorContainer.isVisible = false
      }

      InlineTranslationUiState.Unavailable -> {
        container.isVisible = true
        header.isVisible = false
        hideButton.setOnClickListener(null)
        translatedBody.isVisible = false
        translatedBody.text = null
        errorContainer.isVisible = true
        retryButton.setOnClickListener {
          if (canInteract()) onRetryAction() else onInteractionBlocked()
        }
        dismissButton.setOnClickListener {
          if (canInteract()) onDismissAction() else onInteractionBlocked()
        }
      }
    }

    container.requestLayout()

    if (announceResult) {
      announceTerminalState(state)
    }
  }

  private fun showTranslationMenu(state: InlineTranslationUiState.Translated, toggle: Int) {
    val context = container.context
    val source = state.source?.let {
      context.getString(R.string.InlineTranslation__from, java.util.Locale.forLanguageTag(it).displayName)
    } ?: context.getString(R.string.InlineTranslation__header_translated)
    translationMenu = PopupMenu(context, hideButton).apply {
      setOnDismissListener { translationMenu = null }
      menu.add(source).isEnabled = false
      menu.add(0, android.R.id.copy, 0, android.R.string.copy)
      menu.add(toggle)
      setOnMenuItemClickListener { item ->
        if (currentState != state || !container.isShown) return@setOnMenuItemClickListener false
        when {
          !canInteract() -> onInteractionBlocked()
          item.itemId == android.R.id.copy -> context.copyTranslation(state.text)
          else -> onHideOrCancelAction()
        }
        true
      }
      show()
    }
  }

  private fun announceTerminalState(state: InlineTranslationUiState) {
    if (!container.isAttachedToWindow || !container.isShown) return
    val announcement = when (state) {
      is InlineTranslationUiState.Translated -> R.string.InlineTranslation__ready
      InlineTranslationUiState.Unavailable -> R.string.InlineTranslation__error_unavailable
      InlineTranslationUiState.Hidden,
      InlineTranslationUiState.Pending -> null
    }
    if (announcement != null) {
      @Suppress("DEPRECATION")
      container.announceForAccessibility(container.context.getString(announcement))
    }
  }

  private fun roundedMask(cornerRadiusPx: Float): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = cornerRadiusPx
    setColor(Color.WHITE)
  }

  private fun setButtonRole(view: TextView) {
    ViewCompat.setAccessibilityDelegate(
      view,
      object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
          super.onInitializeAccessibilityNodeInfo(host, info)
          info.className = Button::class.java.name
        }
      }
    )
  }
}
