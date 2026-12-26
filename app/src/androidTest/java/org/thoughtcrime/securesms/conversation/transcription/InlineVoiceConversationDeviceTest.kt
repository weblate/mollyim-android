/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.descendants
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.findFragment
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.collie.translation.ipc.v1.SubmitAck
import org.collie.translation.ipc.v1.TranslationContract
import org.collie.translation.ipc.v1.TranslationRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.ScreenLockController
import org.thoughtcrime.securesms.conversation.ConversationIntents
import org.thoughtcrime.securesms.conversation.textonly.ChatTextOnlyMode
import org.thoughtcrime.securesms.conversation.textonly.ChatTextOnlyModeDialogs
import org.thoughtcrime.securesms.conversation.translation.CollieglotIdentity
import org.thoughtcrime.securesms.conversation.translation.InlineTranslationPreferences
import org.thoughtcrime.securesms.conversation.translation.InlineTranslationRowView
import org.thoughtcrime.securesms.conversation.translation.InlineTranslationSession
import org.thoughtcrime.securesms.conversation.translation.InlineTranslationUiState
import org.thoughtcrime.securesms.conversation.translation.TranslationDirection
import org.thoughtcrime.securesms.conversation.translation.TranslationProviderConnection
import org.thoughtcrime.securesms.conversation.v2.ConversationAdapterV2
import org.thoughtcrime.securesms.conversation.v2.ConversationFragment
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.DraftTable
import org.thoughtcrime.securesms.database.MessageType
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.UriAttachmentBuilder
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.withAttachments
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mms.IncomingMessage
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.profiles.ProfileName
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.service.KeyCachingService
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

  private class FakeController(
    private val initialBoundState: SpeechDogState = SpeechDogState.Ready
  ) : InlineVoiceController {
    override val state = MutableStateFlow<SpeechDogState>(SpeechDogState.Unavailable)
    @Volatile var closed = false
    @Volatile var requested: VoiceNoteSource? = null
    override fun bind() { state.value = SpeechDogState.Connecting; state.value = initialBoundState }
    override fun transcribe(source: VoiceNoteSource) { requested = source; state.value = SpeechDogState.Transcribing(source, emptyList()) }
    override fun retry() = Unit
    override fun allowUnofficial(wrongKey: SpeechDogState.WrongKey): Boolean = true
    override fun close() { closed = true }
  }

  @Test fun speechDogStatesRenderInConversationAndWrongKeyWarning() {
    assumeTrue("Requires TrailBlazer Beta", CollieFlags.voiceTranscription)
    val recipient = harness.others.single()
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    val previousAutoLock = ScreenLockController.autoLock
    val previousLockAtStart = ScreenLockController.lockScreenAtStart
    val captureProof = InstrumentationRegistry.getArguments().getString("speechDogScreenshots") == "true"
    val thread = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(recipient))
    val message = insert(thread, byteArrayOf(1, 2, 3, 4), voiceNote = true)
    val controller = FakeController(initialBoundState = SpeechDogState.NeedsModel)
    try {
      SignalStore.settings.isScreenSecurityEnabled = false
      ScreenLockController.enableAutoLock(false)
      ScreenLockController.lockScreenAtStart = false
      SignalDatabase.recipients.setProfileName(recipient, ProfileName.fromParts("Jordan", ""))
      InlineVoiceRows.testConfiguredOverride = true
      InlineVoiceRows.testControllerFactory = { controller }

      withConversation(thread) { scenario ->
        val device = UiDevice.getInstance(instrumentation)
        val openSpeechDog = By.text(harness.context.getString(R.string.CollieVoiceTranscription__open_speechdog))
        assertTrue("NeedsModel Open SpeechDog button missing", device.wait(Until.hasObject(openSpeechDog), 20_000))
        if (captureProof) captureConversationScreenshot(scenario, "01-needs-model-open-speechdog.png")

        instrumentation.runOnMainSync {
          controller.state.value = SpeechDogState.UpdateRequired(installedVersion = 20L, minimumVersion = 24L)
        }
        val updateSpeechDog = By.text(harness.context.getString(R.string.CollieVoiceTranscription__update_speechdog))
        assertTrue("UpdateRequired Update SpeechDog button missing", device.wait(Until.hasObject(updateSpeechDog), 20_000))
        if (captureProof) captureConversationScreenshot(scenario, "02-update-required.png")

        instrumentation.runOnMainSync {
          controller.state.value = SpeechDogState.WrongKey(
            packageName = SpeechDogIdentity.PACKAGE,
            certificateSha256 = "f".repeat(64),
            firstInstallTime = 1_700_000_000_000L,
            revoked = false
          )
        }
        val review = By.text(harness.context.getString(R.string.CollieVoiceTranscription__wrong_key_review))
        assertTrue("WrongKey Review action missing", device.wait(Until.hasObject(review), 20_000))
        device.findObject(review).click()

        val warningTitle = By.text(harness.context.getString(R.string.CollieVoiceTranscription__wrong_key_title))
        val dontUse = By.text(harness.context.getString(R.string.CollieVoiceTranscription__wrong_key_dont_use))
        val useAnyway = By.text(harness.context.getString(R.string.CollieVoiceTranscription__wrong_key_use_anyway))
        assertTrue("WrongKey warning title missing", device.wait(Until.hasObject(warningTitle), 10_000))
        assertTrue("WrongKey Don't use button missing", device.hasObject(dontUse))
        assertTrue("WrongKey Use anyway button missing", device.hasObject(useAnyway))
        if (captureProof) captureConversationScreenshot(scenario, "03-wrong-key-warning-dialog.png")

        device.findObject(dontUse).click()
        assertTrue("WrongKey dialog did not dismiss", device.wait(Until.gone(warningTitle), 10_000))
      }
    } finally {
      InlineVoiceRows.testControllerFactory = null
      InlineVoiceRows.testConfiguredOverride = null
      SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
      ScreenLockController.enableAutoLock(previousAutoLock)
      ScreenLockController.lockScreenAtStart = previousLockAtStart
      SignalDatabase.messages.deleteMessage(message)
    }
  }

  @Test fun transcriptionStatesLayoutAndSingleRetryProof() {
    assumeTrue("Requires TrailBlazer Beta", CollieFlags.voiceTranscription)
    val recipient = harness.others.single()
    val contact = Recipient.resolved(recipient)
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    val previousAutoLock = ScreenLockController.autoLock
    val previousLockAtStart = ScreenLockController.lockScreenAtStart
    val captureProof = InstrumentationRegistry.getArguments().getString("speechDogScreenshots") == "true"
    val thread = SignalDatabase.threads.getOrCreateThreadIdFor(contact)
    val incomingShort = insert(thread, byteArrayOf(1, 2, 3, 4), voiceNote = true)
    val outgoingLong = insertOutgoing(thread, contact, byteArrayOf(5, 6, 7, 8))
    val outgoingThird = insertOutgoing(thread, contact, byteArrayOf(9, 10, 11, 12))
    val controllers = CopyOnWriteArrayList<FakeController>()
    try {
      SignalStore.settings.isScreenSecurityEnabled = false
      ScreenLockController.enableAutoLock(false)
      ScreenLockController.lockScreenAtStart = false
      SignalDatabase.recipients.setProfileName(recipient, ProfileName.fromParts("Jordan", ""))
      InlineVoiceRows.testConfiguredOverride = true
      InlineVoiceRows.testControllerFactory = { FakeController(initialBoundState = SpeechDogState.Ready).also { controllers.add(it) } }

      val shortSource = requireNotNull(VoiceNoteSource.from(requireNotNull(SignalDatabase.messages.getMessageRecordOrNull(incomingShort)).withAttachments()))
      val longSource = requireNotNull(VoiceNoteSource.from(requireNotNull(SignalDatabase.messages.getMessageRecordOrNull(outgoingLong)).withAttachments()))
      val thirdSource = requireNotNull(VoiceNoteSource.from(requireNotNull(SignalDatabase.messages.getMessageRecordOrNull(outgoingThird)).withAttachments()))

      withConversation(thread) { scenario ->
        val device = UiDevice.getInstance(instrumentation)
        val transcribe = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__transcribe))
        assertTrue("Transcribe buttons missing", device.wait(Until.hasObject(transcribe), 20_000))
        if (captureProof) captureConversationScreenshot(scenario, "04-idle-ready.png")

        val activeController = controllers.last()
        instrumentation.runOnMainSync {
          activeController.state.value = SpeechDogState.Result(
            shortSource,
            "Hey, are we still on for dinner tonight?",
            listOf(SpeechDogSegment(0L, 2_400L, "Hey, are we still on for dinner tonight?"))
          )
        }
        assertTrue("Short transcript missing", device.wait(Until.hasObject(By.text("Hey, are we still on for dinner tonight?")), 10_000))
        assertTrue("Timestamp chips must not render below transcript", !device.hasObject(By.text("0:00")))
        assertTrue("Inline Copy button must not render inside bubble", !device.hasObject(By.text(harness.context.getString(R.string.CollieVoiceTranscription__copy))))

        instrumentation.runOnMainSync {
          activeController.state.value = SpeechDogState.Result(
            longSource,
            "First sentence here about the weekend plans. Second sentence after a quick pause. Third sentence keeps going with a few extra details. Fourth sentence wraps everything up nicely.",
            listOf(
              SpeechDogSegment(0L, 2_000L, "First sentence here about the weekend plans."),
              SpeechDogSegment(3_000L, 5_000L, "Second sentence after a quick pause."),
              SpeechDogSegment(6_000L, 9_000L, "Third sentence keeps going with a few extra details."),
              SpeechDogSegment(10_000L, 12_000L, "Fourth sentence wraps everything up nicely.")
            )
          )
        }
        val expandChevron = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__expand))
        val collapseChevron = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__collapse))
        assertTrue("Long transcript expand chevron missing", device.wait(Until.hasObject(expandChevron), 10_000))

        device.findObject(transcribe).click()
        waitUntil("Third transcription did not start") { controllers.last().requested == thirdSource }
        instrumentation.runOnMainSync {
          controllers.last().state.value = SpeechDogState.Transcribing(
            thirdSource,
            listOf(SpeechDogSegment(0L, 1_500L, "Sounds good, I'll head over in"))
          )
        }
        assertTrue("Running state missing", device.wait(Until.hasObject(By.text(harness.context.getString(R.string.CollieVoiceTranscription__transcribing_short))), 10_000))
        if (captureProof) captureConversationScreenshot(scenario, "05-complete-and-running.png")

        // Verify compact expand/collapse chevron works cleanly.
        device.findObject(expandChevron).click()
        assertTrue("Collapse chevron missing after expand", device.wait(Until.hasObject(collapseChevron), 10_000))
        if (captureProof) captureConversationScreenshot(scenario, "05b-expanded-chevron.png")
        device.findObject(collapseChevron).click()
        assertTrue("Expand chevron missing after collapse", device.wait(Until.hasObject(expandChevron), 10_000))

        // Verify holding on the transcribed voice message opens the context menu with Copy transcript.
        device.findObject(By.text("Hey, are we still on for dinner tonight?")).longClick()
        val copyTranscriptItem = By.text(harness.context.getString(R.string.CollieVoiceTranscription__copy_transcript))
        assertTrue("Copy transcript context menu item missing on long press", device.wait(Until.hasObject(copyTranscriptItem), 10_000))
        if (captureProof) captureConversationScreenshot(scenario, "05c-long-press-copy-transcript.png")
        device.findObject(copyTranscriptItem).click()
        assertTrue("Context menu did not dismiss after copying transcript", device.wait(Until.gone(copyTranscriptItem), 10_000))
        var copiedText: String? = null
        scenario.onActivity { activity ->
          val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
          copiedText = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        }
        assertEquals("Hey, are we still on for dinner tonight?", copiedText)

        instrumentation.runOnMainSync {
          controllers.last().state.value = SpeechDogState.Error
        }
        val failedText = By.text(harness.context.getString(R.string.CollieVoiceTranscription__failed))
        val retryText = By.text(harness.context.getString(R.string.CollieVoiceTranscription__retry))
        val unavailableText = By.text(harness.context.getString(R.string.CollieVoiceTranscription__model_unavailable))
        assertTrue("Failed callout missing", device.wait(Until.hasObject(failedText), 10_000))
        assertTrue("Per-note error must not show model unavailable", !device.hasObject(unavailableText))
        assertEquals("Exactly one Try again button should appear", 1, device.findObjects(retryText).size)
        if (captureProof) captureConversationScreenshot(scenario, "06-single-error-retry.png")

        // Tap Try again to retry on a fresh controller, then simulate companion disconnect mid-transcription.
        device.findObject(retryText).click()
        waitUntil("Retry did not restart third transcription on fresh controller") {
          controllers.size > 1 && controllers.last().requested == thirdSource
        }
        instrumentation.runOnMainSync {
          controllers.last().state.value = SpeechDogState.Unavailable
        }
        assertTrue("Failed callout should remain single under Unavailable", device.wait(Until.hasObject(failedText), 10_000))
        assertTrue("Model unavailable must not duplicate Failed callout", !device.hasObject(unavailableText))
        assertEquals("Unavailable + Failed must still show exactly one Try again button", 1, device.findObjects(retryText).size)
        if (captureProof) captureConversationScreenshot(scenario, "07-unavailable-with-failed-single-retry.png")
      }
    } finally {
      InlineVoiceRows.testControllerFactory = null
      InlineVoiceRows.testConfiguredOverride = null
      SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
      ScreenLockController.enableAutoLock(previousAutoLock)
      ScreenLockController.lockScreenAtStart = previousLockAtStart
      SignalDatabase.messages.deleteMessage(incomingShort)
      SignalDatabase.messages.deleteMessage(outgoingLong)
      SignalDatabase.messages.deleteMessage(outgoingThird)
    }
  }

  @Test fun translatedVoiceTranscriptStatesAndGlobeMenuProof() {
    assumeTrue("Requires TrailBlazer Beta", CollieFlags.voiceTranscription && CollieFlags.inlineTranslation)
    val recipient = harness.others.single()
    val contact = Recipient.resolved(recipient)
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    val previousAutoLock = ScreenLockController.autoLock
    val previousLockAtStart = ScreenLockController.lockScreenAtStart
    val captureProof = InstrumentationRegistry.getArguments().getString("speechDogScreenshots") == "true"
    val thread = SignalDatabase.threads.getOrCreateThreadIdFor(contact)
    val incomingShort = insert(thread, byteArrayOf(21, 22, 23, 24), voiceNote = true)
    val incomingLong = insert(thread, byteArrayOf(25, 26, 27, 28), voiceNote = true)
    val incomingPending = insert(thread, byteArrayOf(29, 30, 31, 32), voiceNote = true)
    val controllers = CopyOnWriteArrayList<FakeController>()
    val outputs = ConcurrentHashMap<VoiceNoteSource, InlineTranslationRowView>()
    val boundTranscripts = ConcurrentHashMap<VoiceNoteSource, String>()
    try {
      SignalStore.settings.isScreenSecurityEnabled = false
      ScreenLockController.enableAutoLock(false)
      ScreenLockController.lockScreenAtStart = false
      SignalDatabase.recipients.setProfileName(recipient, ProfileName.fromParts("Elena", ""))
      InlineVoiceRows.testConfiguredOverride = true
      InlineVoiceRows.testControllerFactory = { FakeController(initialBoundState = SpeechDogState.Ready).also { controllers.add(it) } }
      InlineVoiceRows.testTranslationBridgeFactory = {
        object : VoiceTranscriptTranslationBridge {
          override fun bindTranscript(
            root: View,
            output: InlineTranslationRowView,
            source: VoiceNoteSource,
            sender: RecipientId?,
            isOutgoing: Boolean,
            transcript: String?
          ) {
            if (isOutgoing || transcript == null) {
              output.render(InlineTranslationUiState.Hidden)
              return
            }
            outputs[source] = output
            boundTranscripts[source] = transcript
          }
          override fun unbindTranscript(root: View) = Unit
          override fun invalidateSource(source: VoiceNoteSource) {
            outputs.remove(source)?.render(InlineTranslationUiState.Hidden)
            boundTranscripts.remove(source)
          }
          override fun clearTranscripts() {
            outputs.values.forEach { it.render(InlineTranslationUiState.Hidden) }
            outputs.clear()
            boundTranscripts.clear()
          }
        }
      }

      val shortSource = requireNotNull(VoiceNoteSource.from(requireNotNull(SignalDatabase.messages.getMessageRecordOrNull(incomingShort)).withAttachments()))
      val longSource = requireNotNull(VoiceNoteSource.from(requireNotNull(SignalDatabase.messages.getMessageRecordOrNull(incomingLong)).withAttachments()))
      val pendingSource = requireNotNull(VoiceNoteSource.from(requireNotNull(SignalDatabase.messages.getMessageRecordOrNull(incomingPending)).withAttachments()))

      withConversation(thread) { scenario ->
        val device = UiDevice.getInstance(instrumentation)
        val transcribe = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__transcribe))
        assertTrue("Transcribe buttons missing", device.wait(Until.hasObject(transcribe), 20_000))

        val activeController = controllers.last()
        instrumentation.runOnMainSync {
          activeController.state.value = SpeechDogState.Result(
            shortSource,
            "Oye, ¿todavía nos vemos para cenar esta noche?",
            listOf(SpeechDogSegment(0L, 2_500L, "Oye, ¿todavía nos vemos para cenar esta noche?"))
          )
        }
        waitUntil("Short transcript not bridged to translation") { boundTranscripts[shortSource] != null }
        instrumentation.runOnMainSync {
          activeController.state.value = SpeechDogState.Result(
            longSource,
            "Salí un poco tarde de la oficina porque hubo un problema con el tren. Paso por la panadería a comprar pan y llego en unos veinte minutos si todavía tienes hambre.",
            listOf(
              SpeechDogSegment(0L, 3_000L, "Salí un poco tarde de la oficina porque hubo un problema con el tren."),
              SpeechDogSegment(3_500L, 8_000L, "Paso por la panadería a comprar pan y llego en unos veinte minutos si todavía tienes hambre.")
            )
          )
        }
        waitUntil("Long transcript not bridged to translation") { boundTranscripts[longSource] != null }
        instrumentation.runOnMainSync {
          activeController.state.value = SpeechDogState.Result(
            pendingSource,
            "¿Puedes traer las llaves de repuesto?",
            listOf(SpeechDogSegment(0L, 2_000L, "¿Puedes traer las llaves de repuesto?"))
          )
        }
        waitUntil("Third transcript not bridged to translation") { boundTranscripts[pendingSource] != null }

        var shortCollapsed = false
        lateinit var renderShort: () -> Unit
        renderShort = {
          outputs[shortSource]?.render(
            state = InlineTranslationUiState.Translated(
              text = "Hey, are we still meeting for dinner tonight?",
              collapsed = shortCollapsed,
              source = "es"
            ),
            onHideOrCancel = {
              shortCollapsed = !shortCollapsed
              renderShort()
            }
          )
        }
        instrumentation.runOnMainSync {
          renderShort()
          outputs[longSource]?.render(
            state = InlineTranslationUiState.Translated(
              text = "I left the office a bit late because there was an issue with the train. I'll stop by the bakery to grab bread and get there in about twenty minutes if you're still hungry.",
              collapsed = false,
              source = "es"
            )
          )
          outputs[pendingSource]?.render(
            state = InlineTranslationUiState.Pending,
            onHideOrCancel = { outputs[pendingSource]?.render(InlineTranslationUiState.Hidden) }
          )
        }

        assertTrue("Short translation missing", device.wait(Until.hasObject(By.text("Hey, are we still meeting for dinner tonight?")), 10_000))
        assertTrue("Pending translating label missing", device.wait(Until.hasObject(By.text(harness.context.getString(R.string.InlineTranslation__header_translating))), 10_000))
        if (captureProof) captureConversationScreenshot(scenario, "08-translated-and-pending.png")

        // Expand long voice note: original + translation expand together.
        val expandChevron = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__expand))
        val collapseChevron = By.desc(harness.context.getString(R.string.CollieVoiceTranscription__collapse))
        val longTranslated = By.textContains("bakery to grab bread")
        assertTrue("Expand chevron missing", device.wait(Until.hasObject(expandChevron), 10_000))
        val collapsedHeight = requireNotNull(device.wait(Until.findObject(longTranslated), 10_000)).visibleBounds.height()
        device.findObject(expandChevron).click()
        assertTrue("Collapse chevron missing after expand", device.wait(Until.hasObject(collapseChevron), 10_000))
        val expandedHeight = requireNotNull(device.wait(Until.findObject(longTranslated), 10_000)).visibleBounds.height()
        assertTrue("Expected expanded translation height ($expandedHeight) > collapsed ($collapsedHeight)", expandedHeight > collapsedHeight)
        if (captureProof) captureConversationScreenshot(scenario, "08b-translated-expanded.png")
        device.findObject(collapseChevron).click()
        assertTrue("Expand chevron missing after collapse", device.wait(Until.hasObject(expandChevron), 10_000))
        val recollapsedHeight = requireNotNull(device.wait(Until.findObject(longTranslated), 10_000)).visibleBounds.height()
        assertTrue("Expected recollapsed translation height ($recollapsedHeight) < expanded ($expandedHeight)", recollapsedHeight < expandedHeight)

        // Long-press globe on short translated voice note -> Copy translation.
        val hideDesc = By.desc(harness.context.getString(R.string.InlineTranslation__hide))
        scenario.onActivity { activity ->
          val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
          clipboard.setPrimaryClip(ClipData.newPlainText("sentinel", "sentinel-${System.nanoTime()}"))
        }
        device.findObjects(hideDesc).first().longClick()
        val copyMenuItem = By.text(harness.context.getString(R.string.conversation_selection__menu_copy))
        assertTrue("Globe menu Copy item missing", device.wait(Until.hasObject(copyMenuItem), 10_000))
        if (captureProof) captureConversationScreenshot(scenario, "08c-globe-menu.png")
        device.findObject(copyMenuItem).click()
        assertTrue("Globe menu did not dismiss", device.wait(Until.gone(copyMenuItem), 10_000))
        var copiedText: String? = null
        scenario.onActivity { activity ->
          val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
          copiedText = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        }
        assertEquals("Hey, are we still meeting for dinner tonight?", copiedText)

        // Tap globe collapses to Show translation; show error state on third bubble.
        device.findObjects(hideDesc).first().click()
        assertTrue("Show translation strip missing", device.wait(Until.hasObject(By.text(harness.context.getString(R.string.InlineTranslation__show))), 10_000))
        instrumentation.runOnMainSync {
          outputs[pendingSource]?.render(
            state = InlineTranslationUiState.Unavailable,
            onRetry = { outputs[pendingSource]?.render(InlineTranslationUiState.Pending) },
            onDismiss = { outputs[pendingSource]?.render(InlineTranslationUiState.Hidden) }
          )
        }
        assertTrue("Translation unavailable error missing", device.wait(Until.hasObject(By.text(harness.context.getString(R.string.InlineTranslation__error_unavailable))), 10_000))
        if (captureProof) captureConversationScreenshot(scenario, "08d-collapsed-and-error.png")
      }
    } finally {
      InlineVoiceRows.testTranslationBridgeFactory = null
      InlineVoiceRows.testControllerFactory = null
      InlineVoiceRows.testConfiguredOverride = null
      SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
      ScreenLockController.enableAutoLock(previousAutoLock)
      ScreenLockController.lockScreenAtStart = previousLockAtStart
      SignalDatabase.messages.deleteMessage(incomingShort)
      SignalDatabase.messages.deleteMessage(incomingLong)
      SignalDatabase.messages.deleteMessage(incomingPending)
    }
  }

  private fun captureConversationScreenshot(scenario: ActivityScenario<MainActivity>, filename: String) {
    instrumentation.waitForIdleSync()
    val frameCommitted = CountDownLatch(1)
    scenario.onActivity { activity ->
      activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
      val decor = activity.window.decorView
      assertTrue("Screenshot capture requires an attached hardware-rendered window", decor.isAttachedToWindow && decor.isHardwareAccelerated)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        decor.viewTreeObserver.registerFrameCommitCallback { frameCommitted.countDown() }
      } else {
        decor.post { frameCommitted.countDown() }
      }
      decor.invalidate()
    }
    assertTrue("Frame did not commit before screenshot capture", frameCommitted.await(5, TimeUnit.SECONDS))
    SystemClock.sleep(250)
    val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) {
      "uiAutomation.takeScreenshot() returned null for $filename"
    }
    try {
      var nonBlack = 0
      for (y in 0 until screenshot.height step 8) {
        for (x in 0 until screenshot.width step 8) {
          if (screenshot.getPixel(x, y) != Color.BLACK) nonBlack++
        }
      }
      assertTrue("Screenshot $filename must contain visible app content", nonBlack > 100)
      val outputDir = File(requireNotNull(harness.context.getExternalFilesDir(null)), "speechdog-screenshots")
      assertTrue(outputDir.isDirectory || outputDir.mkdirs())
      File(outputDir, filename).outputStream().use { out ->
        assertTrue("Failed to compress $filename", screenshot.compress(Bitmap.CompressFormat.PNG, 100, out))
      }
    } finally {
      screenshot.recycle()
    }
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
            addView(View(activity).apply { id = R.id.audio_view }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
          }
          activity.findViewById<ViewGroup>(android.R.id.content).addView(root)
          rows = InlineVoiceRows(activity, thread, { _, _, _ -> }, configured = true) {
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
          val rows = InlineVoiceRows(activity, thread, { _, id, position -> sought.set(id to position) },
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
        assertTrue(device.wait(Until.gone(open), 10_000))
        instrumentation.waitForIdleSync()
        assertNull("Dismissal started transcription", controllers.last().requested)
        requireNotNull(device.wait(Until.findObject(transcribe), 10_000)).click()
        assertTrue(device.wait(Until.hasObject(open), 10_000))
        device.findObject(open).click()
        waitUntil("Confirmation did not start transcription") { controllers.last().requested == source }
        instrumentation.runOnMainSync { controllers.last().state.value = SpeechDogState.Result(source, "Second transcript", listOf(SpeechDogSegment(12_000, 13_000, "Second transcript"))) }
        assertTrue(device.wait(Until.hasObject(By.text("Second transcript")), 10_000))
        clickTranscriptText(device, "Second transcript")
        assertTrue("Seek confirmation missing", device.wait(Until.hasObject(open), 10_000))
        device.findObject(cancel).click()
        instrumentation.waitForIdleSync()
        assertNull("Dismissal sought audio", sought.get())
        clickTranscriptText(device, "Second transcript")
        assertTrue(device.wait(Until.hasObject(open), 10_000))
        device.findObject(open).click()
        waitUntil("Confirmation did not seek audio") { sought.get() != null }
        assertEquals(message to 12_000L, sought.get())
        sought.set(null)
        clickTranscriptText(device, "Second transcript")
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
            addView(View(activity).apply { id = R.id.audio_view }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
          }
          activity.findViewById<ViewGroup>(android.R.id.content).addView(root)
          rows = InlineVoiceRows(activity, thread, { _, id, position -> sought.set(id to position) }, configured = true) {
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
        clickTranscriptText(device, "Second transcript")
        waitUntil("Transcript tap did not reach the conversation seek callback") { sought.get() != null }
        assertEquals(second to 12_000L, sought.get())

        instrumentation.runOnMainSync {
          KeyCachingService.clearMasterSecret()
          locked = true
          VoiceTranscriptionUiSessions.onLock()
          current.state.value = SpeechDogState.Result(secondSource, "Late locked result", emptyList())
        }
        assertTrue("Vault did not enter locked state", KeyCachingService.isLocked())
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

        instrumentation.runOnMainSync { VoiceTranscriptionUiSessions.clearAll() }
        assertTrue("Lock cleanup left transcript visible", device.wait(Until.gone(transcript), 10_000))
      }
    } finally {
      SignalDatabase.messages.deleteMessage(message)
    }
  }

  /** Uses the real broker, keyboard and translation provider installed by tooling/offline-voice. */
  @Test fun offlineVoiceNoteAndDictatedReply() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("offlineVoiceFixture") == "true")
    val context = harness.context
    val device = UiDevice.getInstance(instrumentation)
    val identity = SpeechDogIdentity(context, SpeechDogPolicy.configured())
    check(requireNotNull(context.getSystemService(ConnectivityManager::class.java)).activeNetwork == null)
    val service = requireNotNull(identity.service())
    val app = context.packageManager.getApplicationInfo(service.component.packageName, 0)
    check(app.flags and ApplicationInfo.FLAG_TEST_ONLY != 0 && !service.unofficialAllowed)
    val translator = CollieglotIdentity(context)
    assertNotNull(translator.service())
    val recipient = harness.others.single()
    SignalDatabase.recipients.setProfileSharing(recipient, true)
    val preferences = InlineTranslationPreferences(context, recipient)
    val thread = SignalDatabase.threads.getOrCreateThreadIdFor(Recipient.resolved(recipient))
    val audio = File(requireNotNull(context.getExternalFilesDir(null)), "incoming.aac").readBytes()
    val message = insert(thread, audio, voiceNote = true)
    audio.fill(0)
    val count = SignalDatabase.messages.getMessageCountForThread(thread)
    val transcribe = By.desc(context.getString(R.string.CollieVoiceTranscription__transcribe))
    val original = By.textContains("plaza de San Pedro")
    val translated = By.textContains("Peter’s Square")
    val capture = InstrumentationRegistry.getArguments().getString("speechDogScreenshots") == "true"
    val security = SignalStore.settings.isScreenSecurityEnabled
    val keyboard = "${SpeechDogIdentity.PACKAGE}/dev.notune.transcribe.RustInputMethodService"
    fun shell(command: String): String {
      val output = instrumentation.uiAutomation.executeShellCommand(command)
      return ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { it.readText().trim() }
    }
    val previousKeyboard = shell("settings get secure default_input_method")
    check(previousKeyboard in shell("ime list -s").lines())
    val enabled = keyboard in shell("ime list -s").lines()
    try {
      if (capture) instrumentation.runOnMainSync { SignalStore.settings.isScreenSecurityEnabled = false }
      val request = requireNotNull(translator.onboardingIntent())
      ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        @Suppress("DEPRECATION")
        scenario.onActivity { it.startActivityForResult(request, 101) }
        val allow = By.pkg(CollieglotIdentity.PACKAGE).text(Pattern.compile("Allow access", Pattern.CASE_INSENSITIVE))
        device.wait(Until.findObject(allow), 10_000)?.click()
        assertTrue(device.wait(Until.hasObject(By.pkg(context.packageName)), 15_000))
      }
      instrumentation.runOnMainSync { preferences.save(TranslationDirection("es", "en"), setOf("auto", "preview")) }
      withConversation(thread) { scenario ->
        checkNotNull(device.wait(Until.findObject(transcribe), 30_000)) { "SpeechDog not ready" }.click()
        assertTrue("No Spanish transcript", device.wait(Until.hasObject(original), 120_000))
        assertTrue("No English translation", device.wait(Until.hasObject(translated), 60_000))
        if (capture) captureConversationScreenshot(scenario, "received.png")
        whileVaultLocked {
          assertTrue("Transcript survived lock", device.wait(Until.gone(original), 10_000))
          assertTrue("Translation survived lock", device.wait(Until.gone(translated), 10_000))
        }
      }
      shell("ime enable $keyboard")
      shell("ime set $keyboard")
      assertEquals(keyboard, shell("settings get secure default_input_method"))
      lateinit var dictated: String
      lateinit var reviewed: String
      withConversation(thread) { scenario ->
        assertTrue("SpeechDog unavailable after reopening", device.wait(Until.hasObject(transcribe), 30_000))
        assertTrue("Stale voice result after reopening", !device.hasObject(original) && !device.hasObject(translated))
        fun editor(action: (android.widget.EditText) -> Unit) {
          scenario.onActivity { action(it.findViewById(R.id.embedded_text_editor)) }
        }
        checkNotNull(device.wait(Until.findObject(By.res(context.packageName, "embedded_text_editor")), 15_000)).click()
        val record = By.pkg(SpeechDogIdentity.PACKAGE).desc("Record")
        checkNotNull(device.wait(Until.findObject(record), 15_000)) { "SpeechDog keyboard unavailable" }.click()
        val replace = By.desc(context.getString(R.string.InlineTranslation__replace))
        checkNotNull(device.wait(Until.findObject(replace), 120_000)) { "No translated dictation preview" }
        val preview = checkNotNull(device.findObject(By.textContains("país"))).text
        reviewed = preview
        editor {
          dictated = it.text.toString()
          assertTrue("Keyboard failed to dictate the English reply", it.text.contains("country", ignoreCase = true))
          assertTrue(!it.text.contains("país"))
        }
        if (capture) captureConversationScreenshot(scenario, "review.png")
        checkNotNull(device.findObject(replace)).click()
        val undo = By.text(context.getString(R.string.InlineTranslation__undo))
        assertTrue(device.wait(Until.hasObject(undo), 10_000))
        editor { assertEquals(preview, it.text.toString()) }
        whileVaultLocked {
          scenario.onActivity { activity ->
            assertTrue("Undo retained the original dictation after lock", !activity.findViewById<View>(R.id.reply_translation_preview).isShown)
          }
        }
        editor {
          assertEquals(preview, it.text.toString())
          it.onTextContextMenuItem(android.R.id.undo)
          assertEquals("Native Undo changed the reviewed draft after lock", preview, it.text.toString())
          it.append(" ¡Gracias!")
          assertEquals("$preview ¡Gracias!", it.text.toString())
        }
        if (capture) captureConversationScreenshot(scenario, "edited.png")
        assertLatePreviewDiscarded(scenario)
        editor { it.text.clear() }
      }
      assertRapidLockKeepsReviewedDraft(thread, dictated, reviewed)
      assertEquals("Review or editing sent a message", count, SignalDatabase.messages.getMessageCountForThread(thread))
    } finally {
      shell("ime set $previousKeyboard")
      if (!enabled) shell("ime disable $keyboard")
      instrumentation.runOnMainSync {
        preferences.write(null)
        SignalStore.settings.isScreenSecurityEnabled = security
      }
      SignalDatabase.messages.deleteMessage(message)
    }
  }

  /** Destroy the conversation immediately after replacing a draft already saved by the editor. */
  private fun assertRapidLockKeepsReviewedDraft(thread: Long, dictated: String, reviewed: String) {
    val device = UiDevice.getInstance(instrumentation)
    val context = harness.context
    val secret = KeyCachingService.getMasterSecret()
    fun saved() = SignalDatabase.drafts.getDrafts(thread).getDraftOfType(DraftTable.Draft.TEXT)?.value
    try {
      withConversation(thread) { scenario ->
        val editor = By.res(context.packageName, "embedded_text_editor")
        requireNotNull(device.wait(Until.findObject(editor), 15_000)).click()
        scenario.onActivity { activity ->
          val input = activity.findViewById<android.widget.EditText>(R.id.embedded_text_editor)
          input.setText(dictated)
          input.doAfterTextChanged { text ->
            if (text.toString() == reviewed) {
              Handler(Looper.getMainLooper()).postAtFrontOfQueue {
                KeyCachingService.clearMasterSecret()
                VoiceTranscriptionUiSessions.onLock()
                activity.finish()
              }
            }
          }
        }
        waitUntil("Original draft was never saved") { saved() == dictated }
        val replace = By.desc(context.getString(R.string.InlineTranslation__replace))
        requireNotNull(device.wait(Until.findObject(replace), 30_000)).click()
        waitUntil("Conversation did not finish on lock") { scenario.state == Lifecycle.State.DESTROYED }
        assertTrue(KeyCachingService.isLocked())
      }
    } finally {
      KeyCachingService.setMasterSecret(secret)
      instrumentation.runOnMainSync { TranscriptionSessions.onUnlock() }
    }
    withConversation(thread) { scenario ->
      waitUntil("No draft restored on reopening") {
        var restored = false
        scenario.onActivity { activity ->
          val input = activity.findViewById<android.widget.EditText>(R.id.embedded_text_editor)
          restored = input.text.isNotEmpty()
          if (restored) assertTrue("Original dictation restored after rapid lock", input.text.toString() == reviewed)
        }
        restored
      }
      assertTrue("Reviewed draft was not saved", saved() == reviewed)
    }
  }

  /** Hold the acknowledgement until the real provider replies and the vault locks and unlocks. */
  @OptIn(ExperimentalCoroutinesApi::class)
  private fun assertLatePreviewDiscarded(scenario: ActivityScenario<MainActivity>) {
    fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }
    val answered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val returned = CountDownLatch(1)
    val finished = CountDownLatch(1)
    lateinit var reply: Any
    lateinit var session: InlineTranslationSession
    scenario.onActivity { activity ->
      val recycler = activity.findViewById<RecyclerView>(R.id.conversation_item_recycler)
      val fragment = recycler.findFragment<ConversationFragment>()
      reply = requireNotNull(fragment.field("replyTranslation").get(fragment))
      val adapter = (recycler.adapter as ConcatAdapter).adapters.filterIsInstance<ConversationAdapterV2>().single()
      val rows = requireNotNull(adapter.inlineTranslationRows)
      session = rows.field("session").get(rows) as InlineTranslationSession
      val provider = session.field("provider")
      val real = provider.get(session) as TranslationProviderConnection
      provider.set(session, object : TranslationProviderConnection by real {
        override fun submitTranslation(request: TranslationRequest): SubmitAck {
          val pending = requireNotNull(session.field("pending").get(session))
          val result = pending.field("result").get(pending) as CompletableDeferred<*>
          val ack = requireNotNull(real.submitTranslation(request))
          if (ack.statusCode == TranslationContract.STATUS_ACCEPTED) {
            result.invokeOnCompletion { error ->
              if (error == null && (result.getCompleted() as? String)?.contains("Buenos días") == true) answered.countDown()
            }
            release.await(2, TimeUnit.SECONDS)
            returned.countDown()
          }
          return ack
        }
      })
      activity.findViewById<android.widget.EditText>(R.id.embedded_text_editor).setText("Good morning.")
    }
    try {
      assertTrue("No preview reply in flight", answered.await(15, TimeUnit.SECONDS))
      whileVaultLocked(beforeLock = {
        assertNotNull("RPC timed out before lock", session.field("pending").get(session))
        val job = reply.field("job").get(reply) as Job
        assertTrue("Preview finished before lock", job.isActive)
        job.invokeOnCompletion { finished.countDown() }
      }) { assertEquals("Reply was already released", 1L, returned.count) }
    } finally {
      release.countDown()
    }
    assertTrue(returned.await(5, TimeUnit.SECONDS))
    assertTrue("Preview job did not finish", finished.await(5, TimeUnit.SECONDS))
    instrumentation.runOnMainSync { assertNull(session.field("pending").get(session)) }
    instrumentation.waitForIdleSync()
    scenario.onActivity { activity ->
      assertTrue("Stale preview restored after unlock", !activity.findViewById<View>(R.id.reply_translation_preview).isShown)
      assertEquals("Good morning.", activity.findViewById<android.widget.EditText>(R.id.embedded_text_editor).text.toString())
    }
  }

  private fun whileVaultLocked(beforeLock: () -> Unit = {}, check: () -> Unit) {
    val secret = KeyCachingService.getMasterSecret()
    try {
      instrumentation.runOnMainSync {
        beforeLock()
        KeyCachingService.clearMasterSecret()
        VoiceTranscriptionUiSessions.onLock()
      }
      assertTrue(KeyCachingService.isLocked())
      check()
    } finally {
      KeyCachingService.setMasterSecret(secret)
      instrumentation.runOnMainSync { TranscriptionSessions.onUnlock() }
    }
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
          val parent = audioView.parent as ViewGroup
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

  private fun insertOutgoing(thread: Long, recipient: Recipient, bytes: ByteArray): Long {
    val uri = AppDependencies.blobs.forData(bytes).withMimeType("audio/aac").createForSingleSessionInMemory()
    val attachment = UriAttachmentBuilder.build(1, uri, "audio/aac", AttachmentTable.TRANSFER_PROGRESS_DONE, bytes.size.toLong(), voiceNote = true)
    val now = lastTimestamp.updateAndGet { previous -> maxOf(System.currentTimeMillis(), previous + 1) }
    val outgoing = OutgoingMessage(
      threadRecipient = recipient,
      sentTimeMillis = now,
      isSecure = true,
      attachments = listOf(attachment)
    )
    val messageId = SignalDatabase.messages.insertMessageOutbox(outgoing, thread).messageId
    SignalDatabase.messages.markAsSent(messageId, true)
    return messageId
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

  private fun clickTranscriptText(device: UiDevice, text: String) {
    val node = requireNotNull(device.wait(Until.findObject(By.text(text)), 10_000)) { "Transcript text '$text' not found" }
    val bounds = node.visibleBounds
    device.click((bounds.left + 24).coerceAtMost(bounds.centerX()), bounds.centerY())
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
