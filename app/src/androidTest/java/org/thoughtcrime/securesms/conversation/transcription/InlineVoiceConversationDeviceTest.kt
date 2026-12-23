/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.conversation.ConversationIntents
import org.thoughtcrime.securesms.conversation.textonly.ChatTextOnlyMode
import org.thoughtcrime.securesms.conversation.textonly.ChatTextOnlyModeDialogs
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.UriAttachmentBuilder
import org.thoughtcrime.securesms.database.withAttachments
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.modelpacks.ModelPacks
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.testing.SignalActivityRule
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern

/** Opt-in fixture: pinned companion with an installed model and public speech.aac in app external files. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class InlineVoiceConversationDeviceTest {
  companion object { private val lastTimestamp = AtomicLong() }
  @get:Rule val harness = SignalActivityRule(othersCount = 1, networkEnabled = false)
  private val instrumentation = InstrumentationRegistry.getInstrumentation()

  private class FakeController : InlineVoiceController {
    override val state = MutableStateFlow<SpeechDogState>(SpeechDogState.Unavailable)
    @Volatile var closed = false
    @Volatile var requested: VoiceNoteSource? = null
    override fun bind() { state.value = SpeechDogState.Connecting; state.value = SpeechDogState.Ready }
    override fun transcribe(source: VoiceNoteSource) { requested = source; state.value = SpeechDogState.Transcribing(source, emptyList()) }
    override fun installNetwork() = Unit
    override fun installOffline(asr: Uri, vad: Uri) = Unit
    override fun retry() = Unit
    override fun close() { closed = true }
  }

  @Test fun deletingRecycledActiveNoteClosesItsController() {
    assumeTrue("Requires TrailBlazer Beta", CollieFlags.voiceTranscription)
    val thread = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(harness.others.single()))
    val message = insert(thread, byteArrayOf(1, 2, 3, 4), voiceNote = true)
    val record = requireNotNull(SignalDatabase.messages.getMessageRecordOrNull(message)).withAttachments()
    val source = requireNotNull(VoiceNoteSource.from(record))
    val controllers = CopyOnWriteArrayList<FakeController>()
    try {
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        lateinit var rows: InlineVoiceRows
        lateinit var root: LinearLayout
        scenario.onActivity { activity ->
          root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            // A plain View measured with wrap_content consumes the available height.
            addView(View(activity).apply { id = R.id.audio_view }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
          }
          activity.findViewById<ViewGroup>(android.R.id.content).addView(root)
          rows = InlineVoiceRows(activity, thread, {}, {}, { _, _, _ -> }, configured = true) {
            FakeController().also { controllers.add(it) }
          }
          rows.bind(root, record)
        }
        val device = UiDevice.getInstance(instrumentation)
        val transcribe = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__transcribe))
        assertRowReady(device, scenario, root, source, controllers, "First row")
        device.findObject(transcribe).click()
        waitUntil("Transcription did not start") { controllers.last().requested == source }
        val active = controllers.last()
        scenario.onActivity { rows.unbind(root) }
        SignalDatabase.messages.deleteMessage(message)
        waitUntil("Deleting a recycled note did not close its active controller") { active.closed }
      }
    } finally {
      if (SignalDatabase.messages.getMessageRecordOrNull(message) != null) SignalDatabase.messages.deleteMessage(message)
    }
  }

  @Test fun textOnlyConfirmationGuardsTranscriptionAndTimestampSeek() {
    assumeTrue("Requires TrailBlazer Beta text-only mode", CollieFlags.voiceTranscription && CollieFlags.textOnlyMode)
    val recipient = harness.others.single()
    val thread = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(recipient))
    val message = insert(thread, byteArrayOf(1, 2, 3, 4), voiceNote = true)
    val record = requireNotNull(SignalDatabase.messages.getMessageRecordOrNull(message)).withAttachments()
    val source = requireNotNull(VoiceNoteSource.from(record))
    val controllers = CopyOnWriteArrayList<FakeController>()
    val sought = AtomicReference<Pair<Long, Long>>()
    val device = UiDevice.getInstance(instrumentation)
    ChatTextOnlyMode.setEnabled(recipient.toLong(), true)
    try {
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        lateinit var root: LinearLayout
        scenario.onActivity { activity ->
          root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(View(activity).apply { id = R.id.audio_view }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
          }
          activity.findViewById<ViewGroup>(android.R.id.content).addView(root)
          val rows = InlineVoiceRows(activity, thread, {}, {}, { _, id, position -> sought.set(id to position) },
            confirmMedia = { action -> ChatTextOnlyModeDialogs.confirmOpenIfNeeded(activity, recipient) { action() } },
            configured = true) { FakeController().also { controllers.add(it) } }
          rows.bind(root, record)
        }
        assertRowReady(device, scenario, root, source, controllers, "Text-only row")
        val transcribe = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__transcribe))
        val open = By.text(harness.context.getString(R.string.ChatTextOnlyMode__confirm_open_action))
        val cancel = By.text(harness.context.getString(android.R.string.cancel))
        device.findObject(transcribe).click()
        assertTrue("Transcription confirmation missing", device.wait(Until.hasObject(open), 10_000))
        device.findObject(cancel).click()
        instrumentation.waitForIdleSync()
        assertNull("Dismissal started transcription", controllers.last().requested)
        device.findObject(transcribe).click()
        assertTrue(device.wait(Until.hasObject(open), 10_000))
        device.findObject(open).click()
        waitUntil("Confirmation did not start transcription") { controllers.last().requested == source }
        instrumentation.runOnMainSync { controllers.last().state.value = SpeechDogState.Result(source, "Second transcript", listOf(SpeechDogSegment(12_000, 13_000, "Second transcript"))) }
        assertTrue(device.wait(Until.hasObject(By.text("0:12")), 10_000))
        device.findObject(By.text("0:12")).click()
        assertTrue("Seek confirmation missing", device.wait(Until.hasObject(open), 10_000))
        device.findObject(cancel).click()
        instrumentation.waitForIdleSync()
        assertNull("Dismissal sought audio", sought.get())
        device.findObject(By.text("0:12")).click()
        assertTrue(device.wait(Until.hasObject(open), 10_000))
        device.findObject(open).click()
        waitUntil("Confirmation did not seek audio") { sought.get() != null }
        assertEquals(message to 12_000L, sought.get())
        sought.set(null)
        device.findObject(By.text("0:12")).click()
        assertTrue(device.wait(Until.hasObject(open), 10_000))
        SignalDatabase.messages.deleteMessage(message)
        device.findObject(open).click()
        assertTrue("Deleted transcript remained visible", device.wait(Until.gone(By.text("Second transcript")), 10_000))
        assertNull("Confirmation sought a deleted note", sought.get())
      }
    } finally {
      ChatTextOnlyMode.setEnabled(recipient.toLong(), false)
      if (SignalDatabase.messages.getMessageRecordOrNull(message) != null) SignalDatabase.messages.deleteMessage(message)
    }
  }

  @Test fun conversationOwnerRejectsLateResultsAfterCancellationRecycleAndLock() {
    assumeTrue("Requires TrailBlazer Beta", CollieFlags.voiceTranscription)
    val thread = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(harness.others.single()))
    val first = insert(thread, byteArrayOf(1, 2, 3, 4), voiceNote = true)
    val second = insert(thread, byteArrayOf(5, 6, 7, 8), voiceNote = true)
    val firstRecord = requireNotNull(SignalDatabase.messages.getMessageRecordOrNull(first)).withAttachments()
    val secondRecord = requireNotNull(SignalDatabase.messages.getMessageRecordOrNull(second)).withAttachments()
    val firstSource = requireNotNull(VoiceNoteSource.from(firstRecord))
    val secondSource = requireNotNull(VoiceNoteSource.from(secondRecord))
    val controllers = CopyOnWriteArrayList<FakeController>()
    val device = UiDevice.getInstance(instrumentation)
    val transcribe = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__transcribe))
    val sought = AtomicReference<Pair<Long, Long>>()
    val pickerCleared = AtomicBoolean()
    val secret = KeyCachingService.getMasterSecret()
    var locked = false
    try {
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        lateinit var rows: InlineVoiceRows
        lateinit var root: LinearLayout
        scenario.onActivity { activity ->
          root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            // Leave room for the transcription row below the audio placeholder.
            addView(View(activity).apply { id = R.id.audio_view }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
          }
          activity.findViewById<ViewGroup>(android.R.id.content).addView(root)
          rows = InlineVoiceRows(activity, thread, {}, { pickerCleared.set(true) }, { _, id, position -> sought.set(id to position) }, configured = true) {
            FakeController().also { controllers.add(it) }
          }
          rows.bind(root, firstRecord)
        }
        assertRowReady(device, scenario, root, firstSource, controllers, "First row")
        device.findObject(transcribe).click()
        waitUntil("First transcription did not start") { controllers.first().requested == firstSource }
        val failed = controllers.first()
        instrumentation.runOnMainSync { failed.state.value = SpeechDogState.Error }
        val retry = By.text(harness.context.getString(R.string.CollieVoiceTranscription__retry))
        assertTrue("Retry was hidden after transcription error", device.wait(Until.hasObject(retry), 10_000))
        device.findObject(retry).click()
        waitUntil("Retry did not close the failed controller and start on a fresh one") {
          failed.closed && controllers.size > 1 && controllers.last().requested == firstSource
        }
        val cancelled = controllers.last()
        instrumentation.runOnMainSync { cancelled.state.value = SpeechDogState.Transcribing(firstSource, listOf(SpeechDogSegment(0, 1000, "Partial first"))) }
        assertTrue(device.wait(Until.hasObject(By.text("Partial first")), 10_000))
        device.findObject(By.text(harness.context.getString(R.string.CollieVoiceTranscription__cancel))).click()
        waitUntil("Cancellation did not close the controller") { cancelled.closed }
        instrumentation.runOnMainSync { cancelled.state.value = SpeechDogState.Result(firstSource, "Late cancelled result", emptyList()) }
        assertTrue("Cancelled preview remained visible", device.wait(Until.gone(By.text("Partial first")), 10_000))

        scenario.onActivity { rows.bind(root, secondRecord) }
        assertRowReady(device, scenario, root, secondSource, controllers, "Recycled row")
        device.findObject(transcribe).click()
        waitUntil("Second transcription did not start") { controllers.last().requested == secondSource }
        val current = controllers.last()
        instrumentation.runOnMainSync {
          current.state.value = SpeechDogState.Result(secondSource, "Second transcript", listOf(SpeechDogSegment(12_000, 13_000, "Second transcript")))
        }
        assertTrue("Second transcript did not render", device.wait(Until.hasObject(By.text("Second transcript")), 10_000))
        assertTrue("Cancelled result appeared in a recycled row", !device.hasObject(By.text("Late cancelled result")))
        val timestamp = By.text("0:12")
        assertTrue("Timestamp control did not render", device.wait(Until.hasObject(timestamp), 10_000))
        device.findObject(timestamp).click()
        waitUntil("Timestamp did not reach the conversation seek callback") { sought.get() != null }
        assertEquals(second to 12_000L, sought.get())

        instrumentation.runOnMainSync {
          KeyCachingService.clearMasterSecret()
          locked = true
          VoiceTranscriptionUiSessions.onLock()
          current.state.value = SpeechDogState.Result(secondSource, "Late locked result", emptyList())
        }
        assertTrue("Vault did not enter locked state", KeyCachingService.isLocked())
        assertTrue("Lock did not clear the model picker", pickerCleared.get())
        assertTrue("Lock did not close the controller", current.closed)
        assertTrue("Transcript survived lock", device.wait(Until.gone(By.text("Second transcript")), 10_000))
        assertTrue("Late result appeared after lock", !device.hasObject(By.text("Late locked result")))
      }
    } finally {
      if (locked) {
        KeyCachingService.setMasterSecret(secret)
        instrumentation.runOnMainSync { TranscriptionSessions.onUnlock() }
      } else {
        secret.close()
      }
      SignalDatabase.messages.deleteMessage(first)
      SignalDatabase.messages.deleteMessage(second)
    }
  }

  @Test fun verifiedCompanionTranscribesConversationAndLockCleanupRemovesTranscript() {
    assumeTrue("Set speechDogFixtureTest=true for the provisioned companion fixture", InstrumentationRegistry.getArguments().getString("speechDogFixtureTest") == "true")
    assumeTrue("Requires TrailBlazer Beta", CollieFlags.voiceTranscription)
    assertNotNull("Install the companion pinned by this build", SpeechDogIdentity(harness.context, SpeechDogPolicy.configured()).service())
    val fixture = File(requireNotNull(harness.context.getExternalFilesDir(null)), InstrumentationRegistry.getArguments().getString("speechDogFixture") ?: "speech.aac")
    val audio = fixture.readBytes()
    val recipient = harness.others.single()
    val thread = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(recipient))
    val message = insert(thread, audio, voiceNote = true)
    audio.fill(0)
    try {
      assertNotNull("Fixture must be an eligible stored voice note", VoiceNoteSource.from(requireNotNull(SignalDatabase.messages.getMessageRecordOrNull(message)).withAttachments()))
      withConversation(thread) {
        val device = UiDevice.getInstance(instrumentation)
        val transcribe = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__transcribe))
        assertTrue("Verified companion must have a model installed", device.wait(Until.hasObject(transcribe), 30_000))
        device.findObject(transcribe).click()
        val transcript = By.text(Pattern.compile(".*country.*", Pattern.CASE_INSENSITIVE or Pattern.DOTALL))
        assertTrue("Public speech fixture should produce a transcript", device.wait(Until.hasObject(transcript), 120_000))

        // Exercise the same synchronous UI cleanup invoked by the vault lock path.
        instrumentation.runOnMainSync { VoiceTranscriptionUiSessions.clearAll() }
        assertTrue("Lock cleanup left transcript visible", device.wait(Until.gone(transcript), 10_000))
      }
    } finally {
      SignalDatabase.messages.deleteMessage(message)
    }
  }

  @Test fun busyModelRetryRechecksTheRealCompanion() {
    assumeTrue("Set speechDogFixtureTest=true for the provisioned companion fixture", InstrumentationRegistry.getArguments().getString("speechDogFixtureTest") == "true")
    assumeTrue("Requires TrailBlazer Beta", CollieFlags.voiceTranscription)
    assertNotNull("Install the companion pinned by this build", SpeechDogIdentity(harness.context, SpeechDogPolicy.configured()).service())
    val audio = File(requireNotNull(harness.context.getExternalFilesDir(null)), "speech.aac").readBytes()
    val thread = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(harness.others.single()))
    val message = try { insert(thread, audio, voiceNote = true) } finally { audio.fill(0) }
    // Hold the real process-wide provisioning slot on the test thread, making the
    // controller's authenticated status query deterministically encounter contention.
    val field = SpeechDogModelProvisioner::class.java.getDeclaredField("installationLock").apply { isAccessible = true }
    val slot = field.get(null) as java.util.concurrent.locks.ReentrantLock
    slot.lock()
    try {
      withConversation(thread) {
        val device = UiDevice.getInstance(instrumentation)
        val busy = By.text(harness.context.getString(R.string.CollieVoiceTranscription__model_busy))
        assertTrue("Real controller did not report the busy provisioning slot", device.wait(Until.hasObject(busy), 30_000))
        val retry = By.text(harness.context.getString(R.string.CollieVoiceTranscription__retry))
        assertTrue("Busy retry action was not available", device.wait(Until.hasObject(retry), 10_000))
        slot.unlock()
        device.findObject(retry).click()
        val transcribe = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__transcribe))
        assertTrue("Authenticated retry did not return the installed model to Ready", device.wait(Until.hasObject(transcribe), 30_000))
      }
    } finally {
      if (slot.isHeldByCurrentThread) slot.unlock()
      SignalDatabase.messages.deleteMessage(message)
    }
  }

  @Test fun importsPublicModelsAndTranscribesStoredConversationVoiceNote() {
    assumeTrue("Set speechDogImportFixtureTest=true for the clean companion and public model fixtures", InstrumentationRegistry.getArguments().getString("speechDogImportFixtureTest") == "true")
    assumeTrue("Requires TrailBlazer Beta", CollieFlags.voiceTranscription)
    assertNotNull("Install the companion authenticated by this build's SpeechDog pins", SpeechDogIdentity(harness.context, SpeechDogPolicy.configured()).service())
    val fixture = File(requireNotNull(harness.context.getExternalFilesDir(null)), InstrumentationRegistry.getArguments().getString("speechDogFixture") ?: "speech.aac")
    assertTrue("Missing public speech fixture: ${fixture.absolutePath}", fixture.isFile)
    val audio = fixture.readBytes()
    val thread = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(harness.others.single()))
    val message = try { insert(thread, audio, voiceNote = true) } finally { audio.fill(0) }
    val sourcesBefore = downloadSourceIds()
    reportImport("sources_before", if (sourcesBefore == null || sourcesBefore.any { it.isEmpty() }) "unobservable" else "visible")
    try {
      assertNotNull("Speech fixture must be stored as an eligible voice note", VoiceNoteSource.from(requireNotNull(SignalDatabase.messages.getMessageRecordOrNull(message)).withAttachments()))
      // Keep the scenario alive while both external picker activities deliver their results.
      withConversation(thread) { scenario ->
        val device = UiDevice.getInstance(instrumentation)
        val install = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__install_model_description))
        assertTrue("Expected a clean authenticated companion without an installed model", device.wait(Until.hasObject(install), 30_000))
        device.findObject(install).click()
        val select = By.text(harness.context.getString(R.string.CollieVoiceTranscription__import_model))
        assertTrue("Inline model file selection was not shown", device.wait(Until.hasObject(select), 10_000))
        device.findObject(select).click()
        val firstPickerWindow = selectDownload(device, "en-es-it-pt.tzf.gz")
        waitForSecondPicker(firstPickerWindow)
        selectDownload(device, "silero_vad.onnx.gz")
        waitForConversationReturn(scenario)
        val transcribe = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__transcribe))
        val uiReady = device.wait(Until.hasObject(transcribe), 180_000)
        reportImport("install_ui", if (uiReady) "ready" else "not_ready")
        val afterImport = authenticatedModelState()
        reportImport("model_after_import", stateLabel(afterImport))
        val afterReconnect = authenticatedModelState()
        reportImport("model_after_reconnect", stateLabel(afterReconnect))
        assertEquals("Authenticated model state after import", 1, afterImport)
        assertEquals("Authenticated model state after reconnect", 1, afterReconnect)
        assertTrue("Imported models did not become ready through the authenticated companion", uiReady)
        device.findObject(transcribe).click()
        val transcript = By.text(Pattern.compile(".*country.*", Pattern.CASE_INSENSITIVE or Pattern.DOTALL))
        assertTrue("Stored public speech fixture did not produce the expected word 'country'", device.wait(Until.hasObject(transcript), 120_000))
        val expand = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__expand))
        assertTrue("Expand action must be available", device.wait(Until.hasObject(expand), 10_000))
        device.findObject(expand).click()
        val collapse = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__collapse))
        assertTrue("Expanded transcript must expose collapse", device.wait(Until.hasObject(collapse), 10_000))
      }
    } finally {
      val sourcesAfter = downloadSourceIds()
      reportImport("sources_after", when {
        sourcesBefore == null || sourcesAfter == null || sourcesBefore.any { it.isEmpty() } -> "unobservable"
        sourcesBefore.zip(sourcesAfter).all { (before, after) -> after.containsAll(before) } -> "retained"
        else -> "no_longer_visible"
      })
      SignalDatabase.messages.deleteMessage(message)
    }
  }

  private fun reportImport(key: String, value: String) {
    instrumentation.sendStatus(0, Bundle().apply { putString("speechdog_import_$key", value) })
  }

  private fun stateLabel(state: Int?): String = when (state) {
    1 -> "installed"
    0 -> "absent_or_unverified"
    null -> "unavailable"
    else -> "unknown"
  }

  /** A fresh authenticated handshake on every call; never infer identity from the installed APK. */
  private fun authenticatedModelState(): Int? {
    val ready = CountDownLatch(1)
    val connected = AtomicBoolean()
    val executor = Executors.newSingleThreadExecutor()
    val listener = object : SpeechDogBinding.Listener {
      override fun onReady() { connected.set(true); ready.countDown() }
      override fun onDisconnected() { ready.countDown() }
      override fun onResultAvailable(sessionId: Long) = Unit
      override fun onError(sessionId: Long, code: Int) = Unit
    }
    val binding = SpeechDogBinding(harness.context, SpeechDogIdentity(harness.context, SpeechDogPolicy.configured()), executor, listener)
    return try {
      if (!binding.bind() || !ready.await(30, TimeUnit.SECONDS) || !connected.get()) null
      else runCatching { binding.modelState(ModelPacks.TINYASR_MULTILINGUAL_V1) }.getOrNull()
    } finally {
      binding.close()
      executor.shutdownNow()
    }
  }

  /** Scoped storage may hide picker sources; absence is therefore reported as unobservable. */
  private fun downloadSourceIds(): List<Set<Long>>? = runCatching {
    val ids = mutableListOf<Set<Long>>()
    for (name in listOf("en-es-it-pt.tzf.gz", "silero_vad.onnx.gz")) {
      val found = mutableSetOf<Long>()
      val cursor = harness.context.contentResolver.query(
        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
        arrayOf(MediaStore.Downloads._ID),
        "${MediaStore.Downloads.DISPLAY_NAME} = ?",
        arrayOf(name),
        null
      ) ?: return null
      cursor.use { while (it.moveToNext()) found.add(it.getLong(0)) }
      ids.add(found)
    }
    ids
  }.getOrNull()

  private fun selectDownload(device: UiDevice, filename: String): Int {
    val file = By.text(filename)
    if (!device.wait(Until.hasObject(file), 5_000)) {
      val roots = By.desc("Show roots")
      assertTrue("Document picker did not show $filename or its navigation menu", device.wait(Until.hasObject(roots), 15_000))
      device.findObject(roots).click()
      val downloads = By.text("Downloads")
      assertTrue("Document picker has no Downloads location for $filename", device.wait(Until.hasObject(downloads), 10_000))
      device.findObject(downloads).click()
    }
    assertTrue("Document picker did not show $filename in Downloads", device.wait(Until.hasObject(file), 20_000))
    val pickerWindow = checkNotNull(activePickerWindowId()) { "DocumentsUI window was not active before selecting $filename" }
    device.findObject(file).click()
    return pickerWindow
  }

  private fun activePickerWindowId(): Int? {
    return instrumentation.uiAutomation.windows.firstOrNull { window ->
      window.isActive && window.root?.packageName?.toString()?.endsWith(".documentsui") == true
    }?.id
  }

  private fun waitForSecondPicker(firstWindow: Int) {
    val deadline = SystemClock.uptimeMillis() + 30_000
    do {
      val currentWindow = activePickerWindowId()
      if (currentWindow != null && currentWindow != firstWindow) return
      SystemClock.sleep(50)
    } while (SystemClock.uptimeMillis() < deadline)
    throw AssertionError("Second DocumentsUI picker did not open (first window=$firstWindow, active picker window=${activePickerWindowId()})")
  }

  private fun waitForConversationReturn(scenario: ActivityScenario<MainActivity>) {
    val deadline = SystemClock.uptimeMillis() + 30_000
    var recyclerShown = false
    do {
      if (scenario.state == Lifecycle.State.RESUMED) {
        scenario.onActivity { activity ->
          recyclerShown = activity.findViewById<View>(R.id.conversation_item_recycler)?.isShown == true
        }
        if (recyclerShown && scenario.state == Lifecycle.State.RESUMED && activePickerWindowId() == null) return
      }
      SystemClock.sleep(50)
    } while (SystemClock.uptimeMillis() < deadline)
    throw AssertionError("Conversation did not return after model selection (activity state=${scenario.state}, recycler shown=$recyclerShown, active picker window=${activePickerWindowId()})")
  }

  @Test fun ordinaryAudioDoesNotGetVoiceTranscriptionRow() {
    assumeTrue("Requires TrailBlazer Beta", CollieFlags.voiceTranscription)
    val recipient = harness.others.single()
    val thread = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(recipient))
    val message = insert(thread, byteArrayOf(1, 2, 3, 4), voiceNote = false)
    try {
      val record = requireNotNull(SignalDatabase.messages.getMessageRecordOrNull(message)).withAttachments()
      assertNotNull("Ordinary audio fixture must contain its stored attachment", (record as MmsMessageRecord).slideDeck.audioSlide)
      assertNull("Ordinary audio must not be eligible", VoiceNoteSource.from(record))
      withConversation(thread) { scenario ->
        waitUntil("Audio message did not render") {
          var rendered = false
          scenario.onActivity { activity -> rendered = activity.findViewById<View>(R.id.audio_view)?.isShown == true }
          rendered
        }
        scenario.onActivity { activity ->
          val audioView = requireNotNull(activity.findViewById<View>(R.id.audio_view))
          val parent = audioView.parent as android.view.ViewGroup
          assertTrue("Ordinary audio acquired an inline transcription composition", parent.descendants.none { it is ComposeView })
        }
      }
    } finally {
      SignalDatabase.messages.deleteMessage(message)
    }
  }

  private fun insert(thread: Long, bytes: ByteArray, voiceNote: Boolean): Long {
    val uri = AppDependencies.blobs.forData(bytes).withMimeType("audio/aac").createForSingleSessionInMemory()
    val attachment = UriAttachmentBuilder.build(1, uri, "audio/aac", AttachmentTable.TRANSFER_PROGRESS_DONE, bytes.size.toLong(), voiceNote = voiceNote)
    val now = lastTimestamp.updateAndGet { previous -> maxOf(System.currentTimeMillis(), previous + 1) }
    return SignalDatabase.messages.insertMessageInbox(
      IncomingMessage(type = MessageType.NORMAL, from = harness.others.single(), sentTimeMillis = now, serverTimeMillis = now, receivedTimeMillis = now, attachments = listOf(attachment)),
      thread
    ).get().messageId
  }

  private fun withConversation(thread: Long, action: (ActivityScenario<MainActivity>) -> Unit) {
    SignalDatabase.threads.setRead(thread)
    val intent = ConversationIntents.createBuilderSync(harness.context, harness.others.single(), thread).build()
    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
      scenario.onActivity { activity ->
        val previous = activity.intent
        instrumentation.callActivityOnNewIntent(activity, Intent(intent))
        activity.intent = previous
      }
      waitUntil("Synthetic conversation did not open") {
        var shown = false
        scenario.onActivity { shown = it.findViewById<View>(R.id.conversation_item_recycler)?.isShown == true }
        shown
      }
      action(scenario)
    }
  }

  private fun waitUntil(message: String, condition: () -> Boolean) {
    val deadline = SystemClock.uptimeMillis() + 20_000
    do {
      if (condition()) return
      SystemClock.sleep(50)
    } while (SystemClock.uptimeMillis() < deadline)
    throw AssertionError(message)
  }

  private fun assertRowReady(
    device: UiDevice,
    scenario: ActivityScenario<MainActivity>,
    root: ViewGroup,
    source: VoiceNoteSource,
    controllers: List<FakeController>,
    label: String
  ) {
    val selector = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__transcribe))
    if (device.wait(Until.hasObject(selector), 20_000)) return

    var viewDetails = "activity unavailable"
    scenario.onActivity {
      val compositions = root.descendants.filterIsInstance<ComposeView>().toList()
      viewDetails = "root shown=${root.isShown}, size=${root.width}x${root.height}, " +
        "compositions=${compositions.map { view -> "shown=${view.isShown}, size=${view.width}x${view.height}" }}"
    }
    val controller = controllers.lastOrNull()
    throw AssertionError(
      "$label did not become ready: source current=${source.isCurrent()}, locked=${KeyCachingService.isLocked()}, " +
        "controllers=${controllers.size}, last state=${controller?.state?.value}, last closed=${controller?.closed}, $viewDetails"
    )
  }
}
