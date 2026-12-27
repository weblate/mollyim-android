/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.translation

import android.app.Application
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.database.AttachmentId
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.conversation.transcription.VoiceNoteSource
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.model.StoryType
import org.thoughtcrime.securesms.mms.AudioSlide
import org.thoughtcrime.securesms.mms.SlideDeck
import org.thoughtcrime.securesms.service.KeyCachingService

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class VoiceTranscriptTranslationTest {

  private val testDispatcher = UnconfinedTestDispatcher()
  private lateinit var appContext: Application
  private lateinit var lifecycleOwner: TestLifecycleOwner
  private lateinit var recycler: RecyclerView

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
    appContext = ApplicationProvider.getApplicationContext()
    lifecycleOwner = TestLifecycleOwner()
    recycler = RecyclerView(appContext)
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    mockkObject(VoiceNoteSource.Companion)
  }

  @After
  fun tearDown() {
    if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) {
      lifecycleOwner.moveTo(Lifecycle.State.DESTROYED)
    }
    unmockkObject(VoiceNoteSource.Companion)
    unmockkStatic(KeyCachingService::class)
    Dispatchers.resetMain()
  }

  @Test
  fun chunkerRejectsBlankObjectReplacementAndLoneSurrogates() {
    assertNull(TranscriptChunker.chunk(""))
    assertNull(TranscriptChunker.chunk("   \n\t  "))
    assertNull(TranscriptChunker.chunk("Hola \uFFFC mundo"))
    assertNull(TranscriptChunker.chunk("Bad high \uD83D end"))
    assertNull(TranscriptChunker.chunk("Bad low \uDE00 end"))
  }

  @Test
  fun chunkerKeepsNormalTranscriptInSingleChunk() {
    val text = "Oye, ¿todavía nos vemos para cenar esta noche?"
    assertEquals(listOf(text), TranscriptChunker.chunk("  $text  "))
  }

  @Test
  fun chunkerSplitsLongTranscriptOnSentenceBoundariesWithinLimits() {
    val sentence = "Esta es una frase bastante larga para probar la división de transcripciones. "
    val longTranscript = sentence.repeat(120) // ~9,240 chars -> 3 chunks
    val chunks = TranscriptChunker.chunk(longTranscript)
    assertNotNull(chunks)
    requireNotNull(chunks)
    assertTrue("Expected multiple chunks, got ${chunks.size}", chunks.size in 2..4)
    chunks.forEach { piece ->
      assertTrue(piece.length <= TranscriptChunker.MAX_CHUNK_UTF16)
      assertTrue(piece.toByteArray(Charsets.UTF_8).size <= TranscriptChunker.MAX_CHUNK_UTF8)
      assertTrue("Chunk should end cleanly on sentence punctuation: $piece", piece.endsWith("."))
    }
    assertEquals(longTranscript.trim(), chunks.joinToString(" "))
  }

  @Test
  fun chunkerPreservesSurrogatePairsAndEnforcesUtf8Ceiling() {
    // 4-byte UTF-8 emoji (2 UTF-16 code units each): 5,000 emojis = 10,000 UTF-16, 20,000 UTF-8 bytes
    val emojis = "\uD83D\uDE00".repeat(5_000)
    val chunks = TranscriptChunker.chunk(emojis)
    assertNotNull(chunks)
    requireNotNull(chunks)
    assertTrue(chunks.size >= 2)
    chunks.forEach { piece ->
      assertTrue(piece.length <= TranscriptChunker.MAX_CHUNK_UTF16)
      assertTrue(piece.toByteArray(Charsets.UTF_8).size <= TranscriptChunker.MAX_CHUNK_UTF8)
      assertFalse(Character.isHighSurrogate(piece.last()))
      assertFalse(Character.isLowSurrogate(piece.first()))
    }
    assertEquals(emojis, chunks.joinToString(""))
  }

  @Test
  fun chunkerRejectsTranscriptExceedingMaxChunks() {
    val oversized = "Palabra ".repeat(6_000) // 48,000 chars > 8 * 4,000
    assertNull(TranscriptChunker.chunk(oversized))
  }

  @Test
  fun fromTranscriptRejectsOutgoingAndAcceptsIncoming() {
    val source = voiceSource(messageId = 10L)
    assertNull(InlineTranslationMessage.fromTranscript(source, isOutgoing = true, transcript = "Hola mundo"))
    val incoming = InlineTranslationMessage.fromTranscript(source, isOutgoing = false, transcript = "  Hola mundo  ")
    assertNotNull(incoming)
    assertEquals(10L, incoming!!.id)
    assertEquals("Hola mundo", incoming.body)
    assertEquals(source, incoming.voiceSource)
  }

  @Test
  fun incomingVoiceTranscriptAutoTranslatesCollapsesAndReShows() {
    val direction = TranslationDirection("es", "en")
    val rowView = View(appContext)
    val output = RecordingRowView()
    val source = voiceSource(messageId = 21L)
    val calls = mutableListOf<String>()

    val rows = InlineTranslationRows(
      recycler = recycler,
      owner = lifecycleOwner,
      recipientId = RecipientId.from(5L),
      threadId = 7L,
      foregroundHost = { true },
      translateRunner = { _, msg, _, _ ->
        calls += msg.body
        "Hello world"
      },
      isCurrentInDb = { true },
      isRowOnScreen = { true },
      readDirection = { direction },
      hasWindowFocus = { true },
      isEnabled = { true },
      ioDispatcher = testDispatcher
    )

    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)
    rows.bindTranscript(rowView, output, source, RecipientId.from(5L), isOutgoing = false, transcript = "Hola mundo")
    rows.onPreDraw()

    assertEquals(listOf("Hola mundo"), calls)
    assertEquals(InlineTranslationUiState.Translated("Hello world", collapsed = false, source = "es"), output.state)

    // Tap globe collapses to Show translation while keeping cache.
    output.onHideOrCancel()
    assertEquals(InlineTranslationUiState.Translated("Hello world", collapsed = true, source = "es"), output.state)

    // Tap again restores translated text without calling provider again.
    output.onHideOrCancel()
    assertEquals(InlineTranslationUiState.Translated("Hello world", collapsed = false, source = "es"), output.state)
    assertEquals(1, calls.size)
  }

  @Test
  fun outgoingVoiceTranscriptIsNeverTranslated() {
    val direction = TranslationDirection("es", "en")
    val rowView = View(appContext)
    val output = RecordingRowView()
    val source = voiceSource(messageId = 22L)
    var calls = 0

    val rows = InlineTranslationRows(
      recycler = recycler,
      owner = lifecycleOwner,
      recipientId = RecipientId.from(5L),
      threadId = 7L,
      foregroundHost = { true },
      translateRunner = { _, _, _, _ -> calls++; "Translated" },
      isCurrentInDb = { true },
      isRowOnScreen = { true },
      readDirection = { direction },
      hasWindowFocus = { true },
      isEnabled = { true },
      ioDispatcher = testDispatcher
    )

    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)
    rows.bindTranscript(rowView, output, source, RecipientId.from(5L), isOutgoing = true, transcript = "Hola mundo")
    rows.onPreDraw()

    assertEquals(0, calls)
    assertEquals(InlineTranslationUiState.Hidden, output.state)
  }

  @Test
  fun multiChunkVoiceTranscriptTranslatesSequentiallyAndFailsAtomically() {
    val direction = TranslationDirection("es", "en")
    val rowView = View(appContext)
    val output = RecordingRowView()
    val source = voiceSource(messageId = 23L)
    val sentence = "Oración larga para dividir en varios bloques limpios. "
    val longTranscript = sentence.repeat(100) // ~5,400 chars -> 2 chunks
    val expectedChunks = TranscriptChunker.chunk(longTranscript)!!
    assertEquals(2, expectedChunks.size)

    var failSecondChunk = true
    val seenChunks = mutableListOf<String>()
    val rows = InlineTranslationRows(
      recycler = recycler,
      owner = lifecycleOwner,
      recipientId = RecipientId.from(5L),
      threadId = 7L,
      foregroundHost = { true },
      translateRunner = { _, msg, _, _ ->
        seenChunks += msg.body
        if (failSecondChunk && seenChunks.size == 2) null else "Translated chunk ${seenChunks.size}"
      },
      isCurrentInDb = { true },
      isRowOnScreen = { true },
      readDirection = { direction },
      hasWindowFocus = { true },
      isEnabled = { true },
      ioDispatcher = testDispatcher
    )

    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)
    rows.bindTranscript(rowView, output, source, RecipientId.from(5L), isOutgoing = false, transcript = longTranscript)
    rows.onPreDraw()

    // Partial failure must show Unavailable, never a half-translated transcript.
    assertEquals(InlineTranslationUiState.Unavailable, output.state)

    // Retry succeeds across both chunks and joins them cleanly.
    failSecondChunk = false
    seenChunks.clear()
    output.onRetry()
    assertEquals(2, seenChunks.size)
    assertEquals(
      InlineTranslationUiState.Translated("Translated chunk 1 Translated chunk 2", collapsed = false, source = "es"),
      output.state
    )
  }

  @Test
  fun unchangedMultiChunkCjkTranscriptStaysHidden() {
    val direction = TranslationDirection("ja", "en")
    val rowView = View(appContext)
    val output = RecordingRowView()
    val source = voiceSource(messageId = 26L)
    val cjk = "あ".repeat(4_001) // No whitespace -> splits into 4,000 + 1 chunks
    val seenChunks = mutableListOf<String>()

    val rows = InlineTranslationRows(
      recycler = recycler,
      owner = lifecycleOwner,
      recipientId = RecipientId.from(5L),
      threadId = 7L,
      foregroundHost = { true },
      translateRunner = { _, msg, _, _ ->
        seenChunks += msg.body
        msg.body
      },
      isCurrentInDb = { true },
      isRowOnScreen = { true },
      readDirection = { direction },
      hasWindowFocus = { true },
      isEnabled = { true },
      ioDispatcher = testDispatcher
    )

    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)
    rows.bindTranscript(rowView, output, source, RecipientId.from(5L), isOutgoing = false, transcript = cjk)
    rows.onPreDraw()

    assertEquals(2, seenChunks.size)
    assertEquals(InlineTranslationUiState.Hidden, output.state)
  }

  @Test
  fun manualTranslateAndEvictionOnInvalidateOrLockWorkCleanly() {
    var direction: TranslationDirection? = null
    val rowView = View(appContext)
    val output = RecordingRowView()
    val source = voiceSource(messageId = 24L)
    val record = voiceRecord(source, isOutgoing = false)
    var calls = 0

    val rows = InlineTranslationRows(
      recycler = recycler,
      owner = lifecycleOwner,
      recipientId = RecipientId.from(5L),
      threadId = 7L,
      foregroundHost = { true },
      translateRunner = { _, _, _, _ -> "Translated #${++calls}" },
      isCurrentInDb = { true },
      isRowOnScreen = { true },
      readDirection = { direction },
      hasWindowFocus = { true },
      isEnabled = { true },
      ioDispatcher = testDispatcher
    )

    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)
    rows.bindTranscript(rowView, output, source, RecipientId.from(5L), isOutgoing = false, transcript = "Hola mundo")

    // Chat translation OFF -> canTranslate is false.
    assertFalse(rows.canTranslate(record))

    // Enable chat translation -> canTranslate becomes true and manual translate works.
    direction = TranslationDirection("es", "en")
    rows.onPreDraw()
    assertTrue(rows.canTranslate(record))
    assertEquals(InlineTranslationUiState.Translated("Translated #1", collapsed = false, source = "es"), output.state)

    rows.translateManually(record)
    assertEquals(InlineTranslationUiState.Translated("Translated #2", collapsed = false, source = "es"), output.state)

    // Lock / clearTranscripts immediately hides and removes the transcript row.
    rows.clearTranscripts()
    assertEquals(InlineTranslationUiState.Hidden, output.state)
    assertFalse(rows.canTranslate(record))

    // Re-bind and test invalidateTranscriptSource.
    rows.bindTranscript(rowView, output, source, RecipientId.from(5L), isOutgoing = false, transcript = "Hola mundo")
    rows.onPreDraw()
    assertEquals(InlineTranslationUiState.Translated("Translated #3", collapsed = false, source = "es"), output.state)

    rows.invalidateTranscriptSource(source)
    assertEquals(InlineTranslationUiState.Hidden, output.state)
    assertFalse(rows.canTranslate(record))

    // Locked screen blocks binding and manual translation.
    every { KeyCachingService.isLocked() } returns true
    rows.bindTranscript(rowView, output, source, RecipientId.from(5L), isOutgoing = false, transcript = "Hola mundo")
    assertEquals(InlineTranslationUiState.Hidden, output.state)
    assertFalse(rows.canTranslate(record))
  }

  @Test
  fun bindMediaOnVoiceNoteDoesNotClobberBoundTranscriptRow() {
    val direction = TranslationDirection("es", "en")
    val rowView = View(appContext)
    val staleBlock = mockk<InlineTranslationBlockViews>(relaxed = true)
    rowView.setTag(R.id.conversation_item_translation_container, staleBlock)
    val output = RecordingRowView()
    val source = voiceSource(messageId = 25L)
    val record = voiceRecord(source, isOutgoing = false)

    val rows = InlineTranslationRows(
      recycler = recycler,
      owner = lifecycleOwner,
      recipientId = RecipientId.from(5L),
      threadId = 7L,
      foregroundHost = { true },
      translateRunner = { _, _, _, _ -> "Dinner tonight?" },
      isCurrentInDb = { true },
      isRowOnScreen = { true },
      readDirection = { direction },
      hasWindowFocus = { true },
      isEnabled = { true },
      ioDispatcher = testDispatcher
    )

    lifecycleOwner.moveTo(Lifecycle.State.RESUMED)
    rows.bindTranscript(rowView, output, source, RecipientId.from(5L), isOutgoing = false, transcript = "¿Cenar esta noche?")
    // Adapter runs bindMedia immediately after bindInlineVoiceRow on LegacyIncomingViewHolder.
    rows.bindMedia(rowView, record, hasWallpaper = false, canInteract = { true }, onInteractionBlocked = {})
    rows.onPreDraw()

    assertTrue(rows.canTranslate(record))
    assertEquals(InlineTranslationUiState.Translated("Dinner tonight?", collapsed = false, source = "es"), output.state)
  }

  private fun voiceSource(messageId: Long): VoiceNoteSource = VoiceNoteSource(
    messageId = messageId,
    threadId = 7L,
    revision = 1_000L + messageId,
    attachmentId = AttachmentId(messageId),
    dataHash = "hash-$messageId",
    size = 1024L,
    mimeType = "audio/mp4"
  )

  private fun voiceRecord(source: VoiceNoteSource, isOutgoing: Boolean): MmsMessageRecord {
    val audioSlide = mockk<AudioSlide>(relaxed = true)
    val deck = mockk<SlideDeck>(relaxed = true) {
      every { this@mockk.audioSlide } returns audioSlide
      every { slides } returns listOf(audioSlide)
    }
    val record = mockk<MmsMessageRecord>(relaxed = true) {
      every { id } returns source.messageId
      every { threadId } returns source.threadId
      every { dateSent } returns source.revision
      every { isPush } returns true
      every { isSecure } returns true
      every { this@mockk.isOutgoing } returns isOutgoing
      every { isUpdate } returns false
      every { isRemoteDelete } returns false
      every { expiresIn } returns 0L
      every { expireStarted } returns 0L
      every { isViewOnce } returns false
      every { isLatestRevision } returns true
      every { isInMemoryMessageRecord } returns false
      every { isMmsNotification } returns false
      every { parentStoryId } returns null
      every { storyType } returns StoryType.NONE
      every { slideDeck } returns deck
      every { body } returns ""
    }
    every { VoiceNoteSource.from(record) } returns source
    return record
  }

  private class RecordingRowView : InlineTranslationRowView {
    var state: InlineTranslationUiState = InlineTranslationUiState.Hidden
    var onHideOrCancel: () -> Unit = {}
    var onRetry: () -> Unit = {}
    var onDismiss: () -> Unit = {}

    override fun render(
      state: InlineTranslationUiState,
      onHideOrCancel: () -> Unit,
      onRetry: () -> Unit,
      onDismiss: () -> Unit,
      announceResult: Boolean
    ) {
      this.state = state
      this.onHideOrCancel = onHideOrCancel
      this.onRetry = onRetry
      this.onDismiss = onDismiss
    }
  }

  private class TestLifecycleOwner : LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry
    fun moveTo(state: Lifecycle.State) {
      registry.currentState = state
    }
  }
}
