/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.compose.theme.SignalTheme
import org.signal.core.util.concurrent.SignalExecutors
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.voice.VoiceNotePlaybackState
import org.thoughtcrime.securesms.conversation.translation.InlineTranslationRowView
import org.thoughtcrime.securesms.conversation.translation.InlineTranslationUiState
import org.thoughtcrime.securesms.database.DatabaseObserver
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.service.KeyCachingService

/** Small boundary around the conversation's companion connection. */
internal interface InlineVoiceController : AutoCloseable {
  val state: StateFlow<SpeechDogState>
  fun bind()
  fun transcribe(source: VoiceNoteSource)
  fun retry()
  fun allowUnofficial(wrongKey: SpeechDogState.WrongKey): Boolean
}

/** Narrow in-memory bridge from completed voice transcripts to conversation-scoped translation. */
internal interface VoiceTranscriptTranslationBridge {
  fun bindTranscript(
    root: View,
    output: InlineTranslationRowView,
    source: VoiceNoteSource,
    sender: RecipientId?,
    isOutgoing: Boolean,
    transcript: String?
  )
  fun unbindTranscript(root: View)
  fun invalidateSource(source: VoiceNoteSource)
  fun clearTranscripts()
}

private class RealInlineVoiceController(context: Context) : InlineVoiceController {
  private val delegate = SpeechDogController(context, SignalExecutors.BOUNDED)
  override val state get() = delegate.state
  override fun bind() = delegate.bind()
  override fun transcribe(source: VoiceNoteSource) = delegate.transcribe(source)
  override fun retry() = delegate.retry()
  override fun allowUnofficial(wrongKey: SpeechDogState.WrongKey): Boolean = delegate.allowUnofficial(wrongKey)
  override fun close() = delegate.close()
}

internal fun launchSpeechDog(context: Context) {
  val intent = context.packageManager.getLaunchIntentForPackage(SpeechDogIdentity.PACKAGE) ?: return
  if (context !is Activity) {
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
  }
  runCatching { context.startActivity(intent) }
}

/** Owns transcript state for one conversation view, never for a recycled view holder. */
internal class InlineVoiceRows(
  private val owner: LifecycleOwner,
  private val threadId: Long,
  private val seek: (Uri, Long, Long) -> Unit,
  private val confirmMedia: (() -> Unit) -> Unit = { it() },
  private val configured: Boolean = testConfiguredOverride ?: SpeechDogPolicy.configured().isConfigured(),
  private val playbackToken: (Uri) -> Pair<Long, Long> = { 0L to 0L },
  private val playbackState: LiveData<VoiceNotePlaybackState>? = null,
  private val openSpeechDog: (Context) -> Unit = ::launchSpeechDog,
  private val translationBridge: VoiceTranscriptTranslationBridge? = null,
  private val controllerFactory: (Context) -> InlineVoiceController = { context ->
    testControllerFactory?.invoke(context) ?: RealInlineVoiceController(context)
  }
) : DefaultLifecycleObserver {
  private class Row(
    val source: VoiceNoteSource,
    val senderId: RecipientId?,
    val audioUri: Uri?,
    val view: ComposeView,
    val parent: LinearLayout,
    val isOutgoing: Boolean,
    var attached: Boolean = false
  ) {
    var playbackPositionMs by mutableStateOf<Long?>(null)
    var bodyTextColor by mutableStateOf<Int?>(null)
    var translationState by mutableStateOf<InlineTranslationUiState>(InlineTranslationUiState.Hidden)
    var onTranslationHideOrCancel: () -> Unit = {}
    var onTranslationRetry: () -> Unit = {}
    var onTranslationDismiss: () -> Unit = {}
    val translationOutput = object : InlineTranslationRowView {
      override fun render(
        state: InlineTranslationUiState,
        onHideOrCancel: () -> Unit,
        onRetry: () -> Unit,
        onDismiss: () -> Unit,
        announceResult: Boolean
      ) {
        translationState = state
        onTranslationHideOrCancel = onHideOrCancel
        onTranslationRetry = onRetry
        onTranslationDismiss = onDismiss
        if (announceResult && state is InlineTranslationUiState.Translated && !state.collapsed && view.isAttachedToWindow) {
          view.announceForAccessibility(view.context.getString(R.string.InlineTranslation__ready))
        }
      }
    }
  }
  private val rows = mutableMapOf<View, Row>()
  private val results = mutableMapOf<VoiceNoteSource, VoiceTranscriptionState.Complete>()
  private val expanded = mutableMapOf<VoiceNoteSource, Boolean>()
  private val running = mutableMapOf<VoiceNoteSource, VoiceTranscriptionState.Running>()
  private var failedSource: VoiceNoteSource? = null
  private var model by mutableStateOf<VoiceModelState>(VoiceModelState.Unavailable)
  @VisibleForTesting internal val currentModelState: VoiceModelState get() = model
  private var wrongKeyState: SpeechDogState.WrongKey? = null
  private var activeSource: VoiceNoteSource? = null
  private var controller: InlineVoiceController? = null
  private var collector: Job? = null
  private var generation = 0L
  private var sourceGeneration = 0L
  private var seekGeneration = 0L
  private var pendingSource: VoiceNoteSource? = null
  private var latestPlayback: VoiceNotePlaybackState? = null
  private val clearForLock: () -> Unit = { clear() }
  private val databaseObserver = DatabaseObserver.Observer { invalidateChangedSources() }
  private val playbackObserver = Observer<VoiceNotePlaybackState> { state ->
    latestPlayback = state
    syncPlaybackPositions(state)
  }

  init {
    owner.lifecycle.addObserver(this)
    VoiceTranscriptionUiSessions.register(clearForLock)
    if (CollieFlags.voiceTranscription && configured) {
      AppDependencies.databaseObserver.registerConversationObserver(threadId, databaseObserver)
      AppDependencies.databaseObserver.registerConversationDeleteObserver(threadId, databaseObserver)
      AppDependencies.databaseObserver.registerMessageRemovalObserver(threadId, databaseObserver)
      AppDependencies.databaseObserver.registerAttachmentDeletedObserver(databaseObserver)
      AppDependencies.databaseObserver.registerAttachmentUpdatedObserver(databaseObserver)
      playbackState?.observe(owner, playbackObserver)
    }
  }

  private fun syncPlaybackPositions(state: VoiceNotePlaybackState?) {
    val locked = KeyCachingService.isLocked()
    rows.values.forEach { row ->
      val nextPosition = if (locked) {
        null
      } else {
        resolveScopedPlaybackPositionMs(state, row.source.messageId, row.source.threadId, row.audioUri)
      }
      if (row.playbackPositionMs != nextPosition) {
        row.playbackPositionMs = nextPosition
      }
    }
  }

  private fun invalidateChangedSources() {
    owner.lifecycleScope.launch(Dispatchers.Main) {
      val version = sourceGeneration
      val sources = results.keys + running.keys + expanded.keys + listOfNotNull(activeSource, pendingSource, failedSource) + rows.values.map { it.source }
      val invalid = withContext(Dispatchers.IO) { sources.filterNot { runCatching { it.isCurrent() }.getOrDefault(false) }.toSet() }
      if (version != sourceGeneration || invalid.isEmpty()) return@launch
      invalid.forEach { source ->
        results.remove(source)
        running.remove(source)
        expanded.remove(source)
        if (failedSource == source) failedSource = null
        translationBridge?.invalidateSource(source)
      }
      rows.filterValues { it.source in invalid }.keys.toList().forEach { unbind(it) }
      if (activeSource?.let { it in invalid } == true || pendingSource?.let { it in invalid } == true) resetController() else renderVersion++
    }
  }

  fun bind(root: View, record: MessageRecord) {
    val source = if (CollieFlags.voiceTranscription && configured && !KeyCachingService.isLocked()) VoiceNoteSource.from(record)?.takeIf { it.threadId == threadId } else null
    val audio = root.findViewById<View>(R.id.audio_view)
    val parent = audio?.parent as? LinearLayout
    val resolvedBodyTextColor = root.findViewById<TextView>(R.id.conversation_item_body)?.currentTextColor
    val audioUri = (record as? MmsMessageRecord)?.slideDeck?.audioSlide?.uri
    val existing = rows[root]
    if (source != null && parent != null && existing?.source == source && existing.parent === parent && (!existing.attached || existing.view.parent === parent)) {
      if (existing.bodyTextColor != resolvedBodyTextColor) {
        existing.bodyTextColor = resolvedBodyTextColor
      }
      existing.playbackPositionMs = resolveScopedPlaybackPositionMs(latestPlayback, source.messageId, source.threadId, existing.audioUri)
      if (existing.attached) {
        syncTranscriptTranslation(root, existing)
      }
      return
    }
    unbind(root)
    if (source == null || audio == null || parent == null) return
    val compose = ComposeView(root.context)
    val row = Row(source, record.fromRecipient.id, audioUri, compose, parent, isOutgoing = record.isOutgoing).apply {
      bodyTextColor = resolvedBodyTextColor
      playbackPositionMs = resolveScopedPlaybackPositionMs(latestPlayback, source.messageId, source.threadId, audioUri)
    }
    rows[root] = row
    owner.lifecycleScope.launch {
      val valid = withContext(Dispatchers.IO) { runCatching { source.isCurrent() }.getOrDefault(false) }
      if (rows[root] !== row) return@launch
      if (!valid || KeyCachingService.isLocked()) { unbind(root); return@launch }
      val audioMargins = audio.layoutParams as? ViewGroup.MarginLayoutParams
      val topOffsetPx = (-2 * root.resources.displayMetrics.density).toInt()
      val layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        if (audioMargins != null) {
          marginStart = audioMargins.marginStart
          marginEnd = audioMargins.marginEnd
        }
        topMargin = topOffsetPx
      }
      parent.addView(compose, parent.indexOfChild(audio) + 1, layoutParams)
      row.attached = true
      compose.setContent {
        SignalTheme {
          val state = rowState(source)
          val bubbleColors = bubbleIntegratedVoiceColors(
            bodyTextColor = row.bodyTextColor?.let(::Color),
            isOutgoing = row.isOutgoing
          )
          InlineVoiceTranscription(
            state = state,
            modelState = model,
            messageKey = source,
            onTranscribe = { confirmMedia { withCurrent(root, row) { start(source) } } },
            onCancel = { if (activeSource == source) resetController() },
            onSeekToTimestamp = { position ->
              val uri = row.audioUri
              val request = ++seekGeneration
              if (uri != null) {
                val playbackRequest = playbackToken(uri)
                confirmMedia {
                  withCurrent(root, row) { if (request == seekGeneration && playbackRequest == playbackToken(uri)) seek(uri, source.messageId, position) }
                }
              }
            },
            onOpenSpeechDog = { openSpeechDog(root.context) },
            onManageModel = { if (model == VoiceModelState.Busy || model == VoiceModelState.NeedsModel) controller?.retry() else resetController() },
            onUseAnyway = {
              val pending = wrongKeyState
              if (pending != null && controller?.allowUnofficial(pending) == true) {
                resetController()
              }
            },
            expanded = expanded[source] ?: false,
            onExpandedChange = { expanded[source] = it; renderVersion++ },
            onLongPress = { root.performLongClick() },
            transcriptionBusy = activeSource != null && activeSource != source,
            playbackPositionMs = row.playbackPositionMs,
            colors = bubbleColors,
            showTopDivider = true,
            translationState = row.translationState,
            onTranslationHideOrCancel = { row.onTranslationHideOrCancel() },
            onTranslationRetry = { row.onTranslationRetry() },
            onTranslationDismiss = { row.onTranslationDismiss() },
            onCopyTranslation = { text ->
              if (!KeyCachingService.isLocked()) {
                copySensitiveTranscript(root.context, text)
              }
            }
          )
        }
      }
      syncTranscriptTranslation(root, row)
      if (controller == null) resetController()
    }
  }

  fun transcriptFor(record: MessageRecord): String? {
    if (!CollieFlags.voiceTranscription || !configured || KeyCachingService.isLocked()) return null
    val source = VoiceNoteSource.from(record)?.takeIf { it.threadId == threadId } ?: return null
    val complete = results[source] ?: return null
    return buildVoiceTranscriptPresentation(complete.segments, complete.fullText)?.canonicalText
  }

  fun copyTranscript(context: Context, record: MessageRecord): Boolean {
    val transcript = transcriptFor(record) ?: return false
    copySensitiveTranscript(context, transcript)
    return true
  }

  fun unbind(root: View) {
    rows.remove(root)?.let { row ->
      translationBridge?.unbindTranscript(root)
      row.translationState = InlineTranslationUiState.Hidden
      row.view.disposeComposition()
      (row.view.parent as? ViewGroup)?.removeView(row.view)
      if (KeyCachingService.isLocked()) return@let
      val version = sourceGeneration
      owner.lifecycleScope.launch {
        val valid = withContext(Dispatchers.IO) { runCatching { row.source.isCurrent() }.getOrDefault(false) }
        if (!valid && version == sourceGeneration) {
          results.remove(row.source)
          running.remove(row.source)
          expanded.remove(row.source)
          translationBridge?.invalidateSource(row.source)
          if (activeSource == row.source) resetController() else renderVersion++
        }
      }
    }
  }

  override fun onResume(owner: LifecycleOwner) {
    if (KeyCachingService.isLocked() || !CollieFlags.voiceTranscription || !configured || rows.isEmpty() || activeSource != null) return
    when (model) {
      VoiceModelState.NeedsModel -> controller?.retry()
      VoiceModelState.CompanionNotInstalled,
      VoiceModelState.UpdateRequired,
      is VoiceModelState.WrongKey,
      VoiceModelState.Unavailable -> resetController()
      else -> Unit
    }
  }

  private fun withCurrent(root: View, row: Row, action: () -> Unit) {
    val version = generation
    owner.lifecycleScope.launch {
      val valid = withContext(Dispatchers.IO) { runCatching { row.source.isCurrent() }.getOrDefault(false) }
      if (valid && version == generation && rows[root] === row && !KeyCachingService.isLocked()) action()
      else if (!valid && version == generation && activeSource == row.source) resetController()
    }
  }

  private fun start(source: VoiceNoteSource) {
    if (activeSource != null) return
    val retry = failedSource == source
    activeSource = source
    results.remove(source)
    translationBridge?.invalidateSource(source)
    failedSource = null
    val current = controller
    val reusable = current != null && (current.state.value is SpeechDogState.Ready || current.state.value is SpeechDogState.Result)
    if (!retry && reusable) current.transcribe(source)
    else { pendingSource = source; resetController(keepPending = true) }
  }

  private fun resetController(keepPending: Boolean = false) {
    generation++
    seekGeneration++
    collector?.cancel()
    controller?.close()
    running.clear()
    failedSource = null
    wrongKeyState = null
    renderVersion++
    model = VoiceModelState.Checking
    if (!keepPending) { pendingSource = null; activeSource = null }
    if (KeyCachingService.isLocked() || !CollieFlags.voiceTranscription || rows.isEmpty()) { controller = null; return }
    val next = controllerFactory(rows.values.first().view.context.applicationContext)
    controller = next
    val version = generation
    // bind() publishes Connecting synchronously; do not treat the initial, pre-bind
    // Unavailable value as a failed connection and discard a retry.
    next.bind()
    collector = owner.lifecycleScope.launch {
      next.state.collectLatest { state ->
        val source = when (state) {
          is SpeechDogState.Transcribing -> state.source
          is SpeechDogState.Result -> state.source
          else -> null
        }
        if (source != null) {
          val valid = withContext(Dispatchers.IO) { runCatching { source.isCurrent() }.getOrDefault(false) }
          if (!valid) { if (version == generation) resetController(); return@collectLatest }
        }
        if (version != generation || KeyCachingService.isLocked()) return@collectLatest
        wrongKeyState = state as? SpeechDogState.WrongKey
        model = when (state) {
          SpeechDogState.Connecting -> VoiceModelState.Checking
          SpeechDogState.NotInstalled -> VoiceModelState.CompanionNotInstalled
          is SpeechDogState.UpdateRequired -> VoiceModelState.UpdateRequired
          is SpeechDogState.WrongKey -> VoiceModelState.WrongKey(canUseAnyway = !state.revoked)
          SpeechDogState.NeedsModel -> VoiceModelState.NeedsModel
          SpeechDogState.Ready, is SpeechDogState.Transcribing, is SpeechDogState.Result -> VoiceModelState.Ready
          SpeechDogState.Busy -> VoiceModelState.Busy
          SpeechDogState.Error -> if (activeSource != null || failedSource != null) VoiceModelState.Ready else VoiceModelState.Unavailable
          SpeechDogState.Unavailable -> VoiceModelState.Unavailable
        }
        if (state is SpeechDogState.Result) {
          running.remove(state.source)
          activeSource = null
          val segments = state.segments.map { VoiceTranscriptSegment(it.text, it.startMs, it.endMs) }
          // Streaming previews can be dropped, so never substitute an incomplete preview for the result.
          results[state.source] = if (state.text.isBlank()) {
            VoiceTranscriptionState.Complete(emptyList())
          } else {
            VoiceTranscriptionState.Complete(segments, fullText = state.text)
          }
          syncTranscriptTranslationsForSource(state.source)
        } else if (state == SpeechDogState.Ready) {
          failedSource = null
        } else if (state is SpeechDogState.Transcribing) {
          running[state.source] = VoiceTranscriptionState.Running(streamingText = state.segments.joinToString("") { it.text })
        } else if (state == SpeechDogState.Error || state == SpeechDogState.Unavailable) {
          running.clear()
          failedSource = activeSource
          activeSource = null
          pendingSource = null
        } else if (
          state == SpeechDogState.Busy ||
          state == SpeechDogState.NeedsModel ||
          state == SpeechDogState.NotInstalled ||
          state is SpeechDogState.UpdateRequired ||
          state is SpeechDogState.WrongKey
        ) {
          running.clear()
          if (pendingSource != null) {
            failedSource = pendingSource
          }
          activeSource = null
          pendingSource = null
        }
        renderVersion++
        if (state == SpeechDogState.Ready) {
          pendingSource?.let { pending ->
            val valid = withContext(Dispatchers.IO) { runCatching { pending.isCurrent() }.getOrDefault(false) }
            if (version == generation && pendingSource == pending && activeSource == pending && !KeyCachingService.isLocked() && next.state.value == SpeechDogState.Ready) {
              pendingSource = null
              if (valid) next.transcribe(pending) else resetController()
            }
          }
        }
      }
    }
  }

  private var renderVersion by mutableStateOf(0)
  private fun rowState(source: VoiceNoteSource): VoiceTranscriptionState {
    @Suppress("UNUSED_VARIABLE") val version = renderVersion
    results[source]?.let { return it }
    running[source]?.let { return it }
    return if (failedSource == source) VoiceTranscriptionState.Failed else VoiceTranscriptionState.Idle
  }

  private fun syncTranscriptTranslationsForSource(source: VoiceNoteSource) {
    val bridge = translationBridge ?: return
    val complete = results[source]
    val canonicalText = complete?.let { buildVoiceTranscriptPresentation(it.segments, it.fullText)?.canonicalText }
    if (canonicalText == null) {
      bridge.invalidateSource(source)
      return
    }
    rows.entries.filter { it.value.source == source && it.value.attached }.forEach { (root, row) ->
      bridge.bindTranscript(root, row.translationOutput, source, row.senderId, row.isOutgoing, canonicalText)
    }
  }

  private fun syncTranscriptTranslation(root: View, row: Row) {
    val bridge = translationBridge ?: return
    val complete = results[row.source]
    val canonicalText = complete?.let { buildVoiceTranscriptPresentation(it.segments, it.fullText)?.canonicalText }
    bridge.bindTranscript(root, row.translationOutput, row.source, row.senderId, row.isOutgoing, canonicalText)
  }

  private fun clear() {
    generation++
    sourceGeneration++
    seekGeneration++
    collector?.cancel()
    collector = null
    controller?.close()
    controller = null
    activeSource = null
    pendingSource = null
    wrongKeyState = null
    results.clear()
    expanded.clear()
    running.clear()
    failedSource = null
    latestPlayback = null
    model = VoiceModelState.Unavailable
    translationBridge?.clearTranscripts()
    renderVersion++
    rows.values.forEach { row ->
      row.playbackPositionMs = null
      row.translationState = InlineTranslationUiState.Hidden
      row.view.disposeComposition()
      (row.view.parent as? ViewGroup)?.removeView(row.view)
    }
    rows.clear()
  }

  override fun onDestroy(owner: LifecycleOwner) {
    playbackState?.removeObserver(playbackObserver)
    AppDependencies.databaseObserver.unregisterObserver(databaseObserver)
    VoiceTranscriptionUiSessions.remove(clearForLock)
    clear()
    owner.lifecycle.removeObserver(this)
  }

  companion object {
    @VisibleForTesting
    @Volatile
    internal var testControllerFactory: ((Context) -> InlineVoiceController)? = null

    @VisibleForTesting
    @Volatile
    internal var testConfiguredOverride: Boolean? = null

    @VisibleForTesting
    @Volatile
    internal var testTranslationBridgeFactory: (() -> VoiceTranscriptTranslationBridge)? = null
  }
}
