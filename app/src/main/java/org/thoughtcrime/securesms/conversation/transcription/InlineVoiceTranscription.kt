/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

@file:OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)

package org.thoughtcrime.securesms.conversation.transcription

import android.animation.ValueAnimator
import android.app.UiModeManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.signal.core.ui.compose.SignalIcon
import org.signal.core.ui.compose.SignalIcons
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.conversation.translation.InlineTranslationUiState
import java.util.Locale
import org.signal.core.ui.R as CoreUiR

/** A transcript fragment. [timestampMs] and [endTimestampMs] must come from the transcription result, if present. */
data class VoiceTranscriptSegment(
  val text: String,
  val timestampMs: Long? = null,
  val endTimestampMs: Long? = null
)

sealed interface VoiceTranscriptionState {
  data object Idle : VoiceTranscriptionState
  data class Running(
    val progress: Float? = null,
    val segments: List<VoiceTranscriptSegment> = emptyList(),
    val streamingText: String = ""
  ) : VoiceTranscriptionState
  data class Complete(val segments: List<VoiceTranscriptSegment>, val fullText: String? = null) : VoiceTranscriptionState
  data object Failed : VoiceTranscriptionState
}

sealed interface VoiceModelState {
  data object Checking : VoiceModelState
  data object CompanionNotInstalled : VoiceModelState
  data object UpdateRequired : VoiceModelState
  data class WrongKey(val canUseAnyway: Boolean = true) : VoiceModelState
  data object NeedsModel : VoiceModelState
  data object Ready : VoiceModelState
  data object Busy : VoiceModelState
  data object Unavailable : VoiceModelState
}

@Immutable
data class InlineVoiceBubbleColors(
  val primaryText: Color,
  val secondaryText: Color,
  val divider: Color,
  val accent: Color,
  val pillContainer: Color,
  val pillBorder: Color,
  val activePillContainer: Color,
  val activePillBorder: Color,
  val highlightFill: Color,
  val progressTrack: Color,
  val errorText: Color,
  val errorContainer: Color
)

@Composable
fun defaultInlineVoiceBubbleColors(): InlineVoiceBubbleColors {
  val scheme = MaterialTheme.colorScheme
  return InlineVoiceBubbleColors(
    primaryText = scheme.onSurface,
    secondaryText = scheme.onSurfaceVariant,
    divider = scheme.outlineVariant.copy(alpha = 0.50f),
    accent = scheme.primary,
    pillContainer = scheme.surfaceContainerHighest.copy(alpha = 0.72f),
    pillBorder = scheme.outlineVariant.copy(alpha = 0.65f),
    activePillContainer = scheme.primary.copy(alpha = 0.16f),
    activePillBorder = scheme.primary.copy(alpha = 0.70f),
    highlightFill = scheme.primary.copy(alpha = 0.15f),
    progressTrack = scheme.outlineVariant.copy(alpha = 0.45f),
    errorText = scheme.error,
    errorContainer = scheme.errorContainer.copy(alpha = 0.35f)
  )
}

@Composable
internal fun bubbleIntegratedVoiceColors(
  bodyTextColor: Color?,
  isOutgoing: Boolean
): InlineVoiceBubbleColors {
  val defaults = defaultInlineVoiceBubbleColors()
  if (bodyTextColor == null) return defaults
  if (isOutgoing) {
    return InlineVoiceBubbleColors(
      primaryText = bodyTextColor,
      secondaryText = bodyTextColor.copy(alpha = 0.80f),
      divider = bodyTextColor.copy(alpha = 0.16f),
      accent = bodyTextColor,
      pillContainer = bodyTextColor.copy(alpha = 0.14f),
      pillBorder = bodyTextColor.copy(alpha = 0.22f),
      activePillContainer = bodyTextColor.copy(alpha = 0.26f),
      activePillBorder = bodyTextColor.copy(alpha = 0.78f),
      highlightFill = bodyTextColor.copy(alpha = 0.22f),
      progressTrack = bodyTextColor.copy(alpha = 0.20f),
      errorText = bodyTextColor,
      errorContainer = bodyTextColor.copy(alpha = 0.14f)
    )
  }
  val matchesOnSurface = bodyTextColor.toArgb() == MaterialTheme.colorScheme.onSurface.toArgb()
  if (matchesOnSurface) return defaults
  // Wallpaper or custom incoming bubble surface: derive legible contrast from the bubble's own text color.
  return InlineVoiceBubbleColors(
    primaryText = bodyTextColor,
    secondaryText = bodyTextColor.copy(alpha = 0.74f),
    divider = bodyTextColor.copy(alpha = 0.16f),
    accent = bodyTextColor,
    pillContainer = bodyTextColor.copy(alpha = 0.10f),
    pillBorder = bodyTextColor.copy(alpha = 0.20f),
    activePillContainer = bodyTextColor.copy(alpha = 0.20f),
    activePillBorder = bodyTextColor.copy(alpha = 0.65f),
    highlightFill = bodyTextColor.copy(alpha = 0.16f),
    progressTrack = bodyTextColor.copy(alpha = 0.18f),
    errorText = bodyTextColor,
    errorContainer = bodyTextColor.copy(alpha = 0.10f)
  )
}

@Composable
internal fun rememberReducedMotion(): Boolean {
  val context = LocalContext.current
  return remember(context) { isReducedMotionEnabled(context) }
}

internal fun isReducedMotionEnabled(context: Context): Boolean {
  val scale = runCatching {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
  }.getOrDefault(1f)
  val animatorsDisabled = Build.VERSION.SDK_INT >= 26 && !runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
  return scale == 0f || animatorsDisabled
}

@Composable
internal fun rememberVisualAidEnabled(): Boolean {
  val context = LocalContext.current
  return remember(context) { isVisualAidEnabled(context) }
}

internal fun isVisualAidEnabled(context: Context): Boolean {
  val accessibility = runCatching {
    context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
  }.getOrNull()
  if (accessibility != null && (accessibility.isEnabled || accessibility.isTouchExplorationEnabled)) {
    return true
  }
  val highTextContrast = runCatching {
    Settings.Secure.getInt(context.contentResolver, "high_text_contrast_enabled", 0) == 1
  }.getOrDefault(false)
  if (highTextContrast) {
    return true
  }
  if (Build.VERSION.SDK_INT >= 34) {
    val uiMode = runCatching {
      context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
    }.getOrNull()
    if (uiMode != null && uiMode.contrast >= 0.5f) {
      return true
    }
  }
  return false
}

/**
 * Compact bubble-integrated inline voice-note transcription presentation. Transcript values are
 * supplied by the conversation-scoped owner and are held only in this composition; this component
 * persists no transcript or expansion state.
 */
@Composable
fun InlineVoiceTranscription(
  state: VoiceTranscriptionState,
  modelState: VoiceModelState,
  onTranscribe: () -> Unit,
  onCancel: () -> Unit,
  onSeekToTimestamp: (timestampMs: Long) -> Unit,
  onOpenSpeechDog: () -> Unit,
  onManageModel: () -> Unit,
  messageKey: Any,
  modifier: Modifier = Modifier,
  onUseAnyway: () -> Unit = {},
  expanded: Boolean? = null,
  onExpandedChange: ((Boolean) -> Unit)? = null,
  onLongPress: (() -> Unit)? = null,
  transcriptionBusy: Boolean = false,
  playbackPositionMs: Long? = null,
  colors: InlineVoiceBubbleColors = defaultInlineVoiceBubbleColors(),
  showTopDivider: Boolean = false,
  reducedMotion: Boolean = rememberReducedMotion(),
  underlineActiveSegment: Boolean = rememberVisualAidEnabled(),
  translationState: InlineTranslationUiState = InlineTranslationUiState.Hidden,
  onTranslationHideOrCancel: () -> Unit = {},
  onTranslationRetry: () -> Unit = {},
  onTranslationDismiss: () -> Unit = {},
  onCopyTranslation: (String) -> Unit = {}
) {
  var localExpanded by remember(messageKey) { mutableStateOf(false) }
  val isExpanded = expanded ?: localExpanded
  val setExpanded: (Boolean) -> Unit = { localExpanded = it; onExpandedChange?.invoke(it) }
  var translationOverflowsCollapsed by remember(messageKey, translationState) { mutableStateOf(false) }
  var reviewingWrongKey by remember(messageKey) { mutableStateOf(false) }
  val currentLongPress by rememberUpdatedState(onLongPress)

  LaunchedEffect(modelState, messageKey) {
    if (modelState !is VoiceModelState.WrongKey && reviewingWrongKey) {
      reviewingWrongKey = false
    }
  }

  val presentation = remember(state) {
    when (state) {
      is VoiceTranscriptionState.Complete -> buildVoiceTranscriptPresentation(state.segments, state.fullText)
      else -> null
    }
  }

  val canTranscribe = modelState == VoiceModelState.Ready && state !is VoiceTranscriptionState.Running && !transcriptionBusy
  val hasUi = when {
    state is VoiceTranscriptionState.Complete -> true
    state is VoiceTranscriptionState.Running -> true
    state == VoiceTranscriptionState.Failed && (modelState == VoiceModelState.Ready || modelState == VoiceModelState.Unavailable) -> true
    modelState == VoiceModelState.CompanionNotInstalled -> false
    modelState == VoiceModelState.Ready -> canTranscribe
    else -> true
  }

  if (!hasUi) {
    return
  }

  Column(
    modifier = modifier
      .fillMaxWidth()
      .then(
        if (onLongPress != null) {
          Modifier.pointerInput(messageKey) {
            detectTapGestures(onLongPress = { currentLongPress?.invoke() })
          }
        } else {
          Modifier
        }
      )
      .padding(bottom = if (showTopDivider) 4.dp else 2.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp)
  ) {
    if (showTopDivider) {
      HorizontalDivider(
        thickness = 0.5.dp,
        color = colors.divider
      )
    }

    when {
      state is VoiceTranscriptionState.Complete -> {
        if (presentation == null) {
          Text(
            text = stringResource(R.string.CollieVoiceTranscription__no_speech),
            style = MaterialTheme.typography.bodySmall,
            color = colors.secondaryText,
            modifier = Modifier.padding(vertical = 2.dp)
          )
        } else {
          CompletedTranscriptBlock(
            presentation = presentation,
            messageKey = messageKey,
            isExpanded = isExpanded,
            onExpandedChange = setExpanded,
            forceShowExpandToggle = translationOverflowsCollapsed,
            playbackPositionMs = playbackPositionMs,
            onSeekToTimestamp = onSeekToTimestamp,
            onLongPress = onLongPress,
            colors = colors,
            reducedMotion = reducedMotion,
            underlineActiveSegment = underlineActiveSegment
          )
          if (translationState != InlineTranslationUiState.Hidden) {
            InlineTranscriptTranslationSection(
              translationState = translationState,
              messageKey = messageKey,
              isExpanded = isExpanded,
              onOverflowChanged = { translationOverflowsCollapsed = it },
              onHideOrCancel = onTranslationHideOrCancel,
              onRetry = onTranslationRetry,
              onDismiss = onTranslationDismiss,
              onCopyTranslation = onCopyTranslation,
              onLongPress = onLongPress,
              colors = colors,
              reducedMotion = reducedMotion
            )
          }
        }
      }

      state is VoiceTranscriptionState.Running -> {
        val statusDescription = stringResource(R.string.CollieVoiceTranscription__transcribing)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            Row(
              modifier = Modifier.weight(1f),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
              CompactInlineSpinner(colors = colors, reducedMotion = reducedMotion, sizeDp = 12)
              Text(
                text = stringResource(R.string.CollieVoiceTranscription__transcribing_short),
                style = MaterialTheme.typography.bodySmall,
                color = colors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics {
                  contentDescription = statusDescription
                  liveRegion = LiveRegionMode.Polite
                }
              )
            }
            CompactTextAction(
              label = stringResource(R.string.CollieVoiceTranscription__cancel),
              colors = colors,
              alignment = Alignment.CenterEnd,
              onClick = onCancel,
              onLongPress = onLongPress
            )
          }
          CompactProgressBar(
            progress = state.progress,
            description = statusDescription,
            colors = colors,
            reducedMotion = reducedMotion
          )
          val liveText = state.streamingText.trim()
          if (liveText.isNotEmpty()) {
            Text(
              text = liveText,
              style = MaterialTheme.typography.bodyMedium,
              color = colors.secondaryText,
              maxLines = 4,
              overflow = TextOverflow.Ellipsis
            )
          }
        }
      }

      state == VoiceTranscriptionState.Failed && (modelState == VoiceModelState.Ready || modelState == VoiceModelState.Unavailable) -> {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          CompactErrorCallout(
            message = stringResource(R.string.CollieVoiceTranscription__failed),
            colors = colors
          )
          if (!transcriptionBusy) {
            CompactPillButton(
              label = stringResource(R.string.CollieVoiceTranscription__retry),
              icon = null,
              contentDescription = stringResource(R.string.CollieVoiceTranscription__retry),
              colors = colors,
              onClick = onTranscribe,
              onLongPress = onLongPress
            )
          }
        }
      }

      modelState == VoiceModelState.Checking -> {
        CompactStatusRow(
          label = stringResource(R.string.CollieVoiceTranscription__checking_model),
          colors = colors,
          showSpinner = true,
          reducedMotion = reducedMotion
        )
      }

      modelState == VoiceModelState.UpdateRequired -> {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            text = stringResource(R.string.CollieVoiceTranscription__update_speechdog_description),
            style = MaterialTheme.typography.bodySmall,
            color = colors.secondaryText,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
          )
          CompactPillButton(
            label = stringResource(R.string.CollieVoiceTranscription__update_speechdog),
            icon = SignalIcons.TextSquare,
            contentDescription = stringResource(R.string.CollieVoiceTranscription__update_speechdog),
            colors = colors,
            onClick = onOpenSpeechDog,
            onLongPress = onLongPress
          )
        }
      }

      modelState is VoiceModelState.WrongKey -> {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          CompactErrorCallout(
            message = stringResource(R.string.CollieVoiceTranscription__wrong_key_inline),
            colors = colors
          )
          CompactPillButton(
            label = stringResource(R.string.CollieVoiceTranscription__wrong_key_review),
            icon = null,
            contentDescription = stringResource(R.string.CollieVoiceTranscription__wrong_key_review),
            colors = colors,
            onClick = { reviewingWrongKey = true },
            onLongPress = onLongPress
          )
        }
      }

      modelState == VoiceModelState.NeedsModel -> {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            text = stringResource(R.string.CollieVoiceTranscription__model_missing),
            style = MaterialTheme.typography.bodySmall,
            color = colors.secondaryText,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
          )
          CompactPillButton(
            label = stringResource(R.string.CollieVoiceTranscription__open_speechdog),
            icon = SignalIcons.TextSquare,
            contentDescription = stringResource(R.string.CollieVoiceTranscription__open_speechdog_description),
            colors = colors,
            onClick = onOpenSpeechDog,
            onLongPress = onLongPress
          )
        }
      }

      modelState == VoiceModelState.Busy -> {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            text = stringResource(R.string.CollieVoiceTranscription__model_busy),
            style = MaterialTheme.typography.bodySmall,
            color = colors.secondaryText,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
          )
          CompactPillButton(
            label = stringResource(R.string.CollieVoiceTranscription__retry),
            icon = null,
            contentDescription = stringResource(R.string.CollieVoiceTranscription__retry),
            colors = colors,
            onClick = onManageModel,
            onLongPress = onLongPress
          )
        }
      }

      modelState == VoiceModelState.Unavailable -> {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            text = stringResource(R.string.CollieVoiceTranscription__model_unavailable),
            style = MaterialTheme.typography.bodySmall,
            color = colors.secondaryText,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
          )
          CompactPillButton(
            label = stringResource(R.string.CollieVoiceTranscription__retry),
            icon = null,
            contentDescription = stringResource(R.string.CollieVoiceTranscription__retry),
            colors = colors,
            onClick = onManageModel,
            onLongPress = onLongPress
          )
        }
      }

      canTranscribe -> {
        CompactPillButton(
          label = stringResource(R.string.CollieVoiceTranscription__transcribe_short),
          icon = SignalIcons.TextSquare,
          contentDescription = stringResource(R.string.CollieVoiceTranscription__transcribe),
          colors = colors,
          onClick = onTranscribe,
          onLongPress = onLongPress
        )
      }
    }
  }

  if (reviewingWrongKey && modelState is VoiceModelState.WrongKey) {
    SpeechDogWrongKeyDialog(
      canUseAnyway = modelState.canUseAnyway,
      onDontUse = { reviewingWrongKey = false },
      onUseAnyway = {
        reviewingWrongKey = false
        onUseAnyway()
      }
    )
  }
}

@Composable
private fun CompletedTranscriptBlock(
  presentation: VoiceTranscriptPresentation,
  messageKey: Any,
  isExpanded: Boolean,
  onExpandedChange: (Boolean) -> Unit,
  forceShowExpandToggle: Boolean,
  playbackPositionMs: Long?,
  onSeekToTimestamp: (Long) -> Unit,
  onLongPress: (() -> Unit)?,
  colors: InlineVoiceBubbleColors,
  reducedMotion: Boolean,
  underlineActiveSegment: Boolean
) {
  val context = LocalContext.current
  // Only publish the placed layout. Draw observes it so a change refreshes the highlight
  // without letting provisional measurements drive composition or layout.
  val textLayoutResult = remember(messageKey, presentation.canonicalText) { mutableStateOf<TextLayoutResult?>(null) }
  val currentSeek by rememberUpdatedState(onSeekToTimestamp)
  val currentLongPress by rememberUpdatedState(onLongPress)
  var textOverflowsCollapsed by remember(messageKey, presentation.canonicalText) { mutableStateOf(false) }

  val activeSegment = remember(presentation.alignedSegments, playbackPositionMs) {
    findActiveAlignedSegment(presentation.alignedSegments, playbackPositionMs)
  }

  val highlightAlpha = if (activeSegment == null) {
    0f
  } else if (reducedMotion) {
    1f
  } else {
    val anim = remember(activeSegment) { Animatable(0.35f) }
    LaunchedEffect(activeSegment) {
      anim.animateTo(1f, animationSpec = tween(durationMillis = 150))
    }
    anim.value
  }

  val annotatedText = remember(presentation.canonicalText, activeSegment, underlineActiveSegment) {
    buildAnnotatedString {
      append(presentation.canonicalText)
      if (underlineActiveSegment && activeSegment != null) {
        val start = activeSegment.startChar.coerceIn(0, presentation.canonicalText.length)
        val end = activeSegment.endChar.coerceIn(start, presentation.canonicalText.length)
        if (start < end) {
          addStyle(
            style = SpanStyle(textDecoration = TextDecoration.Underline),
            start = start,
            end = end
          )
        }
      }
    }
  }

  val seekableAligned = remember(presentation.alignedSegments) {
    presentation.alignedSegments.filter { it.isSeekable }
  }
  val singleSeekSegment = seekableAligned.singleOrNull()

  val canExpand = presentation.exceedsCollapsedThreshold || textOverflowsCollapsed || forceShowExpandToggle
  // Compose can measure a row at provisional widths before placing it in the bubble.
  // Only the placed width may decide whether the transcript actually overflows.
  val placedWidth = remember(messageKey, presentation.canonicalText) { intArrayOf(0) }
  val layoutsByWidth = remember(messageKey, annotatedText, isExpanded) { linkedMapOf<Int, TextLayoutResult>() }

  val showChevron = canExpand || isExpanded
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.Bottom,
    horizontalArrangement = Arrangement.spacedBy(2.dp)
  ) {
    val textModifier = Modifier
      .weight(1f)
      .onGloballyPositioned { coordinates ->
        placedWidth[0] = coordinates.size.width
        layoutsByWidth[placedWidth[0]]?.let { layout ->
          textLayoutResult.value = layout
          if (!isExpanded) textOverflowsCollapsed = layout.hasVisualOverflow
        }
      }
      .drawBehind {
        val layout = textLayoutResult.value ?: return@drawBehind
        val active = activeSegment ?: return@drawBehind
        if (highlightAlpha <= 0f || layout.lineCount <= 0) return@drawBehind
        val textLength = layout.layoutInput.text.length
        val visibleEnd = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true).coerceAtMost(textLength)
        val start = active.startChar.coerceIn(0, textLength)
        val end = active.endChar.coerceAtMost(visibleEnd).coerceIn(start, textLength)
        if (start >= end) return@drawBehind

        val fillColor = colors.highlightFill.copy(alpha = colors.highlightFill.alpha * highlightAlpha)
        val padX = 2.dp.toPx()
        val padY = 1.dp.toPx()
        val radius = 4.dp.toPx()

        val startLine = layout.getLineForOffset(start)
        val endLine = layout.getLineForOffset((end - 1).coerceAtLeast(start))
        for (line in startLine..endLine) {
          val lineStart = maxOf(start, layout.getLineStart(line))
          val lineEnd = minOf(end, layout.getLineEnd(line, visibleEnd = true))
          if (lineStart >= lineEnd) continue
          val bounds = layout.getPathForRange(lineStart, lineEnd).getBounds()
          if (bounds.isEmpty) continue
          drawRoundRect(
            color = fillColor,
            topLeft = Offset(
              x = (bounds.left - padX).coerceAtLeast(0f),
              y = (bounds.top + padY).coerceAtLeast(0f)
            ),
            size = Size(
              width = (bounds.width + padX * 2f).coerceAtMost(size.width),
              height = (bounds.height - padY * 2f).coerceAtLeast(1f)
            ),
            cornerRadius = CornerRadius(radius, radius)
          )
        }
      }
      .then(
        if (seekableAligned.isNotEmpty() || onLongPress != null) {
          Modifier.pointerInput(seekableAligned, messageKey, presentation.canonicalText, onLongPress != null) {
            detectTapGestures(
              onLongPress = if (onLongPress != null) {
                { currentLongPress?.invoke() }
              } else {
                null
              },
              onTap = if (seekableAligned.isNotEmpty()) {
                { tapOffset ->
                  val layout = textLayoutResult.value ?: return@detectTapGestures
                  if (tapOffset.y < 0f || tapOffset.y >= layout.size.height) return@detectTapGestures
                  val charOffset = layout.getOffsetForPosition(tapOffset)
                  val line = layout.getLineForOffset(charOffset)
                  val visibleEnd = layout.getLineEnd(line, visibleEnd = true)
                  val lineStart = layout.getLineStart(line)
                  val glyphOffset = listOf(charOffset, charOffset - 1).firstOrNull { offset ->
                    offset >= lineStart && offset < visibleEnd && offset < layout.layoutInput.text.length &&
                      !(layout.isLineEllipsized(line) && offset >= visibleEnd - 1) &&
                      layout.getBoundingBox(offset).contains(tapOffset)
                  } ?: return@detectTapGestures
                  findSeekableSegmentAtOffset(seekableAligned, glyphOffset)?.startMs?.let(currentSeek)
                }
              } else {
                null
              }
            )
          }
        } else {
          Modifier
        }
      )
      .semantics {
        if (singleSeekSegment != null) {
          val ts = singleSeekSegment.startMs!!
          onClick(label = context.getString(R.string.CollieVoiceTranscription__seek_at, formatVoiceTimestamp(ts))) {
            onSeekToTimestamp(ts)
            true
          }
        } else if (seekableAligned.isNotEmpty()) {
          customActions = seekableAligned.take(8).map { segment ->
            val ts = segment.startMs!!
            CustomAccessibilityAction(
              label = context.getString(R.string.CollieVoiceTranscription__seek_at, formatVoiceTimestamp(ts))
            ) {
              onSeekToTimestamp(ts)
              true
            }
          }
        }
      }

    Text(
      text = annotatedText,
      style = MaterialTheme.typography.bodyMedium,
      color = colors.primaryText,
      maxLines = if (isExpanded) Int.MAX_VALUE else COLLAPSED_TRANSCRIPT_MAX_LINES,
      overflow = TextOverflow.Ellipsis,
      onTextLayout = { layout ->
        layoutsByWidth[layout.size.width] = layout
        if (layoutsByWidth.size > 8) layoutsByWidth.remove(layoutsByWidth.keys.first())
        if (layout.size.width == placedWidth[0]) {
          textLayoutResult.value = layout
          if (!isExpanded) textOverflowsCollapsed = layout.hasVisualOverflow
        }
      },
      modifier = textModifier
    )

    if (showChevron) {
      ExpandChevronToggle(
        isExpanded = isExpanded,
        colors = colors,
        onClick = { onExpandedChange(!isExpanded) },
        onLongPress = onLongPress
      )
    }
  }
}

@Composable
private fun ExpandChevronToggle(
  isExpanded: Boolean,
  colors: InlineVoiceBubbleColors,
  onClick: () -> Unit,
  onLongPress: (() -> Unit)?
) {
  val description = stringResource(if (isExpanded) R.string.CollieVoiceTranscription__collapse else R.string.CollieVoiceTranscription__expand)
  val stateDesc = stringResource(if (isExpanded) R.string.CollieVoiceTranscription__expanded_state else R.string.CollieVoiceTranscription__collapsed_state)
  Box(
    modifier = Modifier
      .size(22.dp)
      .clip(RoundedCornerShape(6.dp))
      .combinedClickable(
        role = Role.Button,
        onClick = onClick,
        onLongClick = onLongPress
      )
      .semantics {
        contentDescription = description
        stateDescription = stateDesc
      },
    contentAlignment = Alignment.Center
  ) {
    Icon(
      painter = painterResource(if (isExpanded) R.drawable.symbol_chevron_up_24 else R.drawable.symbol_chevron_down_24),
      contentDescription = null,
      tint = colors.secondaryText,
      modifier = Modifier.size(16.dp)
    )
  }
}

@Composable
private fun InlineTranscriptTranslationSection(
  translationState: InlineTranslationUiState,
  messageKey: Any,
  isExpanded: Boolean,
  onOverflowChanged: (Boolean) -> Unit,
  onHideOrCancel: () -> Unit,
  onRetry: () -> Unit,
  onDismiss: () -> Unit,
  onCopyTranslation: (String) -> Unit,
  onLongPress: (() -> Unit)?,
  colors: InlineVoiceBubbleColors,
  reducedMotion: Boolean
) {
  val currentLongPress by rememberUpdatedState(onLongPress)
  HorizontalDivider(
    thickness = 0.5.dp,
    color = colors.divider.copy(alpha = colors.divider.alpha * 0.70f)
  )

  when (translationState) {
    InlineTranslationUiState.Hidden -> Unit

    InlineTranslationUiState.Pending -> {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        Row(
          modifier = Modifier.weight(1f),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
          CompactInlineSpinner(colors = colors, reducedMotion = reducedMotion, sizeDp = 12)
          Text(
            text = stringResource(R.string.InlineTranslation__header_translating),
            style = MaterialTheme.typography.bodySmall,
            color = colors.secondaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
          )
        }
        CompactTextAction(
          label = stringResource(R.string.InlineTranslation__cancel),
          colors = colors,
          alignment = Alignment.CenterEnd,
          onClick = onHideOrCancel,
          onLongPress = onLongPress
        )
      }
    }

    is InlineTranslationUiState.Translated -> {
      if (translationState.collapsed) {
        val showLabel = stringResource(R.string.InlineTranslation__show)
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .combinedClickable(
              role = Role.Button,
              onClick = onHideOrCancel,
              onLongClick = onLongPress
            )
            .padding(vertical = 2.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
          Icon(
            painter = painterResource(R.drawable.collie_symbol_globe_24),
            contentDescription = null,
            tint = colors.secondaryText,
            modifier = Modifier.size(14.dp)
          )
          Text(
            text = showLabel,
            style = MaterialTheme.typography.bodySmall,
            color = colors.secondaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
        }
      } else {
        var menuOpen by remember(messageKey, translationState.text) { mutableStateOf(false) }
        val placedWidth = remember(messageKey, translationState.text) { intArrayOf(0) }
        val layoutsByWidth = remember(messageKey, translationState.text, isExpanded) { linkedMapOf<Int, TextLayoutResult>() }
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.Bottom,
          horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
          Text(
            text = translationState.text,
            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
            color = colors.primaryText,
            maxLines = if (isExpanded) Int.MAX_VALUE else COLLAPSED_TRANSCRIPT_MAX_LINES,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { layout ->
              layoutsByWidth[layout.size.width] = layout
              if (layoutsByWidth.size > 8) layoutsByWidth.remove(layoutsByWidth.keys.first())
              if (layout.size.width == placedWidth[0] && !isExpanded) {
                onOverflowChanged(layout.hasVisualOverflow)
              }
            },
            modifier = Modifier
              .weight(1f)
              .onGloballyPositioned { coordinates ->
                placedWidth[0] = coordinates.size.width
                layoutsByWidth[placedWidth[0]]?.let { layout ->
                  if (!isExpanded) onOverflowChanged(layout.hasVisualOverflow)
                }
              }
              .then(
                if (onLongPress != null) {
                  Modifier.pointerInput(messageKey, translationState.text) {
                    detectTapGestures(onLongPress = { currentLongPress?.invoke() })
                  }
                } else {
                  Modifier
                }
              )
          )
          Box {
            val hideLabel = stringResource(R.string.InlineTranslation__hide)
            val optionsLabel = stringResource(R.string.InlineTranslation__options)
            Box(
              modifier = Modifier
                .size(22.dp)
                .clip(RoundedCornerShape(6.dp))
                .combinedClickable(
                  role = Role.Button,
                  onClick = onHideOrCancel,
                  onLongClick = { menuOpen = true },
                  onLongClickLabel = optionsLabel
                )
                .semantics {
                  contentDescription = hideLabel
                },
              contentAlignment = Alignment.Center
            ) {
              Icon(
                painter = painterResource(R.drawable.collie_symbol_globe_24),
                contentDescription = null,
                tint = colors.secondaryText,
                modifier = Modifier.size(15.dp)
              )
            }
            DropdownMenu(
              expanded = menuOpen,
              onDismissRequest = { menuOpen = false }
            ) {
              val headerText = translationState.source?.let {
                stringResource(R.string.InlineTranslation__from, Locale.forLanguageTag(it).displayName)
              } ?: stringResource(R.string.InlineTranslation__header_translated)
              DropdownMenuItem(
                text = {
                  Text(
                    text = headerText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                  )
                },
                enabled = false,
                onClick = {}
              )
              DropdownMenuItem(
                text = { Text(stringResource(R.string.conversation_selection__menu_copy)) },
                onClick = {
                  menuOpen = false
                  onCopyTranslation(translationState.text)
                }
              )
              DropdownMenuItem(
                text = { Text(hideLabel) },
                onClick = {
                  menuOpen = false
                  onHideOrCancel()
                }
              )
            }
          }
        }
      }
    }

    InlineTranslationUiState.Unavailable -> {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .clip(RoundedCornerShape(10.dp))
          .background(colors.errorContainer)
          .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
      ) {
        Icon(
          imageVector = SignalIcons.ErrorCircleOutline.imageVector,
          contentDescription = null,
          tint = colors.errorText,
          modifier = Modifier.size(15.dp)
        )
        Text(
          text = stringResource(R.string.InlineTranslation__error_unavailable),
          style = MaterialTheme.typography.bodySmall,
          color = colors.errorText,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier
            .weight(1f)
            .semantics { liveRegion = LiveRegionMode.Polite }
        )
        Box(
          modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(colors.pillContainer)
            .border(0.75.dp, colors.pillBorder, RoundedCornerShape(12.dp))
            .combinedClickable(
              role = Role.Button,
              onClick = onRetry,
              onLongClick = onLongPress
            )
            .padding(horizontal = 8.dp, vertical = 3.dp),
          contentAlignment = Alignment.Center
        ) {
          Text(
            text = stringResource(R.string.InlineTranslation__retry),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = colors.primaryText,
            maxLines = 1
          )
        }
        val dismissLabel = stringResource(R.string.InlineTranslation__dismiss)
        Box(
          modifier = Modifier
            .size(22.dp)
            .clip(RoundedCornerShape(6.dp))
            .combinedClickable(
              role = Role.Button,
              onClick = onDismiss,
              onLongClick = onLongPress
            )
            .semantics { contentDescription = dismissLabel },
          contentAlignment = Alignment.Center
        ) {
          Icon(
            painter = painterResource(CoreUiR.drawable.symbol_x_24),
            contentDescription = null,
            tint = colors.errorText,
            modifier = Modifier.size(14.dp)
          )
        }
      }
    }
  }
}

@Composable
private fun SpeechDogWrongKeyDialog(
  canUseAnyway: Boolean,
  onDontUse: () -> Unit,
  onUseAnyway: () -> Unit
) {
  AlertDialog(
    onDismissRequest = onDontUse,
    title = {
      Text(text = stringResource(R.string.CollieVoiceTranscription__wrong_key_title))
    },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = stringResource(R.string.CollieVoiceTranscription__wrong_key_body))
        if (!canUseAnyway) {
          Text(
            text = stringResource(R.string.CollieVoiceTranscription__wrong_key_blocked),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
          )
        }
      }
    },
    confirmButton = {
      Button(onClick = onDontUse) {
        Text(text = stringResource(R.string.CollieVoiceTranscription__wrong_key_dont_use))
      }
    },
    dismissButton = if (canUseAnyway) {
      {
        TextButton(onClick = onUseAnyway) {
          Text(
            text = stringResource(R.string.CollieVoiceTranscription__wrong_key_use_anyway),
            color = MaterialTheme.colorScheme.error
          )
        }
      }
    } else {
      null
    }
  )
}

@Composable
private fun CompactInlineSpinner(
  colors: InlineVoiceBubbleColors,
  reducedMotion: Boolean,
  sizeDp: Int = 14
) {
  if (reducedMotion) {
    Box(
      modifier = Modifier
        .size((sizeDp - 4).coerceAtLeast(8).dp)
        .clip(CircleShape)
        .background(colors.accent.copy(alpha = 0.55f))
    )
  } else {
    CircularProgressIndicator(
      modifier = Modifier.size(sizeDp.dp),
      strokeWidth = 1.75.dp,
      color = colors.accent,
      trackColor = colors.progressTrack
    )
  }
}

@Composable
private fun CompactErrorCallout(
  message: String,
  colors: InlineVoiceBubbleColors
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(10.dp))
      .background(colors.errorContainer)
      .padding(horizontal = 10.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    Icon(
      painter = SignalIcons.ErrorCircleOutline.painter,
      contentDescription = null,
      tint = colors.errorText,
      modifier = Modifier.size(16.dp)
    )
    Text(
      text = message,
      style = MaterialTheme.typography.bodySmall,
      color = colors.errorText,
      modifier = Modifier
        .weight(1f)
        .semantics { liveRegion = LiveRegionMode.Polite }
    )
  }
}

@Composable
private fun CompactStatusRow(
  label: String,
  colors: InlineVoiceBubbleColors,
  showSpinner: Boolean,
  reducedMotion: Boolean
) {
  Row(
    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    if (showSpinner) {
      CompactInlineSpinner(colors = colors, reducedMotion = reducedMotion)
    }
    Text(
      text = label,
      style = MaterialTheme.typography.bodySmall,
      color = colors.secondaryText,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis
    )
  }
}

@Composable
private fun CompactPillButton(
  label: String,
  icon: SignalIcon?,
  contentDescription: String,
  colors: InlineVoiceBubbleColors,
  onClick: () -> Unit,
  onLongPress: (() -> Unit)? = null
) {
  Box(
    modifier = Modifier
      .heightIn(min = 30.dp)
      .clip(RoundedCornerShape(15.dp))
      .combinedClickable(role = Role.Button, onClick = onClick, onLongClick = onLongPress)
      .semantics { this.contentDescription = contentDescription },
    contentAlignment = Alignment.CenterStart
  ) {
    Row(
      modifier = Modifier
        .clip(RoundedCornerShape(15.dp))
        .background(colors.pillContainer)
        .border(0.75.dp, colors.pillBorder, RoundedCornerShape(15.dp))
        .padding(horizontal = 10.dp, vertical = 5.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
      if (icon != null) {
        Icon(
          painter = icon.painter,
          contentDescription = null,
          tint = colors.accent,
          modifier = Modifier.size(14.dp)
        )
      }
      Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Medium,
        color = colors.primaryText,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }
  }
}

@Composable
private fun CompactTextAction(
  label: String,
  colors: InlineVoiceBubbleColors,
  onClick: () -> Unit,
  alignment: Alignment = Alignment.CenterStart,
  contentDescription: String? = null,
  onLongPress: (() -> Unit)? = null
) {
  val startPad = if (alignment == Alignment.CenterEnd) 8.dp else 0.dp
  val endPad = if (alignment == Alignment.CenterStart) 8.dp else 0.dp
  Box(
    modifier = Modifier
      .defaultMinSize(minWidth = 40.dp, minHeight = 24.dp)
      .clip(RoundedCornerShape(6.dp))
      .combinedClickable(role = Role.Button, onClick = onClick, onLongClick = onLongPress)
      .semantics {
        if (contentDescription != null) {
          this.contentDescription = contentDescription
        }
      },
    contentAlignment = alignment
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelMedium,
      fontWeight = FontWeight.Medium,
      color = colors.accent,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.padding(start = startPad, end = endPad, top = 2.dp, bottom = 2.dp)
    )
  }
}

@Composable
private fun CompactProgressBar(
  progress: Float?,
  description: String,
  colors: InlineVoiceBubbleColors,
  reducedMotion: Boolean
) {
  val barModifier = Modifier
    .fillMaxWidth()
    .height(3.dp)
    .clip(RoundedCornerShape(2.dp))
    .semantics { contentDescription = description }

  when {
    progress != null -> {
      LinearProgressIndicator(
        progress = { progress.coerceIn(0f, 1f) },
        color = colors.accent,
        trackColor = colors.progressTrack,
        strokeCap = StrokeCap.Round,
        drawStopIndicator = {},
        modifier = barModifier
      )
    }

    reducedMotion -> {
      // Static calm track when reduced motion is enabled instead of continuous looping animation.
      Box(
        modifier = barModifier.background(colors.progressTrack)
      ) {
        Box(
          modifier = Modifier
            .fillMaxWidth(0.35f)
            .height(3.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(colors.accent.copy(alpha = 0.65f))
        )
      }
    }

    else -> {
      LinearProgressIndicator(
        color = colors.accent,
        trackColor = colors.progressTrack,
        strokeCap = StrokeCap.Round,
        modifier = barModifier
      )
    }
  }
}

internal fun copySensitiveTranscript(context: Context, text: String) {
  val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
  val clip = ClipData.newPlainText(context.getString(R.string.CollieVoiceTranscription__transcript), text)
  clip.description.extras = PersistableBundle().apply {
    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
  }
  clipboard.setPrimaryClip(clip)
}
