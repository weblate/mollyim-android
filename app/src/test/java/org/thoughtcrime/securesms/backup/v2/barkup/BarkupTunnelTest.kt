/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import io.mockk.mockk
import okhttp3.WebSocket
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.CountDownLatch

class BarkupTunnelTest {
  private val upgrade = "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\n\r\n".toByteArray()

  @Test
  fun acceptsWholeBinaryFramesAndControlFrames() {
    val stream = upgrade + byteArrayOf(0x82.toByte(), 126, 128.toByte(), 0) + ByteArray(32768) +
      byteArrayOf(0x89.toByte(), 0, 0x82.toByte(), 1, 42, 0x88.toByte(), 0)
    val input = BarkupFrameLimit(stream.inputStream())
    assertArrayEquals(stream, input.readNBytes(stream.size))
  }

  @Test
  fun rejectsOversizedFragmentedAndCompressedFramesBeforeReadingPayload() {
    for (header in listOf(
      byteArrayOf(0x82.toByte(), 126, 128.toByte(), 1),
      byteArrayOf(0x82.toByte(), 127),
      byteArrayOf(0x02, 1),
      byteArrayOf(0xc2.toByte(), 1)
    )) {
      val input = BarkupFrameLimit((upgrade + header).inputStream())
      assertThrows(ProtocolException::class.java) { input.readBytes() }
    }
  }

  @Test
  fun remoteCloseDrainsFinalBytesEvenIfCloseReplyFails() {
    val socket = mockk<WebSocket>(relaxed = true)
    val listener = BarkupTunnelInput(CountDownLatch(1)) { error("Unexpected cancellation") }
    listener.onMessage(socket, "final".encodeUtf8())
    listener.onClosing(socket, 1000, "")
    listener.onFailure(socket, EOFException(), null)
    assertEquals("final", listener.input.reader().readText())
  }

  @Test
  fun localCancellationDropsQueuedBytes() {
    val socket = mockk<WebSocket>(relaxed = true)
    val listener = BarkupTunnelInput(CountDownLatch(1)) { error("Unexpected cancellation") }
    listener.onMessage(socket, "final".encodeUtf8())
    listener.cancel()
    assertThrows(IOException::class.java) { listener.input.read() }
  }
}
