/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.RemoteException
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import io.mockk.*
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.FileDescriptor
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.colliescribe.ipc.v1.ITranscriptionService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.service.KeyCachingService

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class ScribeBindingSubmissionTest {
  @Test fun `rejected source close falls back on submission worker without starting writer`() {
    val occupied = CountDownLatch(ScribeSourceCleanupDispatcher.WORKERS)
    val releaseWorkers = CountDownLatch(1)
    val drained = CountDownLatch(ScribeSourceCleanupDispatcher.WORKERS + ScribeSourceCleanupDispatcher.QUEUE_CAPACITY)
    val submitted = CountDownLatch(1)
    val reply = CountDownLatch(1)
    val closed = CountDownLatch(1)
    val closeCount = AtomicInteger()
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers { submitted.countDown(); reply.await(); secondArg<Long>() }
    val binding = ScribeBinding(ApplicationProvider.getApplicationContext<Application>(), mockk(relaxed = true), { it.run() }, mockk(relaxed = true))
    fun field(name: String) = ScribeBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    field("remote").set(binding, remote)
    field("generation").setLong(binding, 1)
    (field("ready").get(binding) as AtomicBoolean).set(true)
    val file = File.createTempFile("scribe-source", ".audio", ApplicationProvider.getApplicationContext<Application>().cacheDir)
    val closedOn = AtomicReference<Thread>()
    val submissionThread = AtomicReference<Thread>()
    val input = object : FileInputStream(file) {
      override fun close() { closedOn.set(Thread.currentThread()); closeCount.incrementAndGet(); super.close(); closed.countDown() }
    }
    val sourceFd = input.fd
    val pool = Executors.newFixedThreadPool(2)
    try {
      repeat(ScribeSourceCleanupDispatcher.WORKERS) { assertTrue(ScribeSourceCleanupDispatcher.submit(Runnable { occupied.countDown(); try { releaseWorkers.await() } finally { drained.countDown() } })) }
      assertTrue(occupied.await(10, TimeUnit.SECONDS))
      repeat(ScribeSourceCleanupDispatcher.QUEUE_CAPACITY) { assertTrue(ScribeSourceCleanupDispatcher.submit(Runnable { drained.countDown() })) }
      val submission = pool.submit<Long> { submissionThread.set(Thread.currentThread()); binding.transcribe(input) }
      assertTrue(submitted.await(10, TimeUnit.SECONDS))
      pool.submit { binding.releaseLocal() }.get(10, TimeUnit.SECONDS)
      assertEquals(0, closeCount.get())
      reply.countDown()
      submission.get(10, TimeUnit.SECONDS)
      assertTrue(closed.await(10, TimeUnit.SECONDS))
      assertEquals(1, closeCount.get())
      assertFalse(sourceFd.valid())
      assertSame(submissionThread.get(), closedOn.get())
    } finally { reply.countDown(); releaseWorkers.countDown(); assertTrue(drained.await(10, TimeUnit.SECONDS)); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); binding.close(); file.delete() }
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
    val identity = mockk<ScribeIdentity>()
    every { identity.service() } returns VerifiedScribe(ComponentName("example", "example.Service"), 42)
    val binding = ScribeBinding(context, identity, { it.run() }, mockk(relaxed = true))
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
    val identity = mockk<ScribeIdentity>()
    every { identity.service() } returns VerifiedScribe(ComponentName("example", "example.Service"), 42)
    val binding = ScribeBinding(context, identity, { it.run() }, mockk(relaxed = true))
    try {
      assertFalse(binding.bind())
      binding.releaseLocal()
      verify(exactly = 1) { context.unbindService(any()) }
      verify(exactly = 1) { context.unregisterReceiver(any()) }
    } finally { binding.close(); unmockkStatic(KeyCachingService::class) }
  }

  @Test fun `active transfer releases local resources when remote cleanup is saturated`() {
    val occupied = CountDownLatch(ScribeCleanupDispatcher.WORKERS)
    val releaseRemote = CountDownLatch(1)
    val drained = CountDownLatch(ScribeCleanupDispatcher.WORKERS + ScribeCleanupDispatcher.QUEUE_CAPACITY)
    val readStarted = CountDownLatch(1)
    val inputClosed = CountDownLatch(1)
    val readFd = AtomicReference<FileDescriptor>()
    val remote = mockk<ITranscriptionService>(relaxed = true)
    every { remote.transcribe(any(), any(), any(), any(), any()) } answers {
      readFd.set(thirdArg<ParcelFileDescriptor>().fileDescriptor)
      secondArg<Long>()
    }
    val context = ApplicationProvider.getApplicationContext<Application>()
    val binding = ScribeBinding(context, mockk(relaxed = true), { it.run() }, mockk(relaxed = true))
    fun field(name: String) = ScribeBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    field("remote").set(binding, remote)
    field("generation").setLong(binding, 1)
    (field("ready").get(binding) as AtomicBoolean).set(true)
    val source = object : InputStream() {
      override fun read(): Int { readStarted.countDown(); inputClosed.await(); return -1 }
      override fun close() { inputClosed.countDown() }
    }
    try {
      repeat(ScribeCleanupDispatcher.WORKERS) {
        assertTrue(ScribeCleanupDispatcher.submit(Runnable { occupied.countDown(); try { releaseRemote.await() } finally { drained.countDown() } }))
      }
      assertTrue(occupied.await(10, TimeUnit.SECONDS))
      repeat(ScribeCleanupDispatcher.QUEUE_CAPACITY) { assertTrue(ScribeCleanupDispatcher.submit(Runnable { drained.countDown() })) }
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
    val binding = ScribeBinding(context, mockk(relaxed = true), { it.run() }, mockk(relaxed = true))
    fun field(name: String) = ScribeBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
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
    val binding = ScribeBinding(context, mockk(relaxed = true), { it.run() }, mockk(relaxed = true))
    fun field(name: String) = ScribeBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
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
    val binding = ScribeBinding(context, mockk(relaxed = true), { it.run() }, mockk(relaxed = true), { false })
    fun field(name: String) = ScribeBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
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
    val binding = ScribeBinding(context, mockk(relaxed = true), { it.run() }, mockk(relaxed = true),
      beforeTransferRegistered = { registering.countDown(); allowRegistration.await() })
    fun field(name: String) = ScribeBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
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
