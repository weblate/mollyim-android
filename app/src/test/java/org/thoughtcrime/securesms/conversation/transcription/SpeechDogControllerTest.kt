/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.os.ParcelFileDescriptor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.mockk.*
import java.io.ByteArrayInputStream
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.modelpacks.ModelDelivery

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
  private val delivery = mockk<ModelDelivery>(relaxed = true)
  private lateinit var controller: SpeechDogController
  private lateinit var clear: () -> Unit

  @Before fun setup() {
    mockkObject(TranscriptionSessions)
    every { TranscriptionSessions.publish(binding, any()) } answers { secondArg<() -> Unit>().invoke(); true }
    every { TranscriptionSessions.registerClear(binding, any(), any()) } answers { clear = thirdArg(); true }
    every { TranscriptionSessions.removeClear(any()) } just Runs
    every { TranscriptionSessions.consume<Boolean>(binding, any()) } answers { secondArg<() -> Boolean?>().invoke() }
    every { binding.modelState(any()) } returns 1
    every { binding.isUsable() } returns true
    val app = ApplicationProvider.getApplicationContext<Application>()
    controller = SpeechDogController(app, work, callbacks, { binding }, delivery, terminal)
    controller.listener.onReady()
    work.drain()
    assertEquals(SpeechDogState.Ready, controller.state.value)
  }

  @After fun tearDown() { unmockkObject(TranscriptionSessions) }

  private fun source(): VoiceNoteSource = mockk(relaxed = true) {
    every { mimeType } returns "audio/aac"
    every { open() } answers { ByteArrayInputStream(byteArrayOf(1)) }
    every { isCurrent() } returns true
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

  @Test fun `network transfer and companion activation expose distinct phases`() {
    every { binding.modelState(any()) } returns 0
    controller.listener.onReady()
    work.drain()
    every { TranscriptionSessions.registerCancellation(binding, any(), any()) } returns true
    every { TranscriptionSessions.removeCancellation(any()) } just Runs
    every { delivery.openVerified(any(), any()) } returns mockk<ParcelFileDescriptor>(relaxed = true)
    every { binding.installModel(any(), any(), any()) } answers {
      assertEquals(SpeechDogInstallPhase.ACTIVATING, (controller.state.value as SpeechDogState.Installing).phase)
      1
    }
    controller.installNetwork()
    assertEquals(SpeechDogInstallPhase.NETWORK, (controller.state.value as SpeechDogState.Installing).phase)
    work.drain()
    assertEquals(SpeechDogState.Ready, controller.state.value)
  }

  @Test fun `offline selection is identified as import rather than a pausable network transfer`() {
    every { binding.modelState(any()) } returns 0
    controller.listener.onReady()
    work.drain()
    controller.installOffline(Uri.parse("content://fixture/asr"), Uri.parse("content://fixture/vad"))
    assertEquals(SpeechDogInstallPhase.IMPORT, (controller.state.value as SpeechDogState.Installing).phase)
    controller.cancel()
    work.drain()
  }

  @Test fun `busy provisioning can be retried after the prior call finishes`() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val pool = Executors.newSingleThreadExecutor()
    every { binding.modelState(any()) } answers { entered.countDown(); release.await(); 1 }
    val other = SpeechDogModelProvisioner(binding, delivery)
    try {
      val blocked = pool.submit<Int> { other.modelState() }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      controller.listener.onReady()
      work.drain()
      assertEquals(SpeechDogState.Busy, controller.state.value)
      release.countDown()
      assertEquals(1, blocked.get(10, TimeUnit.SECONDS).toInt())
      every { binding.modelState(any()) } returns 1
      controller.retry()
      work.drain()
      assertEquals(SpeechDogState.Ready, controller.state.value)
    } finally { release.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)) }
  }
}
