/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package dev.notune.transcribe

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import dev.notune.transcribe.audio.AudioInput
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Supply only the microphone samples. The real IME, dictation engine and input connection run as usual. */
class FixtureMicrophone : ContentProvider() {
  override fun onCreate(): Boolean {
    check(BuildConfig.DEBUG)
    val app = requireNotNull(context).app
    app.dictations.microphone = {
      AudioInput {
        val samples = ByteBuffer.wrap(app.assets.open("reply.pcm").use { it.readBytes() })
          .order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        object : AudioInput.Stream {
          override fun read(buffer: ShortArray): Boolean {
            if (!samples.hasRemaining()) return false
            buffer.fill(0)
            samples.get(buffer, 0, minOf(buffer.size, samples.remaining()))
            return true
          }

          override fun close() = Unit
        }
      }
    }
    return true
  }

  override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?) = null
  override fun getType(uri: Uri) = null
  override fun insert(uri: Uri, values: ContentValues?) = null
  override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
  override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
}
