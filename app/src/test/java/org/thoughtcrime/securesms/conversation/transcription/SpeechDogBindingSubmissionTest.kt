/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Binder
import android.os.RemoteException
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import io.mockk.*
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.speechdog.ipc.v1.ITranscriptionService
import org.speechdog.ipc.v1.ITranscriptionCallback
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.service.KeyCachingService

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class SpeechDogBindingSubmissionTest {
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
    every { identity.service() } returns VerifiedSpeechDog(ComponentName("example", "example.Service"), 42)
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
    every { identity.service() } returns VerifiedSpeechDog(ComponentName("example", "example.Service"), 42)
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    try {
      assertFalse(binding.bind())
      binding.releaseLocal()
      verify(exactly = 1) { context.unbindService(any()) }
      verify(exactly = 1) { context.unregisterReceiver(any()) }
    } finally { binding.close(); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `late handshake is closed through its reserved teardown`() {
    val entered = CountDownLatch(1)
    val reply = CountDownLatch(1)
    val remoteClosed = CountDownLatch(1)
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    val connection = slot<ServiceConnection>()
    every { context.bindService(any<Intent>(), capture(connection), any<Int>()) } returns true
    val component = ComponentName("example", "example.Service")
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns VerifiedSpeechDog(component, 42)
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.handshake(any(), any()) } answers { entered.countDown(); reply.await(); 7L }
    every { remote.closeHandshake(7L, any()) } answers { remoteClosed.countDown(); Unit }
    val binder = mockk<IBinder>(relaxed = true)
    every { binder.queryLocalInterface(any()) } returns remote
    val pool = Executors.newSingleThreadExecutor()
    val binding = SpeechDogBinding(context, identity, pool, mockk(relaxed = true))
    try {
      assertTrue(binding.bind())
      connection.captured.onServiceConnected(component, binder)
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      binding.releaseLocal()
      assertFalse(remoteClosed.await(100, TimeUnit.MILLISECONDS))
      reply.countDown()
      assertTrue(remoteClosed.await(10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.closeHandshake(7L, any()) }
      verify(exactly = 1) { context.unbindService(any()) }
    } finally { reply.countDown(); binding.close(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `binding rejects saturated teardown capacity and recovers`() {
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns VerifiedSpeechDog(ComponentName("example", "example.Service"), 42)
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
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns VerifiedSpeechDog(ComponentName("example", "example.Service"), 42)
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { entered.countDown(); reply.await(); secondArg<Long>() }
    every { remote.cancel(any(), any(), any()) } answers { cancelled.countDown(); Unit }
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    val pool = Executors.newSingleThreadExecutor()
    try {
      assertTrue(binding.bind())
      field("remote").set(binding, remote)
      field("generation").setLong(binding, 1)
      (field("ready").get(binding) as AtomicBoolean).set(true)
      val submission = pool.submit<Long> { binding.transcribe(ByteArrayInputStream(byteArrayOf())) }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      binding.releaseLocal()
      assertFalse(cancelled.await(100, TimeUnit.MILLISECONDS))
      reply.countDown()
      assertTrue(submission.get(10, TimeUnit.SECONDS) > 0)
      assertTrue(cancelled.await(10, TimeUnit.SECONDS))
      assertTrue(binding.awaitRemoteCancelReturn(submission.get(10, TimeUnit.SECONDS), 10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(any(), any(), any()) }
    } finally { reply.countDown(); binding.close(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `failed remote cancellation is not reported as a normal return`() {
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns VerifiedSpeechDog(ComponentName("example", "example.Service"), 42)
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { secondArg<Long>() }
    every { remote.cancel(any(), any(), any()) } throws IllegalStateException("unconfirmed")
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    try {
      assertTrue(binding.bind())
      field("remote").set(binding, remote)
      field("generation").setLong(binding, 1)
      (field("ready").get(binding) as AtomicBoolean).set(true)
      val id = binding.transcribe(ByteArrayInputStream(byteArrayOf()))
      assertTrue(id > 0)
      binding.releaseLocal()
      assertFalse(binding.awaitRemoteCancelReturn(id, 10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(any(), any(), any()) }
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
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns VerifiedSpeechDog(ComponentName("example", "example.Service"), Binder.getCallingUid())
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { callback.set(arg(4)); secondArg<Long>() }
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true),
      beforeTeardown = { beforeCleanup.countDown(); allowCleanup.await() })
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    try {
      assertTrue(binding.bind())
      field("remote").set(binding, remote)
      field("generation").setLong(binding, 1)
      (field("ready").get(binding) as AtomicBoolean).set(true)
      val id = binding.transcribe(ByteArrayInputStream(byteArrayOf()))
      assertTrue(id > 0)
      binding.releaseLocal()
      assertTrue(beforeCleanup.await(10, TimeUnit.SECONDS))
      callback.get().onError(1, id, 1)
      allowCleanup.countDown()
      assertTrue(binding.awaitRemoteCancelReturn(id, 10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(1, id, any()) }
    } finally { allowCleanup.countDown(); binding.close(); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `earlier confirmed cancellation cannot confirm a later failed request`() {
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns VerifiedSpeechDog(ComponentName("example", "example.Service"), 42)
    val calls = AtomicInteger()
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { secondArg<Long>() }
    every { remote.cancel(any(), any(), any()) } answers { if (calls.incrementAndGet() == 2) throw IllegalStateException("unconfirmed") }
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    try {
      assertTrue(binding.bind())
      field("remote").set(binding, remote)
      field("generation").setLong(binding, 1)
      (field("ready").get(binding) as AtomicBoolean).set(true)
      val first = binding.transcribe(ByteArrayInputStream(byteArrayOf()))
      assertTrue(first > 0 && binding.cancel())
      val second = binding.transcribe(ByteArrayInputStream(byteArrayOf()))
      assertTrue(second > 0 && second != first)
      binding.releaseLocal()
      assertFalse(binding.awaitRemoteCancelReturn(second, 10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(1, first, any()) }
      verify(exactly = 1) { remote.cancel(1, second, any()) }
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
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns VerifiedSpeechDog(ComponentName("example", "example.Service"), 42)
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } throws RemoteException("lost reply")
    every { remote.cancel(any(), any(), any()) } answers { cancelled.countDown(); Unit }
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    try {
      repeat(SpeechDogCleanupDispatcher.WORKERS) { assertTrue(SpeechDogCleanupDispatcher.submit(Runnable { occupied.countDown(); try { release.await() } finally { drained.countDown() } })) }
      assertTrue(occupied.await(10, TimeUnit.SECONDS))
      repeat(SpeechDogCleanupDispatcher.QUEUE_CAPACITY) { assertTrue(SpeechDogCleanupDispatcher.submit(Runnable { drained.countDown() })) }
      assertTrue(binding.bind())
      field("remote").set(binding, remote)
      field("generation").setLong(binding, 1)
      (field("ready").get(binding) as AtomicBoolean).set(true)
      assertEquals(0L, binding.transcribe(ByteArrayInputStream(byteArrayOf())))
      assertTrue(cancelled.await(10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(any(), any(), any()) }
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
    val component = ComponentName("example", "example.Service")
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns VerifiedSpeechDog(component, Binder.getCallingUid())
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers {
      arg<ITranscriptionCallback>(4).onError(1, secondArg<Long>(), 1)
      throw RemoteException("lost reply after callback")
    }
    every { remote.cancel(any(), any(), any()) } answers { cancelled.countDown(); Unit }
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true))
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    try {
      repeat(SpeechDogCleanupDispatcher.WORKERS) { assertTrue(SpeechDogCleanupDispatcher.submit(Runnable { occupied.countDown(); try { release.await() } finally { drained.countDown() } })) }
      assertTrue(occupied.await(10, TimeUnit.SECONDS))
      repeat(SpeechDogCleanupDispatcher.QUEUE_CAPACITY) { assertTrue(SpeechDogCleanupDispatcher.submit(Runnable { drained.countDown() })) }
      assertTrue(binding.bind())
      field("remote").set(binding, remote)
      field("generation").setLong(binding, 1)
      (field("ready").get(binding) as AtomicBoolean).set(true)
      assertEquals(0L, binding.transcribe(ByteArrayInputStream(byteArrayOf())))
      assertTrue(cancelled.await(10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(any(), any(), any()) }
    } finally { binding.close(); release.countDown(); assertTrue(drained.await(10, TimeUnit.SECONDS)); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `timed out cancellation retains reserved slot until late reply`() {
    val entered = CountDownLatch(1)
    val reply = CountDownLatch(1)
    val cancelled = CountDownLatch(1)
    val handshakeClosed = CountDownLatch(1)
    mockkStatic(KeyCachingService::class)
    every { KeyCachingService.isLocked() } returns false
    TranscriptionSessions.onUnlock()
    val context = mockk<Context>(relaxed = true)
    every { context.applicationContext } returns context
    every { context.bindService(any<Intent>(), any<ServiceConnection>(), any<Int>()) } returns true
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns VerifiedSpeechDog(ComponentName("example", "example.Service"), 42)
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { entered.countDown(); reply.await(); secondArg<Long>() }
    every { remote.cancel(any(), any(), any()) } answers { cancelled.countDown(); Unit }
    every { remote.closeHandshake(any(), any()) } answers { handshakeClosed.countDown(); Unit }
    val held = (1 until SpeechDogTeardownSlots.CAPACITY).map { requireNotNull(SpeechDogTeardownSlots.reserve()) }
    val binding = SpeechDogBinding(context, identity, { it.run() }, mockk(relaxed = true), { false })
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    val pool = Executors.newSingleThreadExecutor()
    try {
      assertTrue(binding.bind())
      field("remote").set(binding, remote)
      field("generation").setLong(binding, 1)
      (field("ready").get(binding) as AtomicBoolean).set(true)
      val submission = pool.submit<Long> { binding.transcribe(ByteArrayInputStream(byteArrayOf())) }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      assertFalse(binding.cancel())
      assertNull(SpeechDogTeardownSlots.reserve())
      assertFalse(handshakeClosed.await(100, TimeUnit.MILLISECONDS))
      reply.countDown()
      assertTrue(submission.get(10, TimeUnit.SECONDS) > 0)
      assertTrue(cancelled.await(10, TimeUnit.SECONDS))
      assertTrue(handshakeClosed.await(10, TimeUnit.SECONDS))
      verify(exactly = 1) { remote.cancel(any(), any(), any()) }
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
    val identity = mockk<SpeechDogIdentity>()
    every { identity.service() } returns VerifiedSpeechDog(ComponentName("example", "example.Service"), Binder.getCallingUid())
    val listener = mockk<SpeechDogBinding.Listener>(relaxed = true)
    every { listener.onSegment(any(), any(), any(), any(), any()) } answers { arg<() -> Unit>(4).invoke() }
    val queued = mutableListOf<Runnable>()
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribeSegments(any(), any(), any(), any(), any()) } answers {
      val id = secondArg<Long>()
      val callback = arg<ITranscriptionCallback>(4)
      callback.onSegment(1, id, 1, 0, 100, "before")
      if (ackBeforeTerminal) queued.removeAt(0).run()
      callback.onError(1, id, 1)
      callback.onSegment(1, id, 2, 100, 200, "after")
      id
    }
    val binding = SpeechDogBinding(context, identity, { it.run() }, listener, schedulePreviewAcknowledgement = { queued.add(it) })
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    try {
      assertTrue(binding.bind())
      field("remote").set(binding, remote)
      field("generation").setLong(binding, 1)
      (field("ready").get(binding) as AtomicBoolean).set(true)
      assertTrue(binding.transcribe(ByteArrayInputStream(byteArrayOf()), streaming = true) > 0)
      verify(exactly = 1) { listener.onSegment(any(), any(), any(), any(), any()) }
      if (ackBeforeTerminal) {
        assertTrue(queued.isEmpty())
        verify(exactly = 1) { remote.ackSegment(any(), any(), any(), any()) }
      } else {
        assertEquals(1, queued.size)
        queued.single().run()
        verify(exactly = 0) { remote.ackSegment(any(), any(), any(), any()) }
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
      readFd.set(thirdArg<ParcelFileDescriptor>().fileDescriptor)
      secondArg<Long>()
    }
    val context = ApplicationProvider.getApplicationContext<Application>()
    val binding = SpeechDogBinding(context, mockk(relaxed = true), { it.run() }, mockk(relaxed = true))
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    field("remote").set(binding, remote)
    field("generation").setLong(binding, 1)
    (field("ready").get(binding) as AtomicBoolean).set(true)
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
    every { remote.cancel(any(), any(), any()) } answers { entered.countDown(); release.await(); Unit }
    val context = ApplicationProvider.getApplicationContext<Application>()
    val binding = SpeechDogBinding(context, mockk(relaxed = true), { it.run() }, mockk(relaxed = true))
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    field("remote").set(binding, remote)
    field("generation").setLong(binding, 1)
    (field("ready").get(binding) as AtomicBoolean).set(true)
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
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { submitted.countDown(); allowReply.await(); secondArg<Long>() }
    val context = ApplicationProvider.getApplicationContext<Application>()
    val binding = SpeechDogBinding(context, mockk(relaxed = true), { it.run() }, mockk(relaxed = true))
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    field("remote").set(binding, remote)
    field("generation").setLong(binding, 1)
    (field("ready").get(binding) as AtomicBoolean).set(true)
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
      verify(exactly = 1) { remote.cancel(any(), any(), any()) }
    } finally { allowReply.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); binding.close() }
  }

  @Test fun `late accepted reply after cancellation timeout triggers best effort cancel`() {
    val remote = mockk<ITranscriptionService>(relaxed = true)
    val entered = CountDownLatch(1)
    val reply = CountDownLatch(1)
    val remoteCancel = CountDownLatch(1)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { entered.countDown(); reply.await(); secondArg<Long>() }
    every { remote.cancel(any(), any(), any()) } answers { remoteCancel.countDown(); Unit }
    val context = ApplicationProvider.getApplicationContext<Application>()
    val binding = SpeechDogBinding(context, mockk(relaxed = true), { it.run() }, mockk(relaxed = true), { false })
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    field("remote").set(binding, remote)
    field("generation").setLong(binding, 1)
    (field("ready").get(binding) as AtomicBoolean).set(true)
    val pool = Executors.newSingleThreadExecutor()
    try {
      val submission = pool.submit<Long> { binding.transcribe(ByteArrayInputStream(byteArrayOf())) }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      assertFalse(binding.cancel())
      reply.countDown()
      assertTrue(submission.get(10, TimeUnit.SECONDS) > 0)
      assertTrue(remoteCancel.await(10, TimeUnit.SECONDS))
      assertFalse(binding.cancel())
      verify(exactly = 1) { remote.cancel(any(), any(), any()) }
    } finally { reply.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); binding.close() }
  }

  @Test fun `local release captures a transfer racing registration`() {
    val registering = CountDownLatch(1)
    val allowRegistration = CountDownLatch(1)
    val allowReply = CountDownLatch(1)
    val inputClosed = CountDownLatch(1)
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { allowReply.await(); secondArg<Long>() }
    val context = ApplicationProvider.getApplicationContext<Application>()
    val binding = SpeechDogBinding(context, mockk(relaxed = true), { it.run() }, mockk(relaxed = true),
      beforeTransferRegistered = { registering.countDown(); allowRegistration.await() })
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    field("remote").set(binding, remote)
    field("generation").setLong(binding, 1)
    (field("ready").get(binding) as AtomicBoolean).set(true)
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
}
