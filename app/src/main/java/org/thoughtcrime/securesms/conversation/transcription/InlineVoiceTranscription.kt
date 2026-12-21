/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

@file:OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)

package org.thoughtcrime.securesms.conversation.transcription

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.signal.core.ui.compose.BottomSheets
import org.signal.core.ui.compose.SignalIcon
import org.signal.core.ui.compose.SignalIcons
import org.thoughtcrime.securesms.R
import kotlin.math.roundToInt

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
  data object NotInstalled : VoiceModelState
  data class Installing(val progress: Float? = null, val canPause: Boolean = false, val activating: Boolean = false) : VoiceModelState
  data object Paused : VoiceModelState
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
    divider = scheme.outlineVariant.copy(alpha = 0.65f),
    accent = scheme.primary,
    pillContainer = scheme.surfaceContainerHighest.copy(alpha = 0.72f),
    pillBorder = scheme.outlineVariant.copy(alpha = 0.85f),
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
      divider = bodyTextColor.copy(alpha = 0.20f),
      accent = bodyTextColor,
      pillContainer = bodyTextColor.copy(alpha = 0.14f),
      pillBorder = bodyTextColor.copy(alpha = 0.28f),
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
    divider = bodyTextColor.copy(alpha = 0.18f),
    accent = bodyTextColor,
    pillContainer = bodyTextColor.copy(alpha = 0.10f),
    pillBorder = bodyTextColor.copy(alpha = 0.24f),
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
  onInstallModel: () -> Unit,
  onCancelModelInstall: () -> Unit,
  onManageModel: () -> Unit,
  onImportModel: () -> Unit,
  onResumeModelInstall: () -> Unit,
  messageKey: Any,
  modifier: Modifier = Modifier,
  onPauseModelInstall: (() -> Unit)? = null,
  expanded: Boolean? = null,
  onExpandedChange: ((Boolean) -> Unit)? = null,
  transcriptionBusy: Boolean = false,
  playbackPositionMs: Long? = null,
  colors: InlineVoiceBubbleColors = defaultInlineVoiceBubbleColors(),
  showTopDivider: Boolean = false,
  reducedMotion: Boolean = rememberReducedMotion()
) {
  val context = LocalContext.current
  var localExpanded by remember(messageKey) { mutableStateOf(false) }
  val isExpanded = expanded ?: localExpanded
  val setExpanded: (Boolean) -> Unit = { localExpanded = it; onExpandedChange?.invoke(it) }
  var choosingModel by remember(messageKey) { mutableStateOf(false) }
  var copiedRecently by remember(messageKey) { mutableStateOf(false) }

  LaunchedEffect(modelState, messageKey) {
    if (modelState != VoiceModelState.NotInstalled && choosingModel) {
      choosingModel = false
    }
  }

  LaunchedEffect(copiedRecently, messageKey) {
    if (copiedRecently) {
      delay(1_500L)
      copiedRecently = false
    }
  }

  val presentation = remember(state) {
    when (state) {
      is VoiceTranscriptionState.Complete -> buildVoiceTranscriptPresentation(state.segments, state.fullText)
      else -> null
    }
  }

  val canTranscribe = modelState == VoiceModelState.Ready && state !is VoiceTranscriptionState.Running && !transcriptionBusy
  val hasModelUi = modelState != VoiceModelState.Ready
  val hasStateUi = when (state) {
    VoiceTranscriptionState.Idle -> canTranscribe
    is VoiceTranscriptionState.Running -> true
    is VoiceTranscriptionState.Complete -> true
    VoiceTranscriptionState.Failed -> true
  }

  if (!hasModelUi && !hasStateUi) {
    return
  }

  Column(
    modifier = modifier
      .fillMaxWidth()
      .padding(top = if (showTopDivider) 4.dp else 0.dp, bottom = 2.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp)
  ) {
    if (showTopDivider) {
      HorizontalDivider(
        thickness = 1.dp,
        color = colors.divider,
        modifier = Modifier.padding(bottom = 2.dp)
      )
    }

    when (modelState) {
      VoiceModelState.Checking -> {
        CompactStatusRow(
          label = stringResource(R.string.CollieVoiceTranscription__checking_model),
          colors = colors,
          showSpinner = true,
          reducedMotion = reducedMotion
        )
      }

      VoiceModelState.NotInstalled -> {
        CompactPillButton(
          label = stringResource(R.string.CollieVoiceTranscription__install_model_short),
          icon = SignalIcons.TextSquare,
          contentDescription = stringResource(R.string.CollieVoiceTranscription__install_model_description),
          colors = colors,
          onClick = { choosingModel = true }
        )
      }

      is VoiceModelState.Installing -> {
        val statusLabel = stringResource(
          if (modelState.activating) R.string.CollieVoiceTranscription__activating_model
          else R.string.CollieVoiceTranscription__installing_model
        )
        val percent = modelState.progress?.takeIf { !modelState.activating }?.let {
          "${(it.coerceIn(0f, 1f) * 100f).roundToInt()}%"
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            Text(
              text = statusLabel,
              style = MaterialTheme.typography.bodySmall,
              color = colors.secondaryText,
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier
                .weight(1f)
                .semantics { liveRegion = LiveRegionMode.Polite }
            )
            if (percent != null) {
              Text(
                text = percent,
                style = MaterialTheme.typography.labelSmall,
                color = colors.secondaryText
              )
            }
          }
          CompactProgressBar(
            progress = if (modelState.activating) null else modelState.progress,
            description = statusLabel,
            colors = colors,
            reducedMotion = reducedMotion
          )
          val showPause = modelState.canPause && onPauseModelInstall != null
          val showCancel = !modelState.activating
          if (showPause || showCancel) {
            FlowRow(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(4.dp),
              verticalArrangement = Arrangement.spacedBy(0.dp)
            ) {
              if (showPause) {
                CompactTextAction(
                  label = stringResource(R.string.CollieVoiceTranscription__pause),
                  colors = colors,
                  onClick = { onPauseModelInstall?.invoke() }
                )
              }
              if (showCancel) {
                CompactTextAction(
                  label = stringResource(R.string.CollieVoiceTranscription__cancel),
                  contentDescription = stringResource(R.string.CollieVoiceTranscription__cancel_model_install),
                  colors = colors,
                  onClick = onCancelModelInstall
                )
              }
            }
          }
        }
      }

      VoiceModelState.Paused -> {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            text = stringResource(R.string.CollieVoiceTranscription__model_paused),
            style = MaterialTheme.typography.bodySmall,
            color = colors.secondaryText,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
          )
          FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp)
          ) {
            CompactTextAction(
              label = stringResource(R.string.CollieVoiceTranscription__resume),
              colors = colors,
              onClick = onResumeModelInstall
            )
            CompactTextAction(
              label = stringResource(R.string.CollieVoiceTranscription__cancel),
              contentDescription = stringResource(R.string.CollieVoiceTranscription__cancel_model_install),
              colors = colors,
              onClick = onCancelModelInstall
            )
          }
        }
      }

      VoiceModelState.Ready -> Unit

      VoiceModelState.Busy -> {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            text = stringResource(R.string.CollieVoiceTranscription__model_busy),
            style = MaterialTheme.typography.bodySmall,
            color = colors.secondaryText,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
          )
          CompactTextAction(
            label = stringResource(R.string.CollieVoiceTranscription__retry),
            colors = colors,
            onClick = onManageModel
          )
        }
      }

      VoiceModelState.Unavailable -> {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            text = stringResource(R.string.CollieVoiceTranscription__model_unavailable),
            style = MaterialTheme.typography.bodySmall,
            color = colors.secondaryText,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
          )
          CompactTextAction(
            label = stringResource(R.string.CollieVoiceTranscription__manage_model),
            colors = colors,
            onClick = onManageModel
          )
        }
      }
    }

    when (state) {
      VoiceTranscriptionState.Idle -> {
        if (canTranscribe) {
          CompactPillButton(
            label = stringResource(R.string.CollieVoiceTranscription__transcribe_short),
            icon = SignalIcons.TextSquare,
            contentDescription = stringResource(R.string.CollieVoiceTranscription__transcribe),
            colors = colors,
            onClick = onTranscribe
          )
        }
      }

      is VoiceTranscriptionState.Running -> {
        val statusDescription = stringResource(R.string.CollieVoiceTranscription__transcribing)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
          ) {
            Text(
              text = stringResource(R.string.CollieVoiceTranscription__transcribing_short),
              style = MaterialTheme.typography.bodySmall,
              color = colors.secondaryText,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier
                .weight(1f)
                .semantics {
                  contentDescription = statusDescription
                  liveRegion = LiveRegionMode.Polite
                }
            )
            // Kept as visible text with a 48dp touch target so cancellation is always obvious.
            CompactTextAction(
              label = stringResource(R.string.CollieVoiceTranscription__cancel),
              colors = colors,
              onClick = onCancel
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

      is VoiceTranscriptionState.Complete -> {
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
            playbackPositionMs = playbackPositionMs,
            onSeekToTimestamp = onSeekToTimestamp,
            copiedRecently = copiedRecently,
            onCopy = {
              copySensitiveTranscript(context, presentation.canonicalText)
              copiedRecently = true
            },
            colors = colors,
            reducedMotion = reducedMotion
          )
        }
      }

      VoiceTranscriptionState.Failed -> {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(8.dp))
              .background(colors.errorContainer)
              .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            Icon(
              painter = SignalIcons.ErrorCircleOutline.painter,
              contentDescription = null,
              tint = colors.errorText,
              modifier = Modifier.size(16.dp)
            )
            Text(
              text = stringResource(R.string.CollieVoiceTranscription__failed),
              style = MaterialTheme.typography.bodySmall,
              color = colors.errorText,
              modifier = Modifier
                .weight(1f)
                .semantics { liveRegion = LiveRegionMode.Polite }
            )
          }
          if (!transcriptionBusy && modelState != VoiceModelState.Checking) {
            CompactTextAction(
              label = stringResource(R.string.CollieVoiceTranscription__retry),
              colors = colors,
              onClick = onTranscribe
            )
          }
        }
      }
    }
  }

  if (choosingModel && modelState == VoiceModelState.NotInstalled) {
    VoiceModelOnboardingSheet(
      onDismiss = { choosingModel = false },
      onDownload = {
        choosingModel = false
        onInstallModel()
      },
      onImport = {
        choosingModel = false
        onImportModel()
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
  playbackPositionMs: Long?,
  onSeekToTimestamp: (Long) -> Unit,
  copiedRecently: Boolean,
  onCopy: () -> Unit,
  colors: InlineVoiceBubbleColors,
  reducedMotion: Boolean
) {
  val context = LocalContext.current
  // Only publish the placed layout. Draw observes it so a change refreshes the highlight
  // without letting provisional measurements drive composition or layout.
  val textLayoutResult = remember(messageKey, presentation.canonicalText) { mutableStateOf<TextLayoutResult?>(null) }
  val currentSeek by rememberUpdatedState(onSeekToTimestamp)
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

  val annotatedText = remember(presentation.canonicalText, activeSegment) {
    buildAnnotatedString {
      append(presentation.canonicalText)
      if (activeSegment != null) {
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

  val canExpand = presentation.exceedsCollapsedThreshold || textOverflowsCollapsed
  // Compose can measure a row at provisional widths before placing it in the bubble.
  // Only the placed width may decide whether the transcript actually overflows.
  val placedWidth = remember(messageKey, presentation.canonicalText) { intArrayOf(0) }
  val layoutsByWidth = remember(messageKey, annotatedText, isExpanded) { linkedMapOf<Int, TextLayoutResult>() }
  val visibleMarkers = if (isExpanded) {
    presentation.seekMarkers
  } else {
    presentation.seekMarkers.take(COLLAPSED_MARKER_LIMIT)
  }
  val activeMarkerTimestamp = activeSegment?.startMs

  Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
    val textModifier = Modifier
      .fillMaxWidth()
      .padding(top = 2.dp)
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
        if (seekableAligned.isNotEmpty()) {
          Modifier.pointerInput(seekableAligned, messageKey, presentation.canonicalText) {
            detectTapGestures { tapOffset ->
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

    if (visibleMarkers.isNotEmpty()) {
      val markerScroll = key(messageKey) { rememberScrollState() }
      Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(markerScroll),
        horizontalArrangement = Arrangement.spacedBy(2.dp)
      ) {
        visibleMarkers.forEach { marker ->
          val isActiveMarker = activeMarkerTimestamp != null && activeMarkerTimestamp == marker.timestampMs
          TimestampChip(
            marker = marker,
            isActive = isActiveMarker,
            colors = colors,
            onClick = { onSeekToTimestamp(marker.timestampMs) }
          )
        }
      }
    }

    FlowRow(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(2.dp),
      verticalArrangement = Arrangement.spacedBy(0.dp)
    ) {
      CompactUtilityChip(
        label = stringResource(if (copiedRecently) R.string.CollieVoiceTranscription__copied else R.string.CollieVoiceTranscription__copy),
        icon = if (copiedRecently) SignalIcons.Check else SignalIcons.Copy,
        contentDescription = stringResource(R.string.CollieVoiceTranscription__copy_transcript),
        stateDescription = if (copiedRecently) stringResource(R.string.CollieVoiceTranscription__copied) else null,
        colors = colors,
        onClick = onCopy
      )

      if (canExpand || isExpanded) {
        CompactUtilityChip(
          label = stringResource(if (isExpanded) R.string.CollieVoiceTranscription__show_less_short else R.string.CollieVoiceTranscription__show_more_short),
          icon = null,
          contentDescription = stringResource(if (isExpanded) R.string.CollieVoiceTranscription__collapse else R.string.CollieVoiceTranscription__expand),
          stateDescription = stringResource(if (isExpanded) R.string.CollieVoiceTranscription__expanded_state else R.string.CollieVoiceTranscription__collapsed_state),
          colors = colors,
          onClick = { onExpandedChange(!isExpanded) }
        )
      }
    }
  }
}

@Composable
private fun VoiceModelOnboardingSheet(
  onDismiss: () -> Unit,
  onDownload: () -> Unit,
  onImport: () -> Unit
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  BottomSheets.BottomSheet(
    onDismissRequest = onDismiss,
    sheetState = sheetState
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .verticalScroll(rememberScrollState())
        .navigationBarsPadding()
        .padding(horizontal = 24.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        Surface(
          shape = CircleShape,
          color = MaterialTheme.colorScheme.primaryContainer,
          contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        ) {
          Icon(
            painter = SignalIcons.TextSquare.painter,
            contentDescription = null,
            modifier = Modifier.padding(10.dp).size(20.dp)
          )
        }
        Text(
          text = stringResource(R.string.CollieVoiceTranscription__model_sheet_title),
          style = MaterialTheme.typography.titleMedium,
          color = MaterialTheme.colorScheme.onSurface
        )
      }

      Text(
        text = stringResource(R.string.CollieVoiceTranscription__model_choice_description),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )

      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
          onClick = onDownload,
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        ) {
          Text(stringResource(R.string.CollieVoiceTranscription__download_model))
        }
        OutlinedButton(
          onClick = onImport,
          modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        ) {
          Text(stringResource(R.string.CollieVoiceTranscription__import_model))
        }
      }

      Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
      ) {
        Text(
          text = stringResource(R.string.CollieVoiceTranscription__model_attribution),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.fillMaxWidth().padding(12.dp)
        )
      }

      TextButton(
        onClick = onDismiss,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
      ) {
        Text(stringResource(R.string.CollieVoiceTranscription__cancel))
      }
    }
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
    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    if (showSpinner) {
      if (reducedMotion) {
        Box(
          modifier = Modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(colors.accent.copy(alpha = 0.55f))
        )
      } else {
        CircularProgressIndicator(
          modifier = Modifier.size(14.dp),
          strokeWidth = 1.75.dp,
          color = colors.accent,
          trackColor = colors.progressTrack
        )
      }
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
  icon: SignalIcon,
  contentDescription: String,
  colors: InlineVoiceBubbleColors,
  onClick: () -> Unit
) {
  Box(
    modifier = Modifier
      .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
      .clip(RoundedCornerShape(12.dp))
      .clickable(role = Role.Button, onClick = onClick)
      .semantics { this.contentDescription = contentDescription },
    contentAlignment = Alignment.CenterStart
  ) {
    Row(
      modifier = Modifier
        .clip(RoundedCornerShape(10.dp))
        .background(colors.pillContainer)
        .border(1.dp, colors.pillBorder, RoundedCornerShape(10.dp))
        .padding(horizontal = 10.dp, vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      Icon(
        painter = icon.painter,
        contentDescription = null,
        tint = colors.accent,
        modifier = Modifier.size(15.dp)
      )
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
  contentDescription: String? = null
) {
  Box(
    modifier = Modifier
      .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
      .clip(RoundedCornerShape(10.dp))
      .clickable(role = Role.Button, onClick = onClick)
      .semantics {
        if (contentDescription != null) {
          this.contentDescription = contentDescription
        }
      },
    contentAlignment = Alignment.Center
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelMedium,
      fontWeight = FontWeight.Medium,
      color = colors.accent,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
    )
  }
}

@Composable
private fun TimestampChip(
  marker: VoiceTimestampMarker,
  isActive: Boolean,
  colors: InlineVoiceBubbleColors,
  onClick: () -> Unit
) {
  val seekDescription = stringResource(R.string.CollieVoiceTranscription__seek_at, marker.formatted)
  val playingState = stringResource(R.string.CollieVoiceTranscription__playing_segment)
  val containerColor = if (isActive) colors.activePillContainer else colors.pillContainer
  val borderColor = if (isActive) colors.activePillBorder else colors.pillBorder
  val textColor = if (isActive) colors.primaryText else colors.accent

  Box(
    modifier = Modifier
      .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
      .clip(RoundedCornerShape(10.dp))
      .clickable(role = Role.Button, onClickLabel = seekDescription, onClick = onClick)
      .semantics {
        contentDescription = seekDescription
        selected = isActive
        if (isActive) {
          stateDescription = playingState
        }
      },
    contentAlignment = Alignment.Center
  ) {
    Box(
      modifier = Modifier
        .clip(RoundedCornerShape(8.dp))
        .background(containerColor)
        .border(1.dp, borderColor, RoundedCornerShape(8.dp))
        .padding(horizontal = 8.dp, vertical = 4.dp),
      contentAlignment = Alignment.Center
    ) {
      Text(
        text = marker.formatted,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
        color = textColor,
        maxLines = 1
      )
    }
  }
}

@Composable
private fun CompactUtilityChip(
  label: String,
  icon: SignalIcon?,
  contentDescription: String,
  stateDescription: String?,
  colors: InlineVoiceBubbleColors,
  onClick: () -> Unit
) {
  Box(
    modifier = Modifier
      .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
      .clip(RoundedCornerShape(10.dp))
      .clickable(role = Role.Button, onClick = onClick)
      .semantics {
        this.contentDescription = contentDescription
        if (stateDescription != null) {
          this.stateDescription = stateDescription
        }
      },
    contentAlignment = Alignment.Center
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      if (icon != null) {
        Icon(
          painter = icon.painter,
          contentDescription = null,
          tint = colors.secondaryText,
          modifier = Modifier.size(14.dp)
        )
      }
      Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Medium,
        color = colors.secondaryText,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }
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

private fun copySensitiveTranscript(context: Context, text: String) {
  val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
  val clip = ClipData.newPlainText(context.getString(R.string.CollieVoiceTranscription__transcript), text)
  clip.description.extras = PersistableBundle().apply {
    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
  }
  clipboard.setPrimaryClip(clip)
}
