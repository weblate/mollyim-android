/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.view.View
import android.widget.LinearLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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
import org.signal.core.models.database.AttachmentId
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.conversation.translation.InlineTranslationRowView
import org.thoughtcrime.securesms.database.DatabaseObserver
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.service.KeyCachingService

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class InlineVoiceRowsTest {
  private class TestLifecycleOwner : LifecycleOwner {
    val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry
  }

  private class FakeController : InlineVoiceController {
    override val state = MutableStateFlow<SpeechDogState>(SpeechDogState.Unavailable)
    val transcribed = mutableListOf<VoiceNoteSource>()
    var retries = 0
    override fun bind() {
      state.value = SpeechDogState.Connecting
      state.value = SpeechDogState.Ready
    }
    override fun transcribe(source: VoiceNoteSource) {
      transcribed.add(source)
      state.value = SpeechDogState.Transcribing(source, emptyList())
    }
    override fun retry() {
      retries++
      state.value = SpeechDogState.Connecting
      state.value = SpeechDogState.Ready
    }
    override fun allowUnofficial(wrongKey: SpeechDogState.WrongKey): Boolean = true
    override fun close() = Unit
  }

  private val mainDispatcher = StandardTestDispatcher()
  private lateinit var app: Application
  private lateinit var owner: TestLifecycleOwner
  private lateinit var source: VoiceNoteSource
  private lateinit var record: MessageRecord

  @Before
  fun setUp() {
    Dispatchers.setMain(mainDispatcher)
    app = ApplicationProvider.getApplicationContext()
    owner = TestLifecycleOwner().apply { registry.currentState = Lifecycle.State.RESUMED }

    mockkStatic(KeyCachingService::class, AppDependencies::class)
    every { KeyCachingService.isLocked() } returns false
    mockkObject(CollieFlags)
    every { CollieFlags.voiceTranscription } returns true
    every { AppDependencies.databaseObserver } returns mockk<DatabaseObserver>(relaxed = true)

    source = mockk(relaxed = true) {
      every { messageId } returns 101L
      every { threadId } returns 7L
      every { revision } returns 1L
      every { attachmentId } returns AttachmentId(1L)
      every { mimeType } returns "audio/aac"
      every { isCurrent() } returns true
    }
    record = mockk(relaxed = true)
    mockkObject(VoiceNoteSource.Companion)
    every { VoiceNoteSource.from(record) } returns source
  }

  @After
  fun tearDown() {
    owner.registry.currentState = Lifecycle.State.DESTROYED
    unmockkObject(VoiceNoteSource.Companion)
    unmockkObject(CollieFlags)
    unmockkStatic(KeyCachingService::class, AppDependencies::class)
    Dispatchers.resetMain()
  }

  private fun createRoot(): LinearLayout = LinearLayout(app).apply {
    addView(View(app).apply { id = R.id.audio_view })
  }

  private fun field(name: String) = InlineVoiceRows::class.java.getDeclaredField(name).apply { isAccessible = true }
  private fun rowStateOf(rows: InlineVoiceRows, note: VoiceNoteSource): VoiceTranscriptionState =
    InlineVoiceRows::class.java.getDeclaredMethod("rowState", VoiceNoteSource::class.java).apply { isAccessible = true }.invoke(rows, note) as VoiceTranscriptionState
  private fun startOf(rows: InlineVoiceRows, note: VoiceNoteSource) {
    InlineVoiceRows::class.java.getDeclaredMethod("start", VoiceNoteSource::class.java).apply { isAccessible = true }.invoke(rows, note)
  }

  private fun drain(rows: InlineVoiceRows) {
    mainDispatcher.scheduler.advanceUntilIdle()
    // Ensure Dispatchers.IO validity checks complete and post back to main.
    repeat(10) {
      Thread.sleep(10)
      mainDispatcher.scheduler.advanceUntilIdle()
    }
  }

  @Test
  fun `busy during transcription clears running state and allows retry then transcribe`() {
    val controller = FakeController()
    val rows = InlineVoiceRows(owner, threadId = 7L, seek = { _, _, _ -> }, configured = true) { controller }
    rows.bind(createRoot(), record)
    drain(rows)

    startOf(rows, source)
    drain(rows)
    assertEquals(1, controller.transcribed.size)
    assertEquals(VoiceTranscriptionState.Running(streamingText = ""), rowStateOf(rows, source))

    controller.state.value = SpeechDogState.Busy
    drain(rows)
    assertEquals(VoiceTranscriptionState.Idle, rowStateOf(rows, source))
    assertNull(field("activeSource").get(rows))

    controller.retry()
    drain(rows)
    assertEquals(1, controller.retries)

    startOf(rows, source)
    drain(rows)
    assertEquals(2, controller.transcribed.size)
    assertEquals(VoiceTranscriptionState.Running(streamingText = ""), rowStateOf(rows, source))
  }

  @Test
  fun `needs model during transcription clears running state and allows onResume retry then transcribe`() {
    val controller = FakeController()
    val rows = InlineVoiceRows(owner, threadId = 7L, seek = { _, _, _ -> }, configured = true) { controller }
    rows.bind(createRoot(), record)
    drain(rows)

    startOf(rows, source)
    drain(rows)
    assertEquals(1, controller.transcribed.size)
    assertEquals(VoiceTranscriptionState.Running(streamingText = ""), rowStateOf(rows, source))

    controller.state.value = SpeechDogState.NeedsModel
    drain(rows)
    assertEquals(VoiceTranscriptionState.Idle, rowStateOf(rows, source))
    assertNull(field("activeSource").get(rows))

    rows.onResume(owner)
    drain(rows)
    assertEquals(1, controller.retries)

    startOf(rows, source)
    drain(rows)
    assertEquals(2, controller.transcribed.size)
    assertEquals(VoiceTranscriptionState.Running(streamingText = ""), rowStateOf(rows, source))
  }

  @Test
  fun `not installed update required and wrong key clear active running state`() {
    val controller = FakeController()
    val rows = InlineVoiceRows(owner, threadId = 7L, seek = { _, _, _ -> }, configured = true) { controller }
    rows.bind(createRoot(), record)
    drain(rows)

    for (next in listOf(
      SpeechDogState.NotInstalled,
      SpeechDogState.UpdateRequired(1L, 24L),
      SpeechDogState.WrongKey(SpeechDogIdentity.PACKAGE, "a".repeat(64), 100L)
    )) {
      controller.state.value = SpeechDogState.Ready
      drain(rows)
      startOf(rows, source)
      drain(rows)
      assertEquals(VoiceTranscriptionState.Running(streamingText = ""), rowStateOf(rows, source))

      controller.state.value = next
      drain(rows)
      assertEquals(VoiceTranscriptionState.Idle, rowStateOf(rows, source))
      assertNull(field("activeSource").get(rows))
    }
  }

  @Test
  fun `second transcription after completed result reuses healthy controller without rebinding`() {
    val controllers = mutableListOf<FakeController>()
    val rows = InlineVoiceRows(owner, threadId = 7L, seek = { _, _, _ -> }, configured = true) {
      FakeController().also { controllers.add(it) }
    }
    rows.bind(createRoot(), record)
    drain(rows)
    assertEquals(1, controllers.size)

    startOf(rows, source)
    drain(rows)
    controllers.single().state.value = SpeechDogState.Result(source, "First note", emptyList())
    drain(rows)
    assertEquals(VoiceTranscriptionState.Complete(emptyList(), fullText = "First note"), rowStateOf(rows, source))

    val secondSource = mockk<VoiceNoteSource>(relaxed = true) {
      every { messageId } returns 102L
      every { threadId } returns 7L
      every { revision } returns 1L
      every { attachmentId } returns AttachmentId(2L)
      every { mimeType } returns "audio/aac"
      every { isCurrent() } returns true
    }
    startOf(rows, secondSource)
    drain(rows)

    assertEquals("Healthy controller should be reused after Result instead of rebinding", 1, controllers.size)
    assertEquals(listOf(source, secondSource), controllers.single().transcribed)
    assertEquals(VoiceTranscriptionState.Running(streamingText = ""), rowStateOf(rows, secondSource))
  }

  @Test
  fun `transcription error keeps model ready for other notes and marks only failed note`() {
    val controller = FakeController()
    val rows = InlineVoiceRows(owner, threadId = 7L, seek = { _, _, _ -> }, configured = true) { controller }
    rows.bind(createRoot(), record)
    drain(rows)

    startOf(rows, source)
    drain(rows)
    controller.state.value = SpeechDogState.Error
    drain(rows)

    assertEquals(VoiceTranscriptionState.Failed, rowStateOf(rows, source))
    assertEquals(VoiceModelState.Ready, rows.currentModelState)
    assertNull(field("activeSource").get(rows))
  }

  @Test
  fun `reconnecting to ready clears prior failed note state`() {
    val controller = FakeController()
    val rows = InlineVoiceRows(owner, threadId = 7L, seek = { _, _, _ -> }, configured = true) { controller }
    rows.bind(createRoot(), record)
    drain(rows)

    startOf(rows, source)
    drain(rows)
    controller.state.value = SpeechDogState.Error
    drain(rows)
    assertEquals(VoiceTranscriptionState.Failed, rowStateOf(rows, source))

    controller.state.value = SpeechDogState.Ready
    drain(rows)
    assertEquals(VoiceTranscriptionState.Idle, rowStateOf(rows, source))
    assertEquals(VoiceModelState.Ready, rows.currentModelState)
  }

  @Test
  fun `transcriptFor and copyTranscript expose canonical transcript while unlocked and block when locked`() {
    val controller = FakeController()
    val rows = InlineVoiceRows(owner, threadId = 7L, seek = { _, _, _ -> }, configured = true) { controller }
    rows.bind(createRoot(), record)
    drain(rows)

    assertNull(rows.transcriptFor(record))
    assertFalse(rows.copyTranscript(app, record))

    startOf(rows, source)
    drain(rows)
    controller.state.value = SpeechDogState.Result(source, "  Hello from note  ", emptyList())
    drain(rows)

    assertEquals("Hello from note", rows.transcriptFor(record))
    assertTrue(rows.copyTranscript(app, record))
    val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = clipboard.primaryClip
    assertEquals("Hello from note", clip?.getItemAt(0)?.text?.toString())
    assertEquals(true, clip?.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))

    every { KeyCachingService.isLocked() } returns true
    assertNull(rows.transcriptFor(record))
    assertFalse(rows.copyTranscript(app, record))
  }

  @Test
  fun `completed transcript binds to translation bridge and clears on retry and lock`() {
    val controller = FakeController()
    val bound = mutableListOf<String?>()
    val invalidated = mutableListOf<VoiceNoteSource>()
    var cleared = 0
    val bridge = object : VoiceTranscriptTranslationBridge {
      override fun bindTranscript(
        root: View,
        output: InlineTranslationRowView,
        source: VoiceNoteSource,
        sender: RecipientId?,
        isOutgoing: Boolean,
        transcript: String?
      ) {
        bound += transcript
      }
      override fun unbindTranscript(root: View) = Unit
      override fun invalidateSource(source: VoiceNoteSource) { invalidated += source }
      override fun clearTranscripts() { cleared++ }
    }
    val rows = InlineVoiceRows(
      owner = owner,
      threadId = 7L,
      seek = { _, _, _ -> },
      configured = true,
      translationBridge = bridge
    ) { controller }

    rows.bind(createRoot(), record)
    drain(rows)
    assertEquals(listOf<String?>(null), bound)

    startOf(rows, source)
    drain(rows)
    assertEquals(listOf(source), invalidated)

    controller.state.value = SpeechDogState.Result(source, "  Hola mundo  ", emptyList())
    drain(rows)
    assertEquals("Hola mundo", bound.last())

    VoiceTranscriptionUiSessions.onLock()
    assertTrue(cleared >= 1)
  }
}
