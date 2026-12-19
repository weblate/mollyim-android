/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.ByteArrayInputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class RevocableAudioTest {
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
