/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.content.ComponentName
import androidx.test.core.app.ApplicationProvider
import io.mockk.*
import java.io.ByteArrayInputStream
import java.util.ArrayDeque
import java.util.concurrent.Executor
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
}
