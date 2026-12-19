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
        if (revoked.get()) writeEnd.closeWithError("Audio revoked") else writeEnd.close()
      } catch (_: Exception) {
        runCatching { writeEnd.closeWithError("Audio transfer failed") }
      } finally {
        buffer.fill(0)
        runCatching { input.close() }
      }
    }, "scribe-audio").start()
  }

  fun revoke() { synchronized(writeLock) { revoked.set(true) } }

  override fun close() {
    revoke()
    runCatching { input.close() }
    runCatching { writeEnd.closeWithError("Audio revoked") }
    runCatching { readEnd.close() }
  }
}
