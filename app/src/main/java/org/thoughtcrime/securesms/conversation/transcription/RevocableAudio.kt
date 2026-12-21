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
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.signal.core.util.logging.Log

/** Takes ownership even when pipe creation fails. */
internal fun revocableAudio(input: InputStream): RevocableAudio = try {
  RevocableAudio(input)
} catch (error: Throwable) {
  runCatching { input.close() }
  throw error
}

/** One-pass pipe. Revocation prevents further writes; it cannot erase bytes already received. */
internal class RevocableAudio(private val input: InputStream) : AutoCloseable {
  private val revoked = AtomicBoolean()
  private val inputClosing = AtomicBoolean()
  private val inputCloseLock = Any()
  private var inputCloseRequested = false
  private var inputCloseRejected = false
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
        closeInput()
      }
    }, "scribe-audio").start()
  }

  fun revoke() { synchronized(writeLock) { revoked.set(true) } }

  private fun closeInput() { if (inputClosing.compareAndSet(false, true)) runCatching { input.close() } }

  private fun closeWriter(error: String?) = synchronized(writeLock) {
    if (writerClosing.compareAndSet(false, true)) runCatching { if (error == null) writeEnd.close() else writeEnd.closeWithError(error) }
  }

  /** Close local pipe ends now; a source with a blocking close cannot hold the vault lock. */
  override fun close() {
    revoke()
    closeWriter("Audio revoked")
    if (readerClosing.compareAndSet(false, true)) runCatching { readEnd.close() }
    synchronized(inputCloseLock) {
      if (!inputCloseRequested) {
        inputCloseRequested = true
        inputCloseRejected = !ScribeSourceCleanupDispatcher.submit(Runnable { closeInput() })
      }
    }
  }
  /** Call on the submission worker after close; never on the vault revocation path. */
  fun closeRejectedSource() {
    val rejected = synchronized(inputCloseLock) { inputCloseRejected }
    if (rejected) closeInput()
  }
}

/** Local source closure is bounded separately from remote Binder cleanup. */
internal object ScribeSourceCleanupDispatcher {
  private val TAG = Log.tag(ScribeSourceCleanupDispatcher::class.java)
  internal const val WORKERS = 2
  internal const val QUEUE_CAPACITY = 16
  private val executor = ThreadPoolExecutor(WORKERS, WORKERS, 0, TimeUnit.SECONDS, ArrayBlockingQueue(QUEUE_CAPACITY), { task ->
    Thread(task, "scribe-source-close").apply { isDaemon = true }
  })
  fun submit(task: Runnable): Boolean = try { executor.execute(task); true }
  catch (_: RejectedExecutionException) { Log.w(TAG, "Source closure capacity exhausted; closure is unconfirmed"); false }
}
