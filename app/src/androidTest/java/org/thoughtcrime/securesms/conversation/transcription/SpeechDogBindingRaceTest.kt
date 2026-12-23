/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.content.ComponentName
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import im.collie.speechdog.ipc.v1.ITranscriptionCallback
import im.collie.speechdog.ipc.v1.ITranscriptionService
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class SpeechDogBindingRaceTest {
  @After fun awaitSourceCleanup() {
    assertTrue("source cleanup did not finish", SpeechDogSourceCleanupDispatcher.awaitIdle(30, TimeUnit.SECONDS))
  }

  private abstract class Broker : ITranscriptionService.Stub() {
    override fun getServiceInfo(): Bundle = Bundle().apply {
      putInt(SpeechDogContract.INFO_API_VERSION, SpeechDogContract.API_VERSION_V1)
      putBoolean(SpeechDogContract.INFO_MODEL_READY, true)
    }
    override fun cancel(id: Long, callback: ITranscriptionCallback?) { }
    override fun ackSegment(id: Long, sequence: Long, callback: ITranscriptionCallback?) { }
  }

  private fun binding(broker: ITranscriptionService, errors: AtomicInteger = AtomicInteger()): SpeechDogBinding {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val verified = SpeechDogInstallStatus.Verified(ComponentName(context, SpeechDogBindingRaceTest::class.java), Process.myUid())
    val listener = object : SpeechDogBinding.Listener {
      override fun onReady(info: SpeechDogServiceInfo) { }
      override fun onResultAvailable(sessionId: Long) { }
      override fun onError(sessionId: Long, code: Int) { errors.incrementAndGet() }
      override fun onDisconnected() { }
    }
    val identity = object : SpeechDogIdentity(context, SpeechDogPolicy("")) {
      override fun service(): SpeechDogInstallStatus.Verified = verified
    }
    val result = SpeechDogBinding(context, identity, { it.run() }, listener)
    fun field(name: String) = SpeechDogBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    field("remote").set(result, broker)
    field("expected").set(result, verified)
    (field("ready").get(result) as AtomicBoolean).set(true)
    return result
  }

  @Test fun rejectedSubmissionDoesNotWedgeConcurrentCancel() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val remoteCancels = AtomicInteger()
    val attempts = AtomicInteger()
    val broker = object : Broker() {
      override fun transcribe(id: Long, audio: ParcelFileDescriptor?, mime: String?, options: Bundle?, callback: ITranscriptionCallback?): Long {
        attempts.incrementAndGet(); entered.countDown(); release.await(30, TimeUnit.SECONDS); return 0
      }
      override fun cancel(id: Long, callback: ITranscriptionCallback?) { remoteCancels.incrementAndGet() }
    }
    val binding = binding(broker)
    val submitted = AtomicReference<Long>()
    val cancelled = AtomicReference<Boolean>()
    val submit = Thread { submitted.set(binding.transcribe(ByteArrayInputStream(byteArrayOf()))) }
    val cancel = Thread { cancelled.set(binding.cancel()) }
    try {
      submit.start()
      assertTrue(entered.await(30, TimeUnit.SECONDS))
      cancel.start()
      val field = SpeechDogBinding::class.java.getDeclaredField("cancellation").apply { isAccessible = true }
      val lock = SpeechDogBinding::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(binding)
      val deadline = SystemClock.elapsedRealtime() + 30000
      fun claimed() = synchronized(lock) { field.get(binding) != null }
      while (!claimed() && SystemClock.elapsedRealtime() < deadline) Thread.yield()
      assertTrue("cancel did not claim the in-flight submission", claimed())
      release.countDown()
      submit.join(30000); cancel.join(30000)
      assertEquals(0L, submitted.get()?.toLong() ?: -1L)
      assertEquals(true, cancelled.get())
      assertEquals(0, remoteCancels.get())
      assertTrue(binding.cancel())
      assertEquals(0L, binding.transcribe(ByteArrayInputStream(byteArrayOf())))
      assertEquals("binding did not allow a retry", 2, attempts.get())
    } finally { release.countDown(); submit.join(30000); cancel.join(30000); binding.close() }
  }

  @Test fun unconfirmedErrorStaysUnconfirmedAfterCallback() {
    val callback = AtomicReference<ITranscriptionCallback>()
    val errors = AtomicInteger()
    val broker = object : Broker() {
      override fun transcribe(id: Long, audio: ParcelFileDescriptor?, mime: String?, options: Bundle?, listener: ITranscriptionCallback?): Long {
        callback.set(listener); return id
      }
    }
    for (errorCode in listOf(SpeechDogContract.ERROR_FAILED, SpeechDogContract.ERROR_TEARDOWN_UNCONFIRMED)) {
      val binding = binding(broker, errors)
      try {
        val id = binding.transcribe(ByteArrayInputStream(byteArrayOf()))
        assertTrue(id > 0)
        callback.get().onError(id + 1, SpeechDogContract.ERROR_TEARDOWN_UNCONFIRMED)
        assertEquals("mismatched session callback was delivered", 0, errors.get())
        callback.get().onError(id, errorCode)
        assertEquals(1, errors.get())
        assertFalse(binding.cancel())
        assertFalse(binding.cancel())
        assertEquals(0L, binding.transcribe(ByteArrayInputStream(byteArrayOf())))
      } finally { binding.close() }
      errors.set(0)
    }
  }

  @Test fun cancelAfterRejectionDoesNotCancelAnUnknownRequest() {
    val closing = CountDownLatch(1)
    val allowClose = CountDownLatch(1)
    val remoteCancels = AtomicInteger()
    val broker = object : Broker() {
      override fun transcribe(id: Long, audio: ParcelFileDescriptor?, mime: String?, options: Bundle?, callback: ITranscriptionCallback?): Long = 0
      override fun cancel(id: Long, callback: ITranscriptionCallback?) { remoteCancels.incrementAndGet() }
    }
    val binding = binding(broker)
    val source = object : InputStream() {
      override fun read(): Int = -1
      override fun close() { closing.countDown(); allowClose.await(30, TimeUnit.SECONDS) }
    }
    val submit = Thread { binding.transcribe(source) }
    try {
      submit.start()
      assertTrue(closing.await(30, TimeUnit.SECONDS))
      assertTrue(binding.cancel())
      assertEquals(0, remoteCancels.get())
    } finally { allowClose.countDown(); submit.join(30000); binding.close() }
  }

  @Test fun lostSubmissionReplyNeverClaimsTeardown() {
    val remoteCancels = AtomicInteger()
    val cancelCalled = CountDownLatch(1)
    val broker = object : Broker() {
      override fun transcribe(id: Long, audio: ParcelFileDescriptor?, mime: String?, options: Bundle?, callback: ITranscriptionCallback?): Long {
        throw android.os.RemoteException("reply lost")
      }
      override fun cancel(id: Long, callback: ITranscriptionCallback?) {
        remoteCancels.incrementAndGet()
        cancelCalled.countDown()
        throw IllegalStateException("unknown teardown")
      }
    }
    val binding = binding(broker)
    try {
      assertEquals(0L, binding.transcribe(ByteArrayInputStream(byteArrayOf())))
      assertTrue(cancelCalled.await(10, TimeUnit.SECONDS))
      assertEquals(1, remoteCancels.get())
      assertFalse(binding.cancel())
      assertFalse(binding.cancel())
      assertEquals(0L, binding.transcribe(ByteArrayInputStream(byteArrayOf())))
    } finally { binding.close() }
  }
}
