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
  @Test fun `source cleanup saturation preserves pipe revocation and one close owner`() {
    val occupied = CountDownLatch(ScribeSourceCleanupDispatcher.WORKERS)
    val releaseWorkers = CountDownLatch(1)
    val drained = CountDownLatch(ScribeSourceCleanupDispatcher.WORKERS + ScribeSourceCleanupDispatcher.QUEUE_CAPACITY)
    val reading = CountDownLatch(1)
    val releaseRead = CountDownLatch(1)
    val closed = CountDownLatch(1)
    val closeCount = AtomicInteger()
    val input = object : InputStream() {
      override fun read(): Int { reading.countDown(); releaseRead.await(); return -1 }
      override fun close() { closeCount.incrementAndGet(); closed.countDown() }
    }
    val audio = revocableAudio(input)
    val readFd = audio.readEnd.fileDescriptor
    try {
      repeat(ScribeSourceCleanupDispatcher.WORKERS) {
        assertTrue(ScribeSourceCleanupDispatcher.submit(Runnable { occupied.countDown(); try { releaseWorkers.await() } finally { drained.countDown() } }))
      }
      assertTrue(occupied.await(10, TimeUnit.SECONDS))
      repeat(ScribeSourceCleanupDispatcher.QUEUE_CAPACITY) { assertTrue(ScribeSourceCleanupDispatcher.submit(Runnable { drained.countDown() })) }
      audio.start()
      assertTrue(reading.await(10, TimeUnit.SECONDS))
      audio.close()
      audio.close()
      assertFalse(readFd.valid())
      assertEquals(0, closeCount.get())
      releaseRead.countDown()
      assertTrue(closed.await(10, TimeUnit.SECONDS))
      assertEquals(1, closeCount.get())
    } finally { releaseRead.countDown(); releaseWorkers.countDown(); assertTrue(drained.await(10, TimeUnit.SECONDS)); audio.close() }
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
