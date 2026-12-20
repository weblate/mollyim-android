/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.transcription

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.thoughtcrime.securesms.R

private const val COLLAPSED_SEGMENT_LIMIT = 2
private const val COLLAPSED_SEGMENT_CHAR_LIMIT = 320

/** A transcript fragment. [timestampMs] must come from the transcription result, if present. */
data class VoiceTranscriptSegment(
  val text: String,
  val timestampMs: Long? = null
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
  data object Unavailable : VoiceModelState
}

/**
 * Reusable inline voice-note transcription presentation. Transcript values are supplied by the
 * conversation-scoped owner and are held only in this composition; this component persists no
 * transcript or expansion state.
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
  transcriptionBusy: Boolean = false
) {
  val context = LocalContext.current
  var localExpanded by remember(messageKey) { mutableStateOf(false) }
  val isExpanded = expanded ?: localExpanded
  val setExpanded: (Boolean) -> Unit = { localExpanded = it; onExpandedChange?.invoke(it) }
  var choosingModel by remember(messageKey) { mutableStateOf(false) }
  val completedSegments = when (state) {
    is VoiceTranscriptionState.Running -> emptyList()
    is VoiceTranscriptionState.Complete -> state.segments
    else -> emptyList()
  }.filter { it.text.isNotBlank() }
  val canTranscribe = modelState == VoiceModelState.Ready && state !is VoiceTranscriptionState.Running && !transcriptionBusy
  val finalText = (state as? VoiceTranscriptionState.Complete)?.fullText?.takeIf { it.isNotBlank() }
  val showFinalSeparately = finalText != null && completedSegments.joinToString("") { it.text } != finalText

  Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    when (modelState) {
      VoiceModelState.Checking -> Text(stringResource(R.string.CollieVoiceTranscription__checking_model), style = MaterialTheme.typography.bodySmall)
      VoiceModelState.NotInstalled -> if (choosingModel) {
        Text(stringResource(R.string.CollieVoiceTranscription__model_choice_description), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.CollieVoiceTranscription__model_attribution), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = onInstallModel) { Text(stringResource(R.string.CollieVoiceTranscription__download_model)) }
        TextButton(onClick = onImportModel) { Text(stringResource(R.string.CollieVoiceTranscription__import_model)) }
        TextButton(onClick = { choosingModel = false }) { Text(stringResource(R.string.CollieVoiceTranscription__cancel)) }
      } else {
        ModelAction(
          text = stringResource(R.string.CollieVoiceTranscription__install_model),
          description = stringResource(R.string.CollieVoiceTranscription__install_model_description),
          onClick = { choosingModel = true }
        )
      }
      is VoiceModelState.Installing -> {
        Text(stringResource(R.string.CollieVoiceTranscription__installing_model), style = MaterialTheme.typography.bodySmall)
        Progress(modelState.progress, stringResource(R.string.CollieVoiceTranscription__installing_model))
        if (modelState.canPause && onPauseModelInstall != null) {
          TextButton(onClick = onPauseModelInstall) { Text(stringResource(R.string.CollieVoiceTranscription__pause)) }
        }
        if (!modelState.activating) TextButton(onClick = onCancelModelInstall, modifier = Modifier.semantics { contentDescription = context.getString(R.string.CollieVoiceTranscription__cancel_model_install) }) {
          Text(stringResource(R.string.CollieVoiceTranscription__cancel))
        }
      }
      VoiceModelState.Paused -> {
        Text(stringResource(R.string.CollieVoiceTranscription__model_paused), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = onResumeModelInstall) { Text(stringResource(R.string.CollieVoiceTranscription__resume)) }
        TextButton(onClick = onCancelModelInstall) { Text(stringResource(R.string.CollieVoiceTranscription__cancel)) }
      }
      VoiceModelState.Ready -> Unit
      VoiceModelState.Unavailable -> {
        Text(stringResource(R.string.CollieVoiceTranscription__model_unavailable), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = onManageModel) { Text(stringResource(R.string.CollieVoiceTranscription__manage_model)) }
      }
    }

    when (state) {
      VoiceTranscriptionState.Idle -> {
        if (canTranscribe) {
          OutlinedButton(onClick = onTranscribe, modifier = Modifier.semantics { contentDescription = context.getString(R.string.CollieVoiceTranscription__transcribe) }) {
            Text(stringResource(R.string.CollieVoiceTranscription__transcribe))
          }
        }
      }
      is VoiceTranscriptionState.Running -> {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(stringResource(R.string.CollieVoiceTranscription__transcribing), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
          // Kept as a text control so cancellation remains visible and understandable to TalkBack.
          TextButton(onClick = onCancel) { Text(stringResource(R.string.CollieVoiceTranscription__cancel)) }
        }
        Progress(state.progress, stringResource(R.string.CollieVoiceTranscription__transcribing))
        val liveText = state.streamingText
        if (liveText.isNotBlank()) {
          Text(
            text = liveText,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }
      is VoiceTranscriptionState.Complete -> if (completedSegments.isEmpty() && finalText == null) {
        Text(stringResource(R.string.CollieVoiceTranscription__no_speech), style = MaterialTheme.typography.bodySmall)
      }
      VoiceTranscriptionState.Failed -> {
        Text(stringResource(R.string.CollieVoiceTranscription__failed), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        if (!transcriptionBusy && modelState != VoiceModelState.Checking) TextButton(onClick = onTranscribe) { Text(stringResource(R.string.CollieVoiceTranscription__retry)) }
      }
    }

    if (completedSegments.isNotEmpty() || finalText != null) {
      Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          Text(stringResource(R.string.CollieVoiceTranscription__transcript), style = MaterialTheme.typography.labelLarge)
          Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { copySensitiveTranscript(context, finalText ?: completedSegments.joinToString(separator = "\n") { it.text }) }) {
              Text(stringResource(R.string.CollieVoiceTranscription__copy))
            }
            TextButton(onClick = { setExpanded(!isExpanded) }, modifier = Modifier.semantics {
              contentDescription = context.getString(if (isExpanded) R.string.CollieVoiceTranscription__collapse else R.string.CollieVoiceTranscription__expand)
            }) {
              Text(stringResource(if (isExpanded) R.string.CollieVoiceTranscription__collapse else R.string.CollieVoiceTranscription__expand))
            }
          }
          if (finalText != null && showFinalSeparately) {
            Text(if (isExpanded || finalText.length <= COLLAPSED_SEGMENT_CHAR_LIMIT) finalText else finalText.take(COLLAPSED_SEGMENT_CHAR_LIMIT).trimEnd() + "…", style = MaterialTheme.typography.bodyMedium)
            if (completedSegments.isNotEmpty()) Text(stringResource(R.string.CollieVoiceTranscription__time_markers), style = MaterialTheme.typography.labelMedium)
          }
          val shown = if (isExpanded) {
            completedSegments
          } else {
            completedSegments.take(COLLAPSED_SEGMENT_LIMIT).map { segment ->
              if (segment.text.length > COLLAPSED_SEGMENT_CHAR_LIMIT) {
                segment.copy(text = segment.text.take(COLLAPSED_SEGMENT_CHAR_LIMIT).trimEnd() + "…")
              } else {
                segment
              }
            }
          }
          shown.forEach { segment ->
            val timestamp = segment.timestampMs
            if (timestamp != null && timestamp >= 0L) {
              Row(
                modifier = Modifier
                  .fillMaxWidth()
                  .clickable(role = Role.Button, onClickLabel = context.getString(R.string.CollieVoiceTranscription__seek_at, formatTimestamp(timestamp))) { onSeekToTimestamp(timestamp) }
                  .heightIn(min = 48.dp)
                  .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
              ) {
                Text(formatTimestamp(timestamp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                Text(segment.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
              }
            } else {
              Text(segment.text, style = MaterialTheme.typography.bodyMedium)
            }
          }
          val hasMore = (finalText?.length ?: 0) > COLLAPSED_SEGMENT_CHAR_LIMIT || completedSegments.size > COLLAPSED_SEGMENT_LIMIT || completedSegments.any { it.text.length > COLLAPSED_SEGMENT_CHAR_LIMIT }
          if (!isExpanded && hasMore) {
            TextButton(onClick = { setExpanded(true) }) { Text(stringResource(R.string.CollieVoiceTranscription__show_more)) }
          }
        }
      }
    }
  }
}

@Composable
private fun ModelAction(text: String, description: String, onClick: () -> Unit) {
  OutlinedButton(onClick = onClick, modifier = Modifier.semantics { contentDescription = description }) { Text(text) }
}

@Composable
private fun Progress(progress: Float?, description: String) {
  if (progress == null) {
    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().semantics { contentDescription = description })
  } else {
    LinearProgressIndicator(
      progress = { progress.coerceIn(0f, 1f) },
      modifier = Modifier.fillMaxWidth().semantics { contentDescription = description }
    )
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

private fun formatTimestamp(timestampMs: Long): String {
  val totalSeconds = timestampMs / 1_000L
  val minutes = totalSeconds / 60L
  val seconds = totalSeconds % 60L
  return "%d:%02d".format(minutes, seconds)
}
