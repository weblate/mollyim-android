/*
 * Copyright 2026 0cwa
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Rect
import android.view.LayoutInflater
import android.view.View
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.doOnNextLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.util.ThemeUtil
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.conversation.transcription.VoiceNoteSource
import org.thoughtcrime.securesms.conversation.transcription.VoiceTranscriptTranslationBridge
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.model.databaseprotos.BodyRangeList
import org.thoughtcrime.securesms.database.withAttachments
import org.thoughtcrime.securesms.databinding.CollieInlineTranslationBlockBinding
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.mms.ImageSlide
import org.thoughtcrime.securesms.mms.VideoSlide
import org.thoughtcrime.securesms.service.KeyCachingService
import java.util.Collections

internal data class InlineTranslationDismissKey(val id: Long, val revision: Long, val bodyHash: Int) {
  companion object {
    fun from(message: InlineTranslationMessage): InlineTranslationDismissKey =
      InlineTranslationDismissKey(message.id, message.revision, message.body.hashCode())
  }
}

/** Owns translation only for the rows currently visible in this conversation. */
internal class InlineTranslationRows(
  private val recycler: RecyclerView,
  private val owner: LifecycleOwner,
  recipientId: RecipientId,
  private val threadId: Long,
  private val foregroundHost: () -> Boolean,
  private val translateRunner: (suspend (TranslationDirection, InlineTranslationMessage, () -> Boolean, () -> Boolean) -> String?)? = null,
  private val isCurrentInDb: (InlineTranslationMessage) -> Boolean = InlineTranslationMessage::isCurrentInDatabase,
  private val isRowOnScreen: ((View) -> Boolean)? = null,
  private val readDirection: (() -> TranslationDirection?)? = null,
  private val hasWindowFocus: () -> Boolean = recycler::hasWindowFocus,
  private val isEnabled: () -> Boolean = { CollieFlags.inlineTranslation && CollieglotIdentity.configured },
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : DefaultLifecycleObserver, ViewTreeObserver.OnPreDrawListener, ViewTreeObserver.OnWindowFocusChangeListener {
  private val context = recycler.context.applicationContext
  private val identity = CollieglotIdentity(context)
  private val settings = InlineTranslationPreferences(context, recipientId)
  private val scope = owner.lifecycleScope
  private val rows: MutableMap<View, Row> = Collections.synchronizedMap(LinkedHashMap())
  private val dismissedMessages: MutableSet<InlineTranslationDismissKey> = Collections.synchronizedSet(HashSet())
  private val visibleRect = Rect()
  // Queue incoming rows separately so a preview waits behind at most one queued row.
  private val incomingLock = Mutex()
  private val requestLock = Mutex()
  private var session: InlineTranslationSession? = null
  private val sessions = mutableMapOf<TranslationMode, InlineTranslationSession>()
  private val failedModes = mutableSetOf<TranslationMode>()
  private var recoveries = 0
  private var recovery: Job? = null
  private val cache = android.util.LruCache<InlineTranslationMessage, InlineTranslationUiState>(100)
  private val collapsed = mutableSetOf<InlineTranslationDismissKey>()
  private val languages = mutableMapOf<RecipientId, Pair<Long, String>>()
  private var profiles: Map<String, Set<String>>? = null
  private var flags = emptySet<String>()
  internal var onReset: () -> Unit = {}
  internal var onFocusReturned: () -> Unit = {}

  fun replyLanguage(sender: RecipientId?): String? =
    if (sender != null) languages[sender]?.second else languages.values.maxByOrNull { it.first }?.second

  suspend fun detect(body: String, route: TranslationDirection, prior: String? = null): String? {
    val candidates = flags.filter { it.startsWith("source-") }.map { it.removePrefix("source-") }.toSet() + route.source + route.target
    val data = profiles ?: withContext(ioDispatcher) {
      context.assets.open("translation_profiles.txt").bufferedReader().useLines { lines ->
        lines.associate { line -> line.substringBefore(' ') to line.substringAfter(' ').split(' ').toSet() }
      }
    }.also { profiles = it }
    return withContext(Dispatchers.Default) { TranslationHints.detect(body, candidates, data, prior) }
  }

  suspend fun preview(direction: TranslationDirection, body: String, current: () -> Boolean): String? = requestLock.withLock {
    if (!permitted || !current()) return@withLock null
    val remote = getSession(direction.mode) ?: return@withLock null
    remote.translate(direction, body, { true }, { permitted && "preview" in settings.flags() }, current)
      ?.takeIf { remote.revalidate(direction) && current() }
  }
  private var anchoring = false

  /** Keep history under the reader's finger. Reverse layout already pins the newest row. */
  private fun anchorHistory() {
    val layout = recycler.layoutManager as? LinearLayoutManager ?: return
    if (anchoring || recycler.isComputingLayout || recycler.scrollState != RecyclerView.SCROLL_STATE_IDLE ||
      layout.findFirstVisibleItemPosition() <= 0) return
    val position = layout.findLastVisibleItemPosition()
    val anchor = layout.findViewByPosition(position) ?: return
    val top = anchor.top
    anchoring = true
    recycler.doOnNextLayout {
      anchoring = false
      if (recycler.scrollState == RecyclerView.SCROLL_STATE_IDLE && layout.findViewByPosition(position) === anchor) {
        recycler.scrollBy(0, anchor.top - top)
      }
    }
  }

  private var resumed = false
  private var lastDirection: TranslationDirection? = null

  @Volatile
  private var permitted = false

  // A row bound during a fling waits for it to end, and the last fling frame may not draw again.
  private val scrollListener = object : RecyclerView.OnScrollListener() {
    override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
      if (newState == RecyclerView.SCROLL_STATE_IDLE) recyclerView.invalidate()
    }
  }

  private val preferencesListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
    if (key == settings.key || key == null) {
      val updated = settings.flags()
      if (key == settings.key && updated - "preview" == flags - "preview" && activeDirection() == lastDirection) {
        flags = updated
        onReset()
        return@OnSharedPreferenceChangeListener
      }
      flags = updated
      lastDirection = activeDirection()
      recoveries = 0
      reset(clearDismissals = true)
      recycler.invalidate()
    }
  }

  private val packageListener = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      if (intent.data?.schemeSpecificPart != CollieglotIdentity.PACKAGE) return
      recoveries = 0
      reset(clearDismissals = true)
      recycler.invalidate()
    }
  }

  init {
    owner.lifecycle.addObserver(this)
  }

  fun bind(view: View, output: InlineTranslationRowView, record: MessageRecord) {
    val message = InlineTranslationMessage.from(record)?.takeIf { it.threadId == threadId }
    if (message != null && rows[view]?.message == message) return
    unbind(view)
    cache.snapshot().keys.filter { it.id == record.id && it != message }.forEach(cache::remove)
    if (message != null) {
      val row = Row(view, output, message, record.fromRecipient.id)
      rows[view] = row
      if (permitted && foregroundHost() && lastDirection == activeDirection()) row.restore()
    } else {
      output.render(InlineTranslationUiState.Hidden)
    }
  }

  /** Replies, link previews and captioned media use the upstream bubble, which gets its block on first use. */
  fun bindMedia(root: View, record: MessageRecord, hasWallpaper: Boolean, canInteract: () -> Boolean, onInteractionBlocked: () -> Unit) {
    var output = root.getTag(R.id.conversation_item_translation_container) as? InlineTranslationBlockViews
    val message = InlineTranslationMessage.from(record)
    if (message == null) {
      output?.render(InlineTranslationUiState.Hidden)
      cache.snapshot().keys.filter { it.id == record.id && it.voiceSource == null }.forEach(cache::remove)
      if (rows[root]?.message?.voiceSource == null) {
        unbind(root)
      }
      return
    }
    if (output == null) {
      val body = root.findViewById<TextView>(R.id.conversation_item_body) ?: return
      val bubble = body.parent as? LinearLayout ?: return
      val block = CollieInlineTranslationBlockBinding.inflate(LayoutInflater.from(root.context), bubble, false)
      bubble.addView(block.root, bubble.indexOfChild(body) + 1)
      output = InlineTranslationBlockViews(block)
      root.setTag(R.id.conversation_item_translation_container, output)
    }
    output.canInteract = canInteract
    output.onInteractionBlocked = onInteractionBlocked
    root.findViewById<TextView>(R.id.conversation_item_body)?.let { body ->
      val bubbleColor = if (hasWallpaper) {
        ContextCompat.getColor(root.context, R.color.conversation_item_recv_bubble_color_wallpaper)
      } else {
        ThemeUtil.getThemedColor(root.context, R.attr.conversation_item_recv_bubble_color_normal)
      }
      output.applyBubbleColors(body.currentTextColor, bubbleColor)
    }
    bind(root, output, record)
  }

  fun bindTranscript(
    view: View,
    output: InlineTranslationRowView,
    source: VoiceNoteSource,
    sender: RecipientId?,
    isOutgoing: Boolean,
    transcript: String?
  ) {
    val message = if (!isEnabled() || KeyCachingService.isLocked() || transcript == null) {
      null
    } else {
      InlineTranslationMessage.fromTranscript(source, isOutgoing, transcript)?.takeIf { it.threadId == threadId }
    }
    val existing = rows[view]
    if (message != null && existing?.message == message && existing.output === output) {
      if (permitted && foregroundHost() && lastDirection == activeDirection()) existing.restore()
      recycler.invalidate()
      return
    }
    unbind(view)
    cache.snapshot().keys.filter { it.id == source.messageId && it != message }.forEach(cache::remove)
    if (message != null) {
      val row = Row(view, output, message, sender)
      rows[view] = row
      if (permitted && foregroundHost() && lastDirection == activeDirection()) row.restore()
      recycler.invalidate()
    } else {
      output.render(InlineTranslationUiState.Hidden)
    }
  }

  fun invalidateTranscriptSource(source: VoiceNoteSource) {
    val matchingViews = synchronized(rows) {
      rows.entries.filter { it.value.message.voiceSource == source }.map { it.key }
    }
    matchingViews.forEach(::unbind)
    cache.snapshot().keys.filter { it.voiceSource == source }.forEach(cache::remove)
    collapsed.removeAll { it.id == source.messageId && it.revision == source.revision }
    dismissedMessages.removeAll { it.id == source.messageId && it.revision == source.revision }
  }

  fun clearTranscripts() {
    val transcriptEntries = synchronized(rows) {
      rows.entries.filter { it.value.message.voiceSource != null }.map { it.key to it.value.message }
    }
    val keysToClear = HashSet<Pair<Long, Long>>()
    transcriptEntries.forEach { (view, message) ->
      keysToClear.add(message.id to message.revision)
      unbind(view)
    }
    cache.snapshot().keys.filter { it.voiceSource != null }.forEach { message ->
      keysToClear.add(message.id to message.revision)
      cache.remove(message)
    }
    if (keysToClear.isNotEmpty()) {
      collapsed.removeAll { (it.id to it.revision) in keysToClear }
      dismissedMessages.removeAll { (it.id to it.revision) in keysToClear }
    }
  }

  fun asVoiceTranscriptBridge(): VoiceTranscriptTranslationBridge = object : VoiceTranscriptTranslationBridge {
    override fun bindTranscript(
      root: View,
      output: InlineTranslationRowView,
      source: VoiceNoteSource,
      sender: RecipientId?,
      isOutgoing: Boolean,
      transcript: String?
    ) = this@InlineTranslationRows.bindTranscript(root, output, source, sender, isOutgoing, transcript)

    override fun unbindTranscript(root: View) {
      if (rows[root]?.message?.voiceSource != null) {
        unbind(root)
      }
    }

    override fun invalidateSource(source: VoiceNoteSource) = invalidateTranscriptSource(source)

    override fun clearTranscripts() = this@InlineTranslationRows.clearTranscripts()
  }

  private fun findTranslatableRow(record: MessageRecord): Row? {
    val textMessage = InlineTranslationMessage.from(record)?.takeIf { it.threadId == threadId }
    if (textMessage != null) {
      return synchronized(rows) { rows.values.firstOrNull { it.message == textMessage } }
    }
    if (record.isOutgoing || KeyCachingService.isLocked()) return null
    val source = VoiceNoteSource.from(record)?.takeIf { it.threadId == threadId } ?: return null
    return synchronized(rows) { rows.values.firstOrNull { it.message.voiceSource == source } }
  }

  fun canTranslate(record: MessageRecord): Boolean {
    if (activeDirection() == null) return false
    val row = findTranslatableRow(record) ?: return false
    return TranslationHints.hasWords(row.message.body)
  }

  fun translateManually(record: MessageRecord) {
    if (activeDirection() == null) return
    val row = findTranslatableRow(record) ?: return
    if (!TranslationHints.hasWords(row.message.body)) return
    cache.remove(row.message)
    row.forceTranslation()
  }

  fun unbind(view: View) {
    rows.remove(view)?.clear()
  }

  override fun onResume(owner: LifecycleOwner) {
    if (!isEnabled()) return
    resumed = true
    recoveries = 0
    flags = settings.flags()
    recycler.addOnScrollListener(scrollListener)
    settings.options.registerOnSharedPreferenceChangeListener(preferencesListener)
    settings.preferences.registerOnSharedPreferenceChangeListener(preferencesListener)
    ContextCompat.registerReceiver(
      context,
      packageListener,
      IntentFilter().apply {
        addAction(Intent.ACTION_PACKAGE_ADDED)
        addAction(Intent.ACTION_PACKAGE_CHANGED)
        addAction(Intent.ACTION_PACKAGE_REMOVED)
        addAction(Intent.ACTION_PACKAGE_REPLACED)
        addDataScheme("package")
      },
      ContextCompat.RECEIVER_EXPORTED
    )
    recycler.viewTreeObserver.addOnPreDrawListener(this)
    recycler.viewTreeObserver.addOnWindowFocusChangeListener(this)
    recycler.invalidate()
  }

  override fun onPause(owner: LifecycleOwner) {
    if (!resumed) return
    resumed = false
    permitted = false
    settings.options.unregisterOnSharedPreferenceChangeListener(preferencesListener)
    settings.preferences.unregisterOnSharedPreferenceChangeListener(preferencesListener)
    context.unregisterReceiver(packageListener)
    recycler.removeOnScrollListener(scrollListener)
    recycler.viewTreeObserver.removeOnPreDrawListener(this)
    recycler.viewTreeObserver.removeOnWindowFocusChangeListener(this)
    reset(clearDismissals = false)
  }

  override fun onDestroy(owner: LifecycleOwner) {
    reset(clearDismissals = true)
    rows.clear()
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    if (!hasFocus) {
      permitted = false
      rows.values.toList().forEach { it.pause() }
    } else {
      onFocusReturned()
      recycler.requestLayout()
      recycler.invalidate()
    }
  }

  override fun onPreDraw(): Boolean {
    val direction = activeDirection()
    val canTranslate = resumed && direction != null && hasWindowFocus() && foregroundHost()
    if (direction != lastDirection) {
      if (lastDirection != null) {
        reset(clearDismissals = true)
      }
      lastDirection = direction
    } else if (resumed && !foregroundHost() && (permitted || cache.size() > 0)) {
      reset(clearDismissals = false)
    }
    permitted = canTranslate
    if (direction != null && canTranslate) {
      val snapshot = synchronized(rows) { rows.values.toList() }
      for (row in snapshot.sortedByDescending { it.view.top }) {
        if (!row.isOnScreen()) row.pause()
        else if (recycler.scrollState != RecyclerView.SCROLL_STATE_SETTLING) row.show(direction)
      }
    }
    return true
  }

  private fun activeDirection(): TranslationDirection? = readDirection?.invoke() ?: settings.read()

  private fun reset(clearDismissals: Boolean = false) {
    permitted = false
    if (clearDismissals) {
      dismissedMessages.clear()
    }
    val snapshot = synchronized(rows) { rows.values.toList() }
    for (row in snapshot) row.clear()
    cache.evictAll()
    collapsed.clear()
    languages.clear()
    onReset()
    session = null
    failedModes.clear()
    recovery?.cancel()
    recovery = null
    val old = sessions.values.toList()
    sessions.clear()
    old.forEach { it.close() }
  }

  /** Collieglot can be slow to start or restart. Give it a few chances before leaving Retry to the user. */
  private fun fail(mode: TranslationMode) {
    failedModes.add(mode)
    if (recoveries >= MAX_RECOVERIES || recovery?.isActive == true) return
    recoveries++
    recovery = scope.launch {
      delay(RECOVERY_DELAY_MS * recoveries)
      failedModes.clear()
      retryFailedRows()
    }
  }

  private fun retryFailedRows() {
    synchronized(rows) { rows.values.toList() }.forEach { it.retryIfFailed() }
    recycler.invalidate()
  }

  private suspend fun getSession(mode: TranslationMode): InlineTranslationSession? {
    sessions[mode]?.let { return it.takeIf(InlineTranslationSession::isCurrent) }
    if (mode in failedModes || !permitted) return null
    val endpoint = withContext(ioDispatcher) { identity.service() }
    if (!permitted || endpoint == null) {
      if (permitted) fail(mode)
      return null
    }
    val candidate = InlineTranslationSession(context, identity, endpoint, mode) { invalidated, refresh ->
      if (sessions[mode] === invalidated) {
        reset(clearDismissals = false)
        if (!refresh) fail(mode)
        recycler.invalidate()
      }
    }
    sessions[mode] = candidate
    session = candidate
    try {
      if (candidate.open() && session === candidate && permitted) return candidate
    } finally {
      if (!candidate.isCurrent() || session !== candidate || !permitted) {
        candidate.close()
        if (sessions[mode] === candidate) {
          sessions.remove(mode)
          if (permitted && kotlinx.coroutines.currentCoroutineContext().isActive) fail(mode)
        }
        if (session === candidate) session = null
      }
    }
    return null
  }

  private inner class Row(val view: View, val output: InlineTranslationRowView, val message: InlineTranslationMessage, val sender: RecipientId?) {
    private val dismissKey = InlineTranslationDismissKey.from(message)
    private var job: Job? = null
    private var attempted = false
    private var manual = false
    private var failed = false

    @Volatile
    private var visible = false

    fun restore(): Boolean {
      val saved = cache.get(message) ?: return false
      attempted = true
      renderState(if (saved is InlineTranslationUiState.Translated) saved.copy(collapsed = dismissKey in collapsed) else saved)
      return true
    }

    private fun complete(text: String, announce: Boolean, source: String? = null) {
      val state = if (TranslationHints.unchanged(message.body, text)) InlineTranslationUiState.Hidden else InlineTranslationUiState.Translated(text, source = source)
      manual = false
      cache.put(message, state)
      if (visible) anchorHistory()
      renderState(state, announce)
    }

    fun pause() {
      if (job?.isActive == true || cache.get(message) == null && attempted) clear()
    }

    fun show(direction: TranslationDirection, announceResult: Boolean = false) {
      if (rows[view] !== this) return
      visible = true
      if (dismissKey in dismissedMessages) {
        renderState(InlineTranslationUiState.Hidden)
        return
      }
      if (attempted || restore()) return
      attempted = true
      failed = false
      if (!TranslationHints.hasWords(message.body)) {
        cache.put(message, InlineTranslationUiState.Hidden)
        return
      }
      job = scope.launch {
        val pending = launch {
          delay(200)
          if (mayRender(direction)) {
            anchorHistory()
            renderState(InlineTranslationUiState.Pending)
          }
        }
        try {
          incomingLock.withLock { translateRow(direction, announceResult) }
        } finally {
          pending.cancel()
        }
      }
    }

    private suspend fun translateRow(direction: TranslationDirection, announceResult: Boolean) {
      if (!mayRender(direction) || dismissKey in dismissedMessages) {
        renderState(InlineTranslationUiState.Hidden)
        return
      }

      val chunks = if (message.voiceSource != null) {
        TranscriptChunker.chunk(message.body) ?: run {
          renderState(InlineTranslationUiState.Hidden)
          return
        }
      } else {
        listOf(message.body)
      }

      val source: String
      val route: TranslationDirection
      val remote: InlineTranslationSession?
      if (translateRunner != null) {
        source = direction.source
        route = direction
        remote = null
      } else {
        val auto = !manual && "auto" in flags
        val prior = languages[sender]?.second
        val detected = if (auto) detect(message.body, direction, prior) else direction.source
        val resolved = detected ?: TranslationHints.assumedSource(message.body, prior, direction)
        if (resolved == null || resolved == direction.target) {
          complete(message.body, false)
          return
        }
        source = resolved
        if (detected != null && sender != null && message.revision >= (languages[sender]?.first ?: 0L)) {
          languages[sender] = message.revision to detected
        }
        route = when {
          source == direction.source -> direction
          "via-$source" in flags -> TranslationDirection(source, direction.target, TranslationMode.VIA_ENGLISH)
          else -> TranslationDirection(source, direction.target)
        }
        remote = requestLock.withLock {
          if (!mayRender(direction) || dismissKey in dismissedMessages) return@withLock null
          getSession(route.mode)
        }
        if (remote == null) {
          showUnavailableIfStillEligible(direction, announceResult)
          return
        }
      }

      val translatedParts = ArrayList<String>(chunks.size)
      for (chunk in chunks) {
        val part = requestLock.withLock {
          if (!mayRender(direction) || dismissKey in dismissedMessages) return@withLock null
          if (translateRunner != null) {
            val partMessage = if (chunks.size == 1) message else message.copy(body = chunk)
            translateRunner.invoke(
              direction,
              partMessage,
              { canSend(direction) },
              { mayRender(direction) }
            )
          } else {
            val session = remote!!
            if (sessions[route.mode] !== session || !session.isCurrent()) return@withLock null
            session.translate(
              route,
              chunk,
              isCurrentMessage = { isCurrentInDb(message) },
              maySend = { canSend(direction) },
              stillVisible = { mayRender(direction) }
            )
          }
        }
        if (part == null) {
          showUnavailableIfStillEligible(direction, announceResult)
          return
        }
        translatedParts.add(part)
      }

      val allUnchanged = chunks.indices.all { TranslationHints.unchanged(chunks[it], translatedParts[it]) }
      val translated = if (allUnchanged) message.body else translatedParts.joinToString(" ")
      val revalidated = if (remote != null) {
        requestLock.withLock {
          sessions[route.mode] === remote && remote.isCurrent() && remote.revalidate(route)
        }
      } else {
        true
      }
      val current = revalidated && withContext(ioDispatcher) { isCurrentInDb(message) }
      if (current && mayRender(direction) && dismissKey !in dismissedMessages &&
        (remote == null || (sessions[route.mode] === remote && remote.isCurrent()))
      ) {
        complete(translated, announceResult, source)
      } else if (translateRunner != null) {
        renderState(InlineTranslationUiState.Hidden)
      } else {
        showUnavailableIfStillEligible(direction, announceResult)
      }
    }

    fun clear() {
      visible = false
      job?.cancel()
      job = null
      attempted = false
      failed = false
      val bound = rows[view]
      if (bound == null || bound === this) {
        output.render(InlineTranslationUiState.Hidden)
      }
    }

    fun isOnScreen(): Boolean = isRowOnScreen?.invoke(view)
      ?: (view.isAttachedToWindow && view.isShown && view.getGlobalVisibleRect(visibleRect) && !visibleRect.isEmpty)

    private fun dismiss() {
      if (rows[view] !== this) return
      if (cache.get(message) is InlineTranslationUiState.Translated) {
        anchorHistory()
        if (!collapsed.add(dismissKey)) collapsed.remove(dismissKey)
        restore()
        return
      }
      dismissedMessages.add(dismissKey)
      clear()
    }

    fun forceTranslation() {
      manual = true
      collapsed.remove(dismissKey)
      retry()
    }

    fun retryIfFailed() {
      if (!failed) return
      failed = false
      attempted = false
    }

    private fun retry() {
      if (rows[view] !== this) return
      dismissedMessages.remove(dismissKey)
      val existing = session
      if (existing != null && !existing.isCurrent()) {
        session = null
        existing.close()
      }
      failedModes.clear()
      recoveries = 0
      recovery?.cancel()
      job?.cancel()
      job = null
      attempted = false
      val direction = activeDirection()
      if (direction != null && permitted && isOnScreen()) {
        show(direction, announceResult = true)
      } else {
        recycler.invalidate()
      }
      retryFailedRows()
    }

    private suspend fun showUnavailableIfStillEligible(direction: TranslationDirection, announceResult: Boolean = false) {
      if (!mayRender(direction) || dismissKey in dismissedMessages) {
        renderState(InlineTranslationUiState.Hidden)
        return
      }
      val stillInDb = withContext(ioDispatcher) { isCurrentInDb(message) }
      if (stillInDb && mayRender(direction) && dismissKey !in dismissedMessages) {
        failed = true
        renderState(InlineTranslationUiState.Unavailable, announceResult = announceResult)
      } else {
        renderState(InlineTranslationUiState.Hidden)
      }
    }

    private fun renderState(state: InlineTranslationUiState, announceResult: Boolean = false) {
      if (rows[view] !== this) return
      if (state == InlineTranslationUiState.Hidden) {
        output.render(InlineTranslationUiState.Hidden)
      } else {
        output.render(
          state = state,
          onHideOrCancel = ::dismiss,
          onRetry = ::retry,
          onDismiss = ::dismiss,
          announceResult = announceResult
        )
      }
    }

    private fun mayRender(direction: TranslationDirection): Boolean =
      canSend(direction) && hasWindowFocus() && foregroundHost() && isOnScreen()

    private fun canSend(direction: TranslationDirection): Boolean =
      rows[view] === this && visible && permitted && activeDirection() == direction && dismissKey !in dismissedMessages
  }

  private companion object {
    const val MAX_RECOVERIES = 3
    const val RECOVERY_DELAY_MS = 1_500L
  }
}

internal data class InlineTranslationMessage(
  val id: Long,
  val threadId: Long,
  val revision: Long,
  val body: String,
  val voiceSource: VoiceNoteSource? = null
) {
  fun isCurrentInDatabase(): Boolean {
    if (voiceSource != null) {
      if (KeyCachingService.isLocked()) return false
      val current = SignalDatabase.messages.getMessageRecordOrNull(id)?.withAttachments() ?: return false
      return !current.isOutgoing && VoiceNoteSource.from(current) == voiceSource
    }
    val current = SignalDatabase.messages.getMessageRecordOrNull(id) ?: return false
    return from(current) == this && SignalDatabase.mentions.getMentionsForMessage(id).isEmpty()
  }

  companion object {
    fun from(record: MessageRecord): InlineTranslationMessage? {
      if (record !is MmsMessageRecord ||
        !record.isPush || !record.isSecure || record.isOutgoing || record.isUpdate ||
        record.isRemoteDelete || record.expiresIn != 0L || record.expireStarted != 0L || record.isViewOnce ||
        !record.isLatestRevision || record.isInMemoryMessageRecord || record.isMmsNotification ||
        !record.slideDeck.slides.all { it is ImageSlide || it is VideoSlide } || record.sharedContacts.isNotEmpty() ||
        !record.messageRanges.isPlainFormatting() || record.parentStoryId != null ||
        record.storyType.isStory || record.giftBadge != null || record.payment != null || record.call != null || record.poll != null
      ) return null

      val body = record.body
      if (body.isNullOrBlank() || body.length > org.collie.translation.ipc.v1.TranslationContract.MAX_INPUT_UTF16 || '\uFFFC' in body) return null
      return InlineTranslationMessage(record.id, record.threadId, record.dateSent, body)
    }

    fun fromTranscript(source: VoiceNoteSource, isOutgoing: Boolean, transcript: String): InlineTranslationMessage? {
      if (isOutgoing) return null
      val trimmed = transcript.trim()
      if (TranscriptChunker.chunk(trimmed) == null) return null
      return InlineTranslationMessage(source.messageId, source.threadId, source.revision, trimmed, voiceSource = source)
    }

    /** Bold and similar styles keep their meaning in plain text. A spoiler would be revealed. */
    private fun BodyRangeList?.isPlainFormatting(): Boolean =
      this == null || ranges.all { it.style != null && it.style != BodyRangeList.BodyRange.Style.SPOILER }
  }
}
