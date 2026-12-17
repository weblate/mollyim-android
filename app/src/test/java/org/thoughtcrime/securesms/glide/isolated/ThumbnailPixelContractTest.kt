/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.isolated

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class ThumbnailPixelContractTest {
  @Test
  fun acceptsValidJpegAndPngMetadata() {
    assertTrue(ThumbnailPixelContract.isValid(160, 120, 640, 76_800, "image/jpeg", 200, 200))
    assertTrue(ThumbnailPixelContract.isValid(512, 1024, 2048, 2_097_152, "image/png", 512, 1024))
  }

  @Test
  fun rejectsMalformedOrOversizedMetadata() {
    assertFalse(ThumbnailPixelContract.isValid(0, 10, 0, 0, "image/png", 100, 100))
    assertFalse(ThumbnailPixelContract.isValid(10, -1, 40, 40, "image/png", 100, 100))
    assertFalse(ThumbnailPixelContract.isValid(10, 10, 44, 400, "image/png", 100, 100))
    assertFalse(ThumbnailPixelContract.isValid(10, 10, 40, 404, "image/png", 100, 100))
    assertFalse(ThumbnailPixelContract.isValid(10, 10, 40, 400, "image/svg+xml", 100, 100))
    assertFalse(ThumbnailPixelContract.isValid(1024, 1024, 4096, 4_194_304, "image/png", 1024, 1024))
    assertFalse(ThumbnailPixelContract.isValid(101, 100, 404, 40_400, "image/jpeg", 100, 100))
    assertFalse(ThumbnailPixelContract.isValid(10, 10, 40, 400, "image/png", 2049, 100))
  }

  @Test
  fun detectsBroadStillImageFormatsAndSupportsUntypedPipeMode() {
    val webp = "RIFF\u0010\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)
    val gif = "GIF89a;".toByteArray(Charsets.ISO_8859_1)
    val bmp = ByteArray(14).apply { this[0] = 'B'.code.toByte(); this[1] = 'M'.code.toByte() }

    assertEquals("image/webp", ThumbnailEncodingContract.detectMimeType(webp))
    assertEquals("image/gif", ThumbnailEncodingContract.detectMimeType(gif))
    assertEquals("image/bmp", ThumbnailEncodingContract.detectMimeType(bmp))
    assertTrue(ThumbnailEncodingContract.hasSignature(webp, null))
    assertTrue(ThumbnailEncodingContract.isComplete(webp, "image/webp"))
    assertTrue(ThumbnailPixelContract.isSupportedAdvertisedType("image/webp"))
    assertFalse(ThumbnailPixelContract.isSupportedAdvertisedType("image/gif"))

    val out = ByteArrayOutputStream()
    ThumbnailPipeProtocol.writeOkHeader(out, 32, 32, 128, 4096, "image/webp")
    val header = ThumbnailPipeProtocol.readValidatedHeader(
      input = ByteArrayInputStream(out.toByteArray()),
      expectedMimeType = null,
      requestedWidth = 100,
      requestedHeight = 100
    )
    assertEquals("image/webp", header.mimeType)
  }

  @Test
  fun detectsPngExifChunkSafely() {
    val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
    val iendChunk = byteArrayOf(0, 0, 0, 0, 0x49, 0x45, 0x4e, 0x44, 0xae.toByte(), 0x42, 0x60, 0x82.toByte())
    val exifChunk = byteArrayOf(0, 0, 0, 2, 'e'.code.toByte(), 'X'.code.toByte(), 'I'.code.toByte(), 'f'.code.toByte(), 0x4d, 0x4d, 0, 0, 0, 0)

    val plainPng = pngHeader + iendChunk
    val exifPng = pngHeader + exifChunk + iendChunk

    assertFalse(ThumbnailEncodingContract.pngHasExifChunk(plainPng))
    assertTrue(ThumbnailEncodingContract.pngHasExifChunk(exifPng))
    assertTrue(ThumbnailEncodingContract.hasSignature(plainPng, "image/png"))
    assertTrue(ThumbnailEncodingContract.isComplete(plainPng, "image/png"))
  }

  @Test
  fun pipeProtocolRoundTripsValidHeader() {
    val out = ByteArrayOutputStream()
    ThumbnailPipeProtocol.writeOkHeader(out, 64, 32, 256, 8192, "image/png")

    val header = ThumbnailPipeProtocol.readValidatedHeader(
      input = ByteArrayInputStream(out.toByteArray()),
      expectedMimeType = "image/png",
      requestedWidth = 100,
      requestedHeight = 100
    )

    assertEquals(64, header.width)
    assertEquals(32, header.height)
    assertEquals(256, header.rowBytes)
    assertEquals(8192, header.byteCount)
    assertEquals("image/png", header.mimeType)
  }

  @Test(expected = IOException::class)
  fun pipeProtocolRejectsErrorFrame() {
    val out = ByteArrayOutputStream()
    ThumbnailPipeProtocol.writeError(out)

    ThumbnailPipeProtocol.readValidatedHeader(
      input = ByteArrayInputStream(out.toByteArray()),
      expectedMimeType = "image/jpeg",
      requestedWidth = 100,
      requestedHeight = 100
    )
  }

  @Test(expected = IOException::class)
  fun pipeProtocolRejectsMimeMismatch() {
    val out = ByteArrayOutputStream()
    ThumbnailPipeProtocol.writeOkHeader(out, 16, 16, 64, 1024, "image/png")

    ThumbnailPipeProtocol.readValidatedHeader(
      input = ByteArrayInputStream(out.toByteArray()),
      expectedMimeType = "image/jpeg",
      requestedWidth = 100,
      requestedHeight = 100
    )
  }
}
