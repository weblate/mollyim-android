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
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import androidx.test.core.app.ApplicationProvider
import im.collie.speechdog.ipc.v1.ITranscriptionCallback
import im.collie.speechdog.ipc.v1.ITranscriptionService
import io.mockk.*
import java.io.ByteArrayInputStream
import java.io.FileDescriptor
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.service.KeyCachingService

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class SpeechDogBindingSubmissionTest {
  private fun serviceInfoBundle(modelReady: Boolean = true, apiVersion: Int = 1): Bundle = Bundle().apply {
    putInt(SpeechDogContract.INFO_API_VERSION, apiVersion)
    putBoolean(SpeechDogContract.INFO_MODEL_READY, modelReady)
    putString(SpeechDogContract.INFO_MODEL_NAME, "whisper-tiny")
    putStringArrayList(SpeechDogContract.INFO_LANGUAGES, arrayListOf("en"))
    putStringArrayList(SpeechDogContract.INFO_FEATURES, arrayListOf("segments", "audio/aac", "audio/mp4", "audio/pcm"))
    putInt(SpeechDogContract.INFO_MAX_AUDIO_BYTES, SpeechDogContract.DEFAULT_MAX_AUDIO_BYTES)
    putInt(SpeechDogContract.INFO_MAX_AUDIO_SECONDS, SpeechDogContract.DEFAULT_MAX_AUDIO_SECONDS)
  }

  private fun verified(uid: Int = 42) = SpeechDogInstallStatus.Verified(
    ComponentName(SpeechDogIdentity.PACKAGE, "${SpeechDogIdentity.PACKAGE}.ipc.TranscriptionService"),
    uid
  )

  private fun prepareConnectedBinding(
    binding: SpeechDogBinding,
    remote: ITranscriptionService,
    verified: SpeechDogInstallStatus.Verified = verified()
  ) {
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    field("remote").set(binding, remote)
    field("expected").set(binding, verified)
    (field("ready").get(binding) as AtomicBoolean).set(true)
  }

  @Test fun `revocation does not wait for blocked bind service and late binding is released`() {
    val entered = CountDownLatch(1)
    val reply = CountDownLatch(1)
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers { entered.countDown(); reply.await(); true }
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns verified()
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    val pool = Executors.newFixedThreadPool(2)
    try {
      val result = pool.submit<Boolean> { binding.bind() }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      pool.submit { binding.releaseLocal() }.get(10, TimeUnit.SECONDS)
      reply.countDown()
      assertFalse(result.get(10, TimeUnit.SECONDS))
      verify(exactly = 1) { context.unbindService(any()) }
      verify(exactly = 1) { context.unregisterReceiver(any()) }
    } finally { reply.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); binding.close(); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `false bind result releases attempted binding`() = failedBindReleasesDispatcher(false)

  @Test fun `bind security exception releases attempted binding`() = failedBindReleasesDispatcher(true)

  private fun failedBindReleasesDispatcher(throws: Boolean) {
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } answers {
      if (throws) throw SecurityException("rejected") else false
    }
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns verified()
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    try {
      assertFalse(binding.bind())
      binding.releaseLocal()
      verify(exactly = 1) { context.unbindService(any()) }
      verify(exactly = 1) { context.unregisterReceiver(any()) }
    } finally { binding.close(); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `onServiceConnected re-verifies identity and delivers service info without handshake`() {
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    val connection = slot<ServiceConnection>()
    val bindIntent = slot<Intent>()
    every { context.bindService(capture(bindIntent), capture(connection), any<Int>()) } returns true
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.getServiceInfo() } returns serviceInfoBundle(modelReady = false)
    val binder = mockk<IBinder>(relaxed = true)
    every { binder.queryLocalInterface(any()) } returns remote
    val readyInfo = AtomicReference<SpeechDogServiceInfo>()
    val listener = mockk<SpeechDogBinding.Listener>(relaxed = true)
    every { listener.onReady(any()) } answers { readyInfo.set(firstArg()) }
    val binding = SpeechDogBinding(context, identity, { it.run() }, listener)
    try {
      assertTrue(binding.bind())
      assertEquals(SpeechDogIdentity.ACTION_TRANSCRIBE, bindIntent.captured.action)
      assertEquals(v.component, bindIntent.captured.component)
      connection.captured.onServiceConnected(v.component, binder)
      val info = readyInfo.get()
      assertNotNull(info)
      assertEquals(1, info.apiVersion)
      assertFalse(info.modelReady)
      verify(atLeast = 2) { identity.service() }
      verify(exactly = 1) { remote.getServiceInfo() }
    } finally { binding.close(); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `identity change after connect closes binding before sending audio`() {
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    val connection = slot<ServiceConnection>()
    every { context.bindService(any<Intent>(), capture(connection), any<Int>()) } returns true
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returnsMany listOf(v, null)
    val remote = mockk<ITranscriptionService>(relaxed = true)
    val binder = mockk<IBinder>(relaxed = true)
    every { binder.queryLocalInterface(any()) } returns remote
    val listener = mockk<SpeechDogBinding.Listener>(relaxed = true)
    val binding = SpeechDogBinding(context, identity, { it.run() }, listener)
    try {
      assertTrue(binding.bind())
      connection.captured.onServiceConnected(v.component, binder)
      verify(exactly = 0) { remote.getServiceInfo() }
      verify(exactly = 0) { listener.onReady(any()) }
      verify(exactly = 1) { listener.onDisconnected() }
    } finally { binding.close(); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `identity change before transcribe refuses audio transfer and closes binding`() {
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returnsMany listOf(v, null)
    val remote = mockk<ITranscriptionService>(relaxed = true)
    val listener = mockk<SpeechDogBinding.Listener>(relaxed = true)
    val binding = SpeechDogBinding(context, identity, { it.run() }, listener)
    try {
      assertTrue(binding.bind())
      prepareConnectedBinding(binding, remote, v)
      assertEquals(0L, binding.transcribe(ByteArrayInputStream(byteArrayOf(1, 2, 3))))
      verify(exactly = 0) { remote.transcribe(any(), any(), any(), any(), any()) }
      verify(exactly = 1) { listener.onDisconnected() }
    } finally { binding.close(); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `binding rejects saturated teardown capacity and recovers`() {
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns verified()
    val reservations = (1..SpeechDogTeardownSlots.CAPACITY).map { requireNotNull(SpeechDogTeardownSlots.reserve()) }
    val rejected = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    val accepted = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    try {
      assertFalse(rejected.bind())
      verify(exactly = 0) { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) }
      reservations.first().release()
      assertTrue(accepted.bind())
    } finally { accepted.close(); rejected.close(); reservations.forEach { it.release() }; unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `reserved teardown waits for late submission before cancelling`() {
    val entered = CountDownLatch(1)
    val reply = CountDownLatch(1)
    val cancelled = CountDownLatch(1)
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { entered.countDown(); reply.await(); firstArg<Long>() }
    every { remote.cancel(any(), any()) } answers { cancelled.countDown(); Unit }
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    val pool = Executors.newSingleThreadExecutor()
    try {
      assertTrue(binding.bind())
      prepareConnectedBinding(binding, remote, v)
      val submission = pool.submit<Long> { binding.transcribe(ByteArrayInputStream(byteArrayOf())) }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      binding.releaseLocal()
      assertFalse(cancelled.await(100, TimeUnit.MILLISECONDS))
      reply.countDown()
      assertTrue(submission.get(10, TimeUnit.SECONDS) > 0)
      assertTrue(cancelled.await(10, TimeUnit.SECONDS))
      assertTrue(binding.awaitRemoteCancelReturn(submission.get(10, TimeUnit.SECONDS), 10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(any(), any()) }
    } finally { reply.countDown(); binding.close(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `failed remote cancellation is not reported as a normal return`() {
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { firstArg<Long>() }
    every { remote.cancel(any(), any()) } throws IllegalStateException("unconfirmed")
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    try {
      assertTrue(binding.bind())
      prepareConnectedBinding(binding, remote, v)
      val id = binding.transcribe(ByteArrayInputStream(byteArrayOf()))
      assertTrue(id > 0)
      binding.releaseLocal()
      assertFalse(binding.awaitRemoteCancelReturn(id, 10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(any(), any()) }
    } finally { binding.close(); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `terminal callback after revocation cannot steal request from teardown`() {
    val beforeCleanup = CountDownLatch(1)
    val allowCleanup = CountDownLatch(1)
    val callback = AtomicReference<ITranscriptionCallback>()
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val v = verified(Binder.getCallingUid())
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { callback.set(arg(4)); firstArg<Long>() }
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true),
      beforeTeardown = { beforeCleanup.countDown(); allowCleanup.await() })
    try {
      assertTrue(binding.bind())
      prepareConnectedBinding(binding, remote, v)
      val id = binding.transcribe(ByteArrayInputStream(byteArrayOf()))
      assertTrue(id > 0)
      binding.releaseLocal()
      assertTrue(beforeCleanup.await(10, TimeUnit.SECONDS))
      callback.get().onError(id, 1)
      allowCleanup.countDown()
      assertTrue(binding.awaitRemoteCancelReturn(id, 10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(id, any()) }
    } finally { allowCleanup.countDown(); binding.close(); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `earlier confirmed cancellation cannot confirm a later failed request`() {
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val calls = AtomicInteger()
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { firstArg<Long>() }
    every { remote.cancel(any(), any()) } answers { if (calls.incrementAndGet() == 2) throw IllegalStateException("unconfirmed") }
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    try {
      assertTrue(binding.bind())
      prepareConnectedBinding(binding, remote, v)
      val first = binding.transcribe(ByteArrayInputStream(byteArrayOf()))
      assertTrue(first > 0 && binding.cancel())
      val second = binding.transcribe(ByteArrayInputStream(byteArrayOf()))
      assertTrue(second > 0 && second != first)
      binding.releaseLocal()
      assertFalse(binding.awaitRemoteCancelReturn(second, 10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(first, any()) }
      verify(exactly = 1) { remote.cancel(second, any()) }
    } finally { binding.close(); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `ambiguous submission uses reserved teardown when shared cleanup is saturated`() {
    val occupied = CountDownLatch(SpeechDogCleanupDispatcher.WORKERS)
    val release = CountDownLatch(1)
    val drained = CountDownLatch(SpeechDogCleanupDispatcher.WORKERS + SpeechDogCleanupDispatcher.QUEUE_CAPACITY)
    val cancelled = CountDownLatch(1)
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } throws RemoteException("lost reply")
    every { remote.cancel(any(), any()) } answers { cancelled.countDown(); Unit }
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    try {
      repeat(SpeechDogCleanupDispatcher.WORKERS) { assertTrue(SpeechDogCleanupDispatcher.submit(Runnable { occupied.countDown(); try { release.await() } finally { drained.countDown() } })) }
      assertTrue(occupied.await(10, TimeUnit.SECONDS))
      repeat(SpeechDogCleanupDispatcher.QUEUE_CAPACITY) { assertTrue(SpeechDogCleanupDispatcher.submit(Runnable { drained.countDown() })) }
      assertTrue(binding.bind())
      prepareConnectedBinding(binding, remote, v)
      assertEquals(0L, binding.transcribe(ByteArrayInputStream(byteArrayOf())))
      assertTrue(cancelled.await(10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(any(), any()) }
    } finally { binding.close(); release.countDown(); assertTrue(drained.await(10, TimeUnit.SECONDS)); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `early error and lost reply still use reserved teardown under saturation`() {
    val occupied = CountDownLatch(SpeechDogCleanupDispatcher.WORKERS)
    val release = CountDownLatch(1)
    val drained = CountDownLatch(SpeechDogCleanupDispatcher.WORKERS + SpeechDogCleanupDispatcher.QUEUE_CAPACITY)
    val cancelled = CountDownLatch(1)
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val v = verified(Binder.getCallingUid())
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers {
      arg<ITranscriptionCallback>(4).onError(firstArg<Long>(), 1)
      throw RemoteException("lost reply after callback")
    }
    every { remote.cancel(any(), any()) } answers { cancelled.countDown(); Unit }
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    try {
      repeat(SpeechDogCleanupDispatcher.WORKERS) { assertTrue(SpeechDogCleanupDispatcher.submit(Runnable { occupied.countDown(); try { release.await() } finally { drained.countDown() } })) }
      assertTrue(occupied.await(10, TimeUnit.SECONDS))
      repeat(SpeechDogCleanupDispatcher.QUEUE_CAPACITY) { assertTrue(SpeechDogCleanupDispatcher.submit(Runnable { drained.countDown() })) }
      assertTrue(binding.bind())
      prepareConnectedBinding(binding, remote, v)
      assertEquals(0L, binding.transcribe(ByteArrayInputStream(byteArrayOf())))
      assertTrue(cancelled.await(10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(any(), any()) }
    } finally { binding.close(); release.countDown(); assertTrue(drained.await(10, TimeUnit.SECONDS)); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `timed out cancellation retains reserved slot until late reply`() {
    val entered = CountDownLatch(1)
    val reply = CountDownLatch(1)
    val cancelled = CountDownLatch(1)
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { entered.countDown(); reply.await(); firstArg<Long>() }
    every { remote.cancel(any(), any()) } answers { cancelled.countDown(); Unit }
    val held = (1 until SpeechDogTeardownSlots.CAPACITY).map { requireNotNull(SpeechDogTeardownSlots.reserve()) }
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true), { false })
    val pool = Executors.newSingleThreadExecutor()
    try {
      assertTrue(binding.bind())
      prepareConnectedBinding(binding, remote, v)
      val submission = pool.submit<Long> { binding.transcribe(ByteArrayInputStream(byteArrayOf())) }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      assertFalse(binding.cancel())
      assertNull(SpeechDogTeardownSlots.reserve())
      reply.countDown()
      assertTrue(submission.get(10, TimeUnit.SECONDS) > 0)
      assertTrue(cancelled.await(10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(any(), any()) }
    } finally { reply.countDown(); binding.close(); held.forEach { it.release() }; pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `terminal callback suppresses a preview when the gate is open`() = terminalPreviewTest(ackBeforeTerminal = true)

  @Test fun `terminal callback suppresses a queued acknowledgement`() = terminalPreviewTest(ackBeforeTerminal = false)

  private fun terminalPreviewTest(ackBeforeTerminal: Boolean) {
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val v = verified(Binder.getCallingUid())
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val listener = mockk<SpeechDogBinding.Listener>(relaxed = true)
    every { listener.onSegment(any(), any(), any(), any(), any()) } answers { arg<() -> Unit>(4).invoke() }
    val queued = mutableListOf<Runnable>()
    val optionsCaptured = slot<Bundle>()
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), capture(optionsCaptured), any()) } answers {
      val id = firstArg<Long>()
      val callback = arg<ITranscriptionCallback>(4)
      callback.onSegment(id, 1, 0, 100, "before")
      if (ackBeforeTerminal) queued.removeAt(0).run()
      callback.onError(id, 1)
      callback.onSegment(id, 2, 100, 200, "after")
      id
    }
    val binding = SpeechDogBinding(context, identity, { it.run() }, listener, schedulePreviewAcknowledgement = { queued.add(it) })
    try {
      assertTrue(binding.bind())
      prepareConnectedBinding(binding, remote, v)
      assertTrue(binding.transcribe(ByteArrayInputStream(byteArrayOf()), streaming = true) > 0)
      assertTrue(optionsCaptured.captured.getBoolean(SpeechDogContract.OPTION_STREAMING))
      verify(exactly = 1) { listener.onSegment(any(), any(), any(), any(), any()) }
      if (ackBeforeTerminal) {
        assertTrue(queued.isEmpty())
        verify(exactly = 1) { remote.ackSegment(any(), any(), any()) }
      } else {
        assertEquals(1, queued.size)
        queued.single().run()
        verify(exactly = 0) { remote.ackSegment(any(), any(), any()) }
      }
    } finally { binding.close(); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `active transfer releases local resources when remote cleanup is saturated`() {
    val occupied = CountDownLatch(SpeechDogCleanupDispatcher.WORKERS)
    val releaseRemote = CountDownLatch(1)
    val drained = CountDownLatch(SpeechDogCleanupDispatcher.WORKERS + SpeechDogCleanupDispatcher.QUEUE_CAPACITY)
    val readStarted = CountDownLatch(1)
    val inputClosed = CountDownLatch(1)
    val readFd = AtomicReference<FileDescriptor>()
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers {
      readFd.set(secondArg<ParcelFileDescriptor>().fileDescriptor)
      firstArg<Long>()
    }
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val context = ApplicationProvider.getApplicationContext<Application>()
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    prepareConnectedBinding(binding, remote, v)
    val source = object : InputStream() {
      override fun read(): Int { readStarted.countDown(); inputClosed.await(); return -1 }
      override fun close() { inputClosed.countDown() }
    }
    try {
      repeat(SpeechDogCleanupDispatcher.WORKERS) {
        assertTrue(SpeechDogCleanupDispatcher.submit(Runnable { occupied.countDown(); try { releaseRemote.await() } finally { drained.countDown() } }))
      }
      assertTrue(occupied.await(10, TimeUnit.SECONDS))
      repeat(SpeechDogCleanupDispatcher.QUEUE_CAPACITY) { assertTrue(SpeechDogCleanupDispatcher.submit(Runnable { drained.countDown() })) }
      assertTrue(binding.transcribe(source) > 0)
      assertTrue(readStarted.await(10, TimeUnit.SECONDS))
      binding.releaseLocal()
      assertTrue(inputClosed.await(10, TimeUnit.SECONDS))
      assertFalse(readFd.get().valid())
    } finally { releaseRemote.countDown(); assertTrue(drained.await(10, TimeUnit.SECONDS)); binding.close() }
  }

  @Test fun `ambiguous submission closes input without waiting for remote cancel`() {
    val remote = mockk<ITranscriptionService>(relaxed = true)
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val inputClosed = CountDownLatch(1)
    every { remote.transcribe(any(), any(), any(), any(), any()) } throws RemoteException("lost reply")
    every { remote.cancel(any(), any()) } answers { entered.countDown(); release.await(); Unit }
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val context = ApplicationProvider.getApplicationContext<Application>()
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    prepareConnectedBinding(binding, remote, v)
    val source = object : ByteArrayInputStream(byteArrayOf()) { override fun close() { inputClosed.countDown(); super.close() } }
    val pool = Executors.newSingleThreadExecutor()
    try {
      val submitted = pool.submit<Long> { binding.transcribe(source) }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      assertEquals(0L, submitted.get(10, TimeUnit.SECONDS).toLong())
      assertTrue(inputClosed.await(10, TimeUnit.SECONDS))
      assertFalse(binding.cancel())
    } finally { release.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); binding.close() }
  }

  @Test fun `cancellation owning an in-flight accepted submission confirms once`() {
    val remote = mockk<ITranscriptionService>(relaxed = true)
    val submitted = CountDownLatch(1)
    val allowReply = CountDownLatch(1)
    val inputClosed = CountDownLatch(1)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { submitted.countDown(); allowReply.await(); firstArg<Long>() }
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val context = ApplicationProvider.getApplicationContext<Application>()
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    prepareConnectedBinding(binding, remote, v)
    val source = object : ByteArrayInputStream(byteArrayOf()) { override fun close() { inputClosed.countDown(); super.close() } }
    val pool = Executors.newFixedThreadPool(2)
    try {
      val submission = pool.submit<Long> { binding.transcribe(source) }
      assertTrue(submitted.await(10, TimeUnit.SECONDS))
      val cancellation = pool.submit<Boolean> { binding.cancel() }
      assertTrue(inputClosed.await(10, TimeUnit.SECONDS))
      allowReply.countDown()
      assertTrue(submission.get(10, TimeUnit.SECONDS) > 0)
      assertTrue(cancellation.get(10, TimeUnit.SECONDS))
      assertTrue(binding.cancel())
      verify(exactly = 1) { remote.cancel(any(), any()) }
    } finally { allowReply.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); binding.close() }
  }

  @Test fun `late accepted reply after cancellation timeout triggers best effort cancel`() {
    val remote = mockk<ITranscriptionService>(relaxed = true)
    val entered = CountDownLatch(1)
    val reply = CountDownLatch(1)
    val remoteCancel = CountDownLatch(1)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { entered.countDown(); reply.await(); firstArg<Long>() }
    every { remote.cancel(any(), any()) } answers { remoteCancel.countDown(); Unit }
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val context = ApplicationProvider.getApplicationContext<Application>()
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true), { false })
    prepareConnectedBinding(binding, remote, v)
    val pool = Executors.newSingleThreadExecutor()
    try {
      val submission = pool.submit<Long> { binding.transcribe(ByteArrayInputStream(byteArrayOf())) }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      assertFalse(binding.cancel())
      reply.countDown()
      assertTrue(submission.get(10, TimeUnit.SECONDS) > 0)
      assertTrue(remoteCancel.await(10, TimeUnit.SECONDS))
      assertFalse(binding.cancel())
      verify(exactly = 1) { remote.cancel(any(), any()) }
    } finally { reply.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); binding.close() }
  }

  @Test fun `local release captures a transfer racing registration`() {
    val registering = CountDownLatch(1)
    val allowRegistration = CountDownLatch(1)
    val allowReply = CountDownLatch(1)
    val inputClosed = CountDownLatch(1)
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { allowReply.await(); firstArg<Long>() }
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val context = ApplicationProvider.getApplicationContext<Application>()
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true),
      beforeTransferRegistered = { registering.countDown(); allowRegistration.await() })
    prepareConnectedBinding(binding, remote, v)
    val source = object : ByteArrayInputStream(byteArrayOf()) { override fun close() { inputClosed.countDown(); super.close() } }
    val pool = Executors.newSingleThreadExecutor()
    val closer = Thread { binding.releaseLocal() }
    try {
      val submission = pool.submit<Long> { binding.transcribe(source) }
      assertTrue(registering.await(10, TimeUnit.SECONDS))
      closer.start()
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      while (closer.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
      assertEquals(Thread.State.BLOCKED, closer.state)
      allowRegistration.countDown()
      closer.join(10000)
      assertFalse(closer.isAlive)
      assertTrue(inputClosed.await(10, TimeUnit.SECONDS))
      allowReply.countDown()
      submission.get(10, TimeUnit.SECONDS)
    } finally { allowRegistration.countDown(); allowReply.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); binding.close() }
  }

  @Test fun `ERROR_BUSY and ERROR_NO_MODEL mark binding unusable and block queryServiceInfo`() {
    for (errorCode in listOf(SpeechDogContract.ERROR_BUSY, SpeechDogContract.ERROR_NO_MODEL)) {
      mockkStatic(KeyCachingService::class)
      every { KeyCachingService.isLocked() } returns false
      TranscriptionSessions.onUnlock()
      val context = mockk<Context>(relaxed = true)
      every { context.applicationContext } returns context
      every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
      val v = verified(Binder.getCallingUid())
      val identity = mockk<SpeechDogIdentity>()
      every { identity.service() } returns v
      val callback = AtomicReference<ITranscriptionCallback>()
      val remote = mockk<ITranscriptionService>(relaxed = true)
      every { remote.transcribe(any(), any(), any(), any(), any()) } answers { callback.set(arg(4)); firstArg<Long>() }
      every { remote.getServiceInfo() } returns serviceInfoBundle(modelReady = true)
      val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
      try {
        assertTrue(binding.bind())
        prepareConnectedBinding(binding, remote, v)
        assertTrue(binding.isUsable())
        val id = binding.transcribe(ByteArrayInputStream(byteArrayOf(1)))
        assertTrue(id > 0)
        callback.get().onError(id, errorCode)
        assertFalse(binding.isUsable())
        assertNull(binding.queryServiceInfo())
        verify(exactly = 0) { remote.getServiceInfo() }
      } finally { binding.close(); unmockkStatic(KeyCachingService::class) }
    }
  }

  @Test fun `identity service exception during transcribe closes input and binding`() {
    val inputClosed = CountDownLatch(1)
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } throws RuntimeException("pm crashed")
    val listener = mockk<SpeechDogBinding.Listener>(relaxed = true)
    val remote = mockk<ITranscriptionService>(relaxed = true)
    val binding = SpeechDogBinding(context, identity, { it.run() }, listener)
    prepareConnectedBinding(binding, remote, v)
    val source = object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
      override fun close() { inputClosed.countDown(); super.close() }
    }
    try {
      assertEquals(0L, binding.transcribe(source))
      assertTrue(inputClosed.await(5, TimeUnit.SECONDS))
      verify(exactly = 0) { remote.transcribe(any(), any(), any(), any(), any()) }
      verify(exactly = 1) { listener.onDisconnected() }
    } finally { binding.close() }
  }

  @Test fun `queryServiceInfo catches RemoteException closes binding and returns null`() {
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val listener = mockk<SpeechDogBinding.Listener>(relaxed = true)
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.getServiceInfo() } throws RemoteException("dead binder")
    val binding = SpeechDogBinding(context, identity, { it.run() }, listener)
    prepareConnectedBinding(binding, remote, v)
    try {
      assertNull(binding.queryServiceInfo())
      verify(exactly = 1) { listener.onDisconnected() }
      assertFalse(binding.isUsable())
    } finally { binding.close() }
  }

  @Test fun `service assigned session id differing from request id streams delivers and cancels cleanly`() {
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val v = verified(Binder.getCallingUid())
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val callbackRef = AtomicReference<ITranscriptionCallback>()
    val ackedSessions = mutableListOf<Pair<Long, Long>>()
    val cancelledSessions = mutableListOf<Long>()
    val nextSessionId = AtomicInteger(1) // Simulates SpeechDog already having completed session 1 earlier.
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers {
      callbackRef.set(arg(4))
      nextSessionId.incrementAndGet().toLong() // Returns 2L for requestId 1L, 3L for requestId 2L, 4L for requestId 3L.
    }
    every { remote.ackSegment(any(), any(), any()) } answers {
      ackedSessions.add(firstArg<Long>() to secondArg<Long>())
    }
    every { remote.cancel(any(), any()) } answers {
      cancelledSessions.add(firstArg<Long>())
    }
    val results = mutableListOf<Long>()
    val segments = mutableListOf<Pair<Long, String>>()
    val listener = mockk<SpeechDogBinding.Listener>(relaxed = true)
    every { listener.onResultAvailable(any()) } answers { results.add(firstArg()) }
    every { listener.onSegment(any(), any(), any(), any(), any()) } answers {
      segments.add(firstArg<Long>() to arg(3))
      arg<() -> Unit>(4).invoke()
    }
    val binding = SpeechDogBinding(context, identity, { it.run() }, listener, schedulePreviewAcknowledgement = { it.run() })
    try {
      assertTrue(binding.bind())
      prepareConnectedBinding(binding, remote, v)

      // First request on this binding: requestId=1, SpeechDog assigns sessionId=2.
      val sessionA = binding.transcribe(ByteArrayInputStream(byteArrayOf(1, 2, 3)), streaming = true)
      assertEquals(2L, sessionA)
      callbackRef.get().onSegment(sessionA, 1L, 0L, 500L, "hello")
      assertEquals(listOf(2L to "hello"), segments)
      assertEquals(listOf(2L to 1L), ackedSessions)
      callbackRef.get().onResult(sessionA, "hello world")
      assertEquals(listOf(2L), results)
      assertEquals("hello world", binding.takeResult(sessionA))

      // Second request on the same binding: requestId=2, SpeechDog assigns sessionId=3.
      val sessionB = binding.transcribe(ByteArrayInputStream(byteArrayOf(4, 5, 6)), streaming = true)
      assertEquals(3L, sessionB)
      // Stale callback for retired session 2 must be ignored.
      callbackRef.get().onResult(sessionA, "stale")
      assertEquals(listOf(2L), results)
      callbackRef.get().onResult(sessionB, "second transcript")
      assertEquals(listOf(2L, 3L), results)
      assertEquals("second transcript", binding.takeResult(sessionB))

      // Third request cancelled in-flight must cancel the service-assigned sessionId (4L), not requestId (3L).
      val sessionC = binding.transcribe(ByteArrayInputStream(byteArrayOf(7, 8, 9)), streaming = true)
      assertEquals(4L, sessionC)
      assertTrue(binding.cancel())
      assertEquals(listOf(4L), cancelledSessions)
    } finally { binding.close(); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `concurrent cancel during in-flight submission cancels service assigned session id`() {
    val entered = CountDownLatch(1)
    val reply = CountDownLatch(1)
    val cancelledId = AtomicReference<Long>()
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val v = verified()
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns v
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers {
      entered.countDown()
      reply.await()
      42L // Service-assigned sessionId != requestId (1L)
    }
    every { remote.cancel(any(), any()) } answers {
      cancelledId.set(firstArg())
    }
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    val pool = Executors.newFixedThreadPool(2)
    try {
      assertTrue(binding.bind())
      prepareConnectedBinding(binding, remote, v)
      val submission = pool.submit<Long> { binding.transcribe(ByteArrayInputStream(byteArrayOf(1))) }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      val cancellation = pool.submit<Boolean> { binding.cancel() }
      Thread.sleep(50)
      reply.countDown()
      assertEquals(42L, submission.get(10, TimeUnit.SECONDS))
      assertTrue(cancellation.get(10, TimeUnit.SECONDS))
      assertEquals(42L, cancelledId.get())
    } finally { reply.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); binding.close(); unmockkStatic(KeyCachingService::class) }
  }
}
