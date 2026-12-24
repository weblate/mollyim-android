/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import im.collie.speechdog.ipc.v1.ITranscriptionCallback
import im.collie.speechdog.ipc.v1.ITranscriptionService
import io.mockk.*
import java.io.ByteArrayInputStream
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.service.KeyCachingService

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class SpeechDogControllerTest {
  private class ManualExecutor : Executor {
    val tasks = ArrayDeque<Runnable>()
    override fun execute(command: Runnable) { tasks.addLast(command) }
    fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
  }

  private val work = ManualExecutor()
  private val callbacks = ManualExecutor()
  private val terminal = ManualExecutor()
  private val binding = mockk<SpeechDogBinding>(relaxed = true)
  private val identity = mockk<SpeechDogIdentity>(relaxed = true)
  private lateinit var controller: SpeechDogController
  private lateinit var clear: () -> Unit

  private fun readyInfo(modelReady: Boolean = true) = SpeechDogServiceInfo(
    apiVersion = SpeechDogContract.API_VERSION_V1,
    modelReady = modelReady,
    modelName = if (modelReady) "whisper-tiny" else ""
  )

  private fun createController(): SpeechDogController {
    val app = ApplicationProvider.getApplicationContext<Application>()
    return SpeechDogController(app, work, callbacks, identity, { binding }, terminal)
  }

  @Before fun setup() {
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    mockkObject(TranscriptionSessions)
    every { TranscriptionSessions.publish(binding, any()) } answers { secondArg<() -> Unit>().invoke(); true }
    every { TranscriptionSessions.registerClear(binding, any(), any()) } answers { clear = thirdArg(); true }
    every { TranscriptionSessions.removeClear(any()) } just Runs
    every { TranscriptionSessions.consume<Boolean>(binding, any()) } answers { secondArg<() -> Boolean?>().invoke() }
    every { binding.isUsable() } returns true
    every { binding.queryServiceInfo() } returns readyInfo(true)
    controller = createController()
    controller.listener.onReady(readyInfo(true))
    work.drain()
    assertEquals(SpeechDogState.Ready, controller.state.value)
  }

  @After fun tearDown() {
    unmockkObject(TranscriptionSessions)
    unmockkStatic(KeyCachingService::class)
  }

  private fun source(): VoiceNoteSource = mockk(relaxed = true) {
    every { mimeType } returns "audio/aac"
    every { open() } answers { ByteArrayInputStream(byteArrayOf(1)) }
    every { isCurrent() } returns true
  }

  @Test fun `bind reports NotInstalled UpdateRequired and WrongKey statuses`() {
    every { identity.status() } returns SpeechDogInstallStatus.NotInstalled
    val notInstalled = createController()
    notInstalled.bind()
    assertEquals(SpeechDogState.Connecting, notInstalled.state.value)
    work.drain()
    assertEquals(SpeechDogState.NotInstalled, notInstalled.state.value)

    every { identity.status() } returns SpeechDogInstallStatus.UpdateRequired(1L, 3L)
    val updateRequired = createController()
    updateRequired.bind()
    work.drain()
    assertEquals(SpeechDogState.UpdateRequired(1L, 3L), updateRequired.state.value)

    val cert = "b".repeat(64)
    every { identity.status() } returns SpeechDogInstallStatus.WrongKey(SpeechDogIdentity.PACKAGE, cert, 999L, revoked = false)
    val wrongKey = createController()
    wrongKey.bind()
    work.drain()
    assertEquals(SpeechDogState.WrongKey(SpeechDogIdentity.PACKAGE, cert, 999L, revoked = false), wrongKey.state.value)
    every { identity.allowUnofficial(SpeechDogInstallStatus.WrongKey(SpeechDogIdentity.PACKAGE, cert, 999L, revoked = false)) } returns true
    assertTrue(wrongKey.allowUnofficial(wrongKey.state.value as SpeechDogState.WrongKey))
    verify(exactly = 0) { binding.bind() }
  }

  @Test fun `bind proceeds when identity is Verified`() {
    val verified = SpeechDogInstallStatus.Verified(ComponentName(SpeechDogIdentity.PACKAGE, "svc"), 42)
    every { identity.status() } returns verified
    every { binding.bind() } returns true
    val verifiedController = createController()
    verifiedController.bind()
    work.drain()
    verify(exactly = 1) { binding.bind() }
  }

  @Test fun `model_ready false exposes NeedsModel and retry refreshes to Ready`() {
    controller.listener.onReady(readyInfo(modelReady = false))
    assertEquals(SpeechDogState.NeedsModel, controller.state.value)

    every { binding.queryServiceInfo() } returns readyInfo(modelReady = true)
    controller.retry()
    assertEquals(SpeechDogState.Connecting, controller.state.value)
    work.drain()
    assertEquals(SpeechDogState.Ready, controller.state.value)
  }

  @Test fun `ERROR_NO_MODEL and ERROR_BUSY transition to NeedsModel and Busy`() {
    val note = source()
    every { binding.transcribe(any(), any(), true) } returns 9L
    controller.transcribe(note)
    work.drain()
    controller.listener.onError(9, SpeechDogContract.ERROR_NO_MODEL)
    terminal.drain()
    assertEquals(SpeechDogState.NeedsModel, controller.state.value)

    controller.listener.onReady(readyInfo(modelReady = true))
    every { binding.transcribe(any(), any(), true) } returns 10L
    controller.transcribe(note)
    work.drain()
    controller.listener.onError(10, SpeechDogContract.ERROR_BUSY)
    terminal.drain()
    assertEquals(SpeechDogState.Busy, controller.state.value)

    every { binding.queryServiceInfo() } returns readyInfo(modelReady = true)
    controller.retry()
    work.drain()
    assertEquals(SpeechDogState.Ready, controller.state.value)
  }

  @Test fun `completion before submission returns still publishes the result`() {
    val note = source()
    every { binding.transcribe(any(), any(), true) } answers { controller.listener.onResultAvailable(9); 9L }
    every { binding.takeResult(9) } returns "words"
    controller.transcribe(note)
    work.drain()
    terminal.drain()
    val result = controller.state.value as SpeechDogState.Result
    assertSame(note, result.source)
    assertEquals("words", result.text)
  }

  @Test fun `lock clears queued segments and results before they can publish`() {
    val note = source()
    var acknowledged = false
    every { binding.transcribe(any(), any(), true) } returns 9L
    controller.transcribe(note)
    work.drain()
    controller.listener.onSegment(9, 0, 100, "private") { acknowledged = true }
    controller.listener.onResultAvailable(9)
    clear()
    controller.listener.onSegment(9, 100, 200, "late") { }
    controller.listener.onResultAvailable(9)
    callbacks.drain()
    terminal.drain()
    assertEquals(SpeechDogState.Unavailable, controller.state.value)
    assertFalse(acknowledged)
    verify(exactly = 0) { binding.takeResult(any()) }
  }

  @Test fun `segments are delivered before the terminal result`() {
    val note = source()
    var acknowledgements = 0
    every { binding.transcribe(any(), any(), true) } returns 9L
    every { binding.takeResult(9) } returns "words"
    controller.transcribe(note)
    work.drain()
    controller.listener.onSegment(9, 0, 100, "words") { acknowledgements++ }
    callbacks.drain()
    assertEquals(1, acknowledgements)
    controller.listener.onResultAvailable(9)
    terminal.drain()
    val result = controller.state.value as SpeechDogState.Result
    assertEquals(listOf(SpeechDogSegment(0, 100, "words")), result.segments)
  }

  @Test fun `cancel before queued submission never opens audio`() {
    val note = source()
    controller.transcribe(note)
    controller.cancel()
    work.drain()
    assertEquals(SpeechDogState.Unavailable, controller.state.value)
    verify(exactly = 0) { note.open() }
    verify(exactly = 0) { binding.transcribe(any(), any(), any()) }
    verify { binding.releaseLocal() }
  }

  @Test fun `terminal result does not wait for a slow preview consumer`() {
    val note = source()
    var acknowledged = false
    every { binding.transcribe(any(), any(), true) } returns 9L
    every { binding.takeResult(9) } returns "complete"
    controller.transcribe(note)
    work.drain()
    controller.listener.onSegment(9, 0, 100, "partial") { acknowledged = true }
    controller.listener.onResultAvailable(9)
    terminal.drain()
    assertEquals("complete", (controller.state.value as SpeechDogState.Result).text)
    callbacks.drain()
    assertFalse(acknowledged)
  }

  @Test fun `bind exception transitions out of Connecting to Unavailable`() {
    every { identity.status() } throws RuntimeException("package manager failure")
    val failing = createController()
    failing.bind()
    assertEquals(SpeechDogState.Connecting, failing.state.value)
    work.drain()
    assertEquals(SpeechDogState.Unavailable, failing.state.value)
  }

  @Test fun `retry after ERROR_BUSY rebinds a fresh real SpeechDogBinding and transcribes cleanly`() =
    verifyRealBindingRecoveryAfterError(SpeechDogContract.ERROR_BUSY, SpeechDogState.Busy)

  @Test fun `retry after ERROR_NO_MODEL rebinds a fresh real SpeechDogBinding and transcribes cleanly`() =
    verifyRealBindingRecoveryAfterError(SpeechDogContract.ERROR_NO_MODEL, SpeechDogState.NeedsModel)

  private fun verifyRealBindingRecoveryAfterError(errorCode: Int, expectedState: SpeechDogState) {
    unmockkObject(TranscriptionSessions)
    TranscriptionSessions.onUnlock()
    val component = ComponentName(SpeechDogIdentity.PACKAGE, "${SpeechDogIdentity.PACKAGE}.ipc.TranscriptionService")
    val verified = SpeechDogInstallStatus.Verified(component, Binder.getCallingUid())
    val realIdentity = mockk<SpeechDogIdentity>()
    every { realIdentity.status() } returns verified
    every { realIdentity.service() } returns verified

    val connections = mutableListOf<ServiceConnection>()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
      connections.add(secondArg())
      true
    }

    val infoBundle = Bundle().apply {
      putInt(SpeechDogContract.INFO_API_VERSION, SpeechDogContract.API_VERSION_V1)
      putBoolean(SpeechDogContract.INFO_MODEL_READY, true)
    }
    val callbackRef = AtomicReference<ITranscriptionCallback>()
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.getServiceInfo() } returns infoBundle
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers {
      callbackRef.set(arg(4))
      firstArg<Long>()
    }
    val binder = mockk<IBinder>(relaxed = true)
    every { binder.queryLocalInterface(any()) } returns remote

    val createdBindings = mutableListOf<SpeechDogBinding>()
    val realController = SpeechDogController(
      context = context,
      executor = work,
      callbackExecutor = callbacks,
      identity = realIdentity,
      bindingFactory = { listener ->
        SpeechDogBinding(context, realIdentity, work, listener).also { createdBindings.add(it) }
      },
      terminalExecutor = terminal
    )
    try {
      realController.bind()
      work.drain()
      assertEquals(1, connections.size)
      connections[0].onServiceConnected(component, binder)
      work.drain()
      assertEquals(SpeechDogState.Ready, realController.state.value)

      val note = source()
      realController.transcribe(note)
      work.drain()
      callbackRef.get().onError(1L, errorCode)
      terminal.drain()
      assertEquals(expectedState, realController.state.value)
      assertFalse("First binding must remain fail-closed after error", createdBindings[0].isUsable())

      realController.retry()
      assertEquals(SpeechDogState.Connecting, realController.state.value)
      work.drain()
      assertEquals("retry must open a replacement binding", 2, createdBindings.size)
      assertEquals(2, connections.size)
      connections[1].onServiceConnected(component, binder)
      work.drain()
      assertEquals(SpeechDogState.Ready, realController.state.value)
      assertTrue(createdBindings[1].isUsable())

      realController.transcribe(note)
      work.drain()
      callbackRef.get().onResult(1L, "recovered transcript")
      terminal.drain()
      val result = realController.state.value as SpeechDogState.Result
      assertEquals("recovered transcript", result.text)
    } finally {
      realController.close()
      mockkObject(TranscriptionSessions)
    }
  }

  @Test fun `second transcription after completed result reuses healthy binding with service assigned session ids`() {
    unmockkObject(TranscriptionSessions)
    TranscriptionSessions.onUnlock()
    val component = ComponentName(SpeechDogIdentity.PACKAGE, "${SpeechDogIdentity.PACKAGE}.ipc.TranscriptionService")
    val verified = SpeechDogInstallStatus.Verified(component, Binder.getCallingUid())
    val realIdentity = mockk<SpeechDogIdentity>()
    every { realIdentity.status() } returns verified
    every { realIdentity.service() } returns verified

    val connections = mutableListOf<ServiceConnection>()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
      connections.add(secondArg())
      true
    }

    val infoBundle = Bundle().apply {
      putInt(SpeechDogContract.INFO_API_VERSION, SpeechDogContract.API_VERSION_V1)
      putBoolean(SpeechDogContract.INFO_MODEL_READY, true)
    }
    val callbackRef = AtomicReference<ITranscriptionCallback>()
    var nextSession = 10L
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.getServiceInfo() } returns infoBundle
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers {
      callbackRef.set(arg(4))
      ++nextSession
    }
    val binder = mockk<IBinder>(relaxed = true)
    every { binder.queryLocalInterface(any()) } returns remote

    val createdBindings = mutableListOf<SpeechDogBinding>()
    val realController = SpeechDogController(
      context = context,
      executor = work,
      callbackExecutor = callbacks,
      identity = realIdentity,
      bindingFactory = { listener ->
        SpeechDogBinding(context, realIdentity, work, listener).also { createdBindings.add(it) }
      },
      terminalExecutor = terminal
    )
    try {
      realController.bind()
      work.drain()
      connections[0].onServiceConnected(component, binder)
      work.drain()
      assertEquals(SpeechDogState.Ready, realController.state.value)

      val firstNote = source()
      realController.transcribe(firstNote)
      work.drain()
      callbackRef.get().onResult(11L, "first voice note")
      terminal.drain()
      assertEquals("first voice note", (realController.state.value as SpeechDogState.Result).text)

      val secondNote = source()
      realController.transcribe(secondNote)
      work.drain()
      assertTrue(realController.state.value is SpeechDogState.Transcribing)
      callbackRef.get().onResult(12L, "second voice note")
      terminal.drain()
      assertEquals("second voice note", (realController.state.value as SpeechDogState.Result).text)
      assertEquals("Controller should reuse its healthy binding across notes", 1, createdBindings.size)
    } finally {
      realController.close()
      mockkObject(TranscriptionSessions)
    }
  }
}
