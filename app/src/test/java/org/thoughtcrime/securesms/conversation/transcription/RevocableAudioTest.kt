/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class RevocableAudioTest {
  @Test fun `admission remains bounded while close is blocked and recovers after release`() {
    val entered = CountDownLatch(ScribeSourceCleanupDispatcher.WORKERS)
    val release = CountDownLatch(1)
    val finished = CountDownLatch(ScribeSourceCleanupDispatcher.WORKERS)
    val transfers = (1..ScribeSourceCleanupDispatcher.WORKERS).map {
      revocableAudio(object : InputStream() {
        override fun read(): Int = -1
        override fun close() { entered.countDown(); try { release.await() } finally { finished.countDown() } }
      })
    }
    var rejectedClosed = false
    try {
      transfers.forEach { it.close() }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      assertThrows(IllegalStateException::class.java) {
        revocableAudio(object : ByteArrayInputStream(byteArrayOf()) { override fun close() { rejectedClosed = true; super.close() } })
      }
      assertTrue(rejectedClosed)
    } finally { release.countDown(); assertTrue(finished.await(10, TimeUnit.SECONDS)) }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    var next: RevocableAudio? = null
    while (next == null && System.nanoTime() < deadline) {
      next = runCatching { revocableAudio(ByteArrayInputStream(byteArrayOf())) }.getOrNull()
      if (next == null) Thread.yield()
    }
    assertNotNull(next)
    next?.close()
  }

  @Test fun `revocation closes a source whose read waits for close once`() {
    val reading = CountDownLatch(1)
    val closed = CountDownLatch(1)
    val count = AtomicInteger()
    val input = object : InputStream() {
      override fun read(): Int { reading.countDown(); closed.await(); return -1 }
      override fun close() { count.incrementAndGet(); closed.countDown() }
    }
    val audio = revocableAudio(input)
    val fd = audio.readEnd.fileDescriptor
    audio.start()
    assertTrue(reading.await(10, TimeUnit.SECONDS))
    audio.close()
    audio.close()
    assertFalse(fd.valid())
    assertTrue(closed.await(10, TimeUnit.SECONDS))
    assertEquals(1, count.get())
  }

  @Test fun `pipe creation failure closes the owned input`() {
    var closed = false
    val input = object : ByteArrayInputStream(byteArrayOf(1)) { override fun close() { closed = true; super.close() } }
    mockkStatic(ParcelFileDescriptor::class)
    try {
      every { ParcelFileDescriptor.createReliablePipe() } throws IOException("pipe unavailable")
      assertThrows(IOException::class.java) { revocableAudio(input) }
      assertTrue(closed)
    } finally { unmockkStatic(ParcelFileDescriptor::class) }
  }
}
