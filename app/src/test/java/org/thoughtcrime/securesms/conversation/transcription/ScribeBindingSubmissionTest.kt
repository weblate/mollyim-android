/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.os.RemoteException
import androidx.test.core.app.ApplicationProvider
import io.mockk.*
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.colliescribe.ipc.v1.ITranscriptionService
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class ScribeBindingSubmissionTest {
  @Test fun `ambiguous submission closes input without waiting for remote cancel`() {
    val remote = mockk<ITranscriptionService>(relaxed = true)
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val inputClosed = AtomicBoolean()
    every { remote.transcribe(any(), any(), any(), any(), any()) } throws RemoteException("lost reply")
    every { remote.cancel(any(), any(), any()) } answers { entered.countDown(); release.await(); Unit }
    val context = ApplicationProvider.getApplicationContext<Application>()
    val binding = ScribeBinding(context, mockk(relaxed = true), { it.run() }, mockk(relaxed = true))
    fun field(name: String) = ScribeBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
    field("remote").set(binding, remote)
    field("generation").setLong(binding, 1)
    (field("ready").get(binding) as AtomicBoolean).set(true)
    val source = object : ByteArrayInputStream(byteArrayOf()) { override fun close() { inputClosed.set(true); super.close() } }
    val pool = Executors.newSingleThreadExecutor()
    try {
      val submitted = pool.submit<Long> { binding.transcribe(source) }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      assertEquals(0L, submitted.get(10, TimeUnit.SECONDS).toLong())
      assertTrue(inputClosed.get())
      assertFalse(binding.cancel())
    } finally { release.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)); binding.close() }
  }
}
