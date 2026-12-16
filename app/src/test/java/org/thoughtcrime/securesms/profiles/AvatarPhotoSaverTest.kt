/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.profiles

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.util.MediaUtil
import java.io.ByteArrayInputStream

class AvatarPhotoSaverTest {

  @Test
  fun detectImageMimeType_identifiesJpeg() {
    val jpegHeader = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
    assertEquals(MediaUtil.IMAGE_JPEG, AvatarPhotoSaver.detectImageMimeType(jpegHeader))
  }

  @Test
  fun detectImageMimeType_identifiesPng() {
    val pngHeader = byteArrayOf(
      0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00
    )
    assertEquals(MediaUtil.IMAGE_PNG, AvatarPhotoSaver.detectImageMimeType(pngHeader))
  }

  @Test
  fun detectImageMimeType_identifiesWebp() {
    val webpHeader = "RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.US_ASCII)
    assertEquals(MediaUtil.IMAGE_WEBP, AvatarPhotoSaver.detectImageMimeType(webpHeader))
  }

  @Test
  fun detectImageMimeType_identifiesGif() {
    val gif89a = "GIF89a\u0001\u0000".toByteArray(Charsets.US_ASCII)
    val gif87a = "GIF87a\u0001\u0000".toByteArray(Charsets.US_ASCII)
    assertEquals(MediaUtil.IMAGE_GIF, AvatarPhotoSaver.detectImageMimeType(gif89a))
    assertEquals(MediaUtil.IMAGE_GIF, AvatarPhotoSaver.detectImageMimeType(gif87a))
  }

  @Test
  fun detectImageMimeType_defaultsToJpegForUnknownBytes() {
    assertEquals(MediaUtil.IMAGE_JPEG, AvatarPhotoSaver.detectImageMimeType(byteArrayOf(0x01, 0x02)))
    assertEquals(MediaUtil.IMAGE_JPEG, AvatarPhotoSaver.detectImageMimeType(ByteArray(0)))
  }

  @Test
  fun buildFileName_usesNeutralPrefixAndExpectedExtension() {
    val timestamp = 1_700_000_000_123L
    val jpg = AvatarPhotoSaver.buildFileName(MediaUtil.IMAGE_JPEG, timestamp)
    val png = AvatarPhotoSaver.buildFileName(MediaUtil.IMAGE_PNG, timestamp)
    val webp = AvatarPhotoSaver.buildFileName(MediaUtil.IMAGE_WEBP, timestamp)
    val gif = AvatarPhotoSaver.buildFileName(MediaUtil.IMAGE_GIF, timestamp)

    assertTrue(jpg.startsWith("collie-avatar-") && jpg.endsWith(".jpg"))
    assertTrue(png.startsWith("collie-avatar-") && png.endsWith(".png"))
    assertTrue(webp.startsWith("collie-avatar-") && webp.endsWith(".webp"))
    assertTrue(gif.startsWith("collie-avatar-") && gif.endsWith(".gif"))
  }

  @Test
  fun readBoundedBytes_returnsBytesWithinLimit() {
    val payload = byteArrayOf(1, 2, 3, 4, 5)
    val result = AvatarPhotoSaver.readBoundedBytes(ByteArrayInputStream(payload), maxBytes = 5L)
    assertArrayEquals(payload, result)
  }

  @Test
  fun readBoundedBytes_returnsNullWhenEmptyOrOverLimit() {
    assertNull(AvatarPhotoSaver.readBoundedBytes(ByteArrayInputStream(ByteArray(0)), maxBytes = 10L))
    assertNull(AvatarPhotoSaver.readBoundedBytes(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)), maxBytes = 3L))
  }
}
