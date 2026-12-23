/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.conversation.transcription

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Takes ownership even when pipe creation fails. */
internal fun revocableAudio(input: InputStream): RevocableAudio = RevocableAudio.create(input)

/** One-pass pipe. Revocation prevents further writes; it cannot erase bytes already received. */
internal class RevocableAudio private constructor(private val input: InputStream) : AutoCloseable {
  companion object {
    fun create(input: InputStream): RevocableAudio {
      if (!SpeechDogSourceCleanupDispatcher.reserve()) {
        input.close()
        throw IllegalStateException("Audio cleanup capacity unavailable")
      }
      return try {
        RevocableAudio(input)
      } catch (error: Throwable) {
        try { runCatching { input.close() } } finally { SpeechDogSourceCleanupDispatcher.release() }
        throw error
      }
    }
  }

  private val revoked = AtomicBoolean()
  private val inputCloseRequested = AtomicBoolean()
  private val writerClosing = AtomicBoolean()
  private val readerClosing = AtomicBoolean()
  private val writeLock = Any()
  private val pipe = ParcelFileDescriptor.createReliablePipe()
  val readEnd: ParcelFileDescriptor = pipe[0]
  private val writeEnd: ParcelFileDescriptor = pipe[1]

  fun start() {
    Thread({
      val buffer = ByteArray(16384)
      try {
        val fd = writeEnd.fileDescriptor
        Os.fcntlInt(fd, OsConstants.F_SETFL, Os.fcntlInt(fd, OsConstants.F_GETFL, 0) or OsConstants.O_NONBLOCK)
        while (!revoked.get()) {
          val count = input.read(buffer)
          if (count < 0 || revoked.get()) break
          var offset = 0
          while (offset < count && !revoked.get()) {
            val written = try {
              synchronized(writeLock) {
                if (revoked.get()) 0 else Os.write(fd, buffer, offset, count - offset)
              }
            } catch (e: ErrnoException) {
              if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) 0 else throw e
            }
            offset += written
            if (written == 0 && !revoked.get()) Thread.sleep(5)
          }
        }
        closeWriter(if (revoked.get()) "Audio revoked" else null)
      } catch (_: Exception) {
        closeWriter("Audio transfer failed")
      } finally {
        buffer.fill(0)
        requestInputClose()
      }
    }, "speechdog-audio").start()
  }

  fun revoke() { synchronized(writeLock) { revoked.set(true) } }

  private fun requestInputClose() {
    if (inputCloseRequested.compareAndSet(false, true)) {
      SpeechDogSourceCleanupDispatcher.submit(Runnable {
        try { runCatching { input.close() } } finally { SpeechDogSourceCleanupDispatcher.release() }
      })
    }
  }

  private fun closeWriter(error: String?) = synchronized(writeLock) {
    if (writerClosing.compareAndSet(false, true)) runCatching { if (error == null) writeEnd.close() else writeEnd.closeWithError(error) }
  }

  /** Close local pipe ends now; a source with a blocking close cannot hold the vault lock. */
  override fun close() {
    revoke()
    closeWriter("Audio revoked")
    if (readerClosing.compareAndSet(false, true)) runCatching { readEnd.close() }
    requestInputClose()
  }
}

/** A reservation guarantees a source-close slot before the source is admitted. */
internal object SpeechDogSourceCleanupDispatcher {
  internal const val WORKERS = 2
  private val permits = Semaphore(WORKERS)
  private val executor = ThreadPoolExecutor(WORKERS, WORKERS, 0, TimeUnit.SECONDS, ArrayBlockingQueue(WORKERS), { task ->
    Thread(task, "speechdog-source-close").apply { isDaemon = true }
  })
  fun reserve(): Boolean = permits.tryAcquire()
  fun release() = permits.release()
  /** Test synchronization only; never call from vault lock or the UI thread. */
  internal fun awaitIdle(timeout: Long, unit: TimeUnit): Boolean {
    if (!permits.tryAcquire(WORKERS, timeout, unit)) return false
    permits.release(WORKERS)
    return true
  }
  fun submit(task: Runnable) { executor.execute(task) }
}
