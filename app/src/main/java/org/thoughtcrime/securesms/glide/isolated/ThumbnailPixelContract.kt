/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.glide.isolated

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Host-side validation rules for the worker's untrusted raw-pixel reply. */
internal object ThumbnailPixelContract {
  const val MAX_OUTPUT_PIXELS = 512 * 1024L
  const val MAX_TARGET_DIMENSION = 2048

  val supportedMimeTypes = setOf(
    "image/jpeg",
    "image/png",
    "image/webp",
    "image/gif",
    "image/bmp"
  )

  private val v2StillThumbnailMimeTypes = setOf(
    "image/jpeg",
    "image/png",
    "image/webp",
    "image/bmp"
  )

  fun isSupportedAdvertisedType(mimeType: String?): Boolean {
    val normalized = ThumbnailEncodingContract.normalizeMimeType(mimeType) ?: return false
    return normalized in v2StillThumbnailMimeTypes
  }

  fun isValid(
    width: Int,
    height: Int,
    rowBytes: Int,
    byteCount: Int,
    mimeType: String?,
    requestedWidth: Int,
    requestedHeight: Int
  ): Boolean {
    if (requestedWidth !in 1..MAX_TARGET_DIMENSION || requestedHeight !in 1..MAX_TARGET_DIMENSION) {
      return false
    }
    val normalizedMime = ThumbnailEncodingContract.normalizeMimeType(mimeType) ?: return false
    val pixelCount = width.toLong() * height.toLong()
    return width > 0 && height > 0 &&
      width <= requestedWidth && height <= requestedHeight &&
      pixelCount <= MAX_OUTPUT_PIXELS &&
      rowBytes.toLong() == width.toLong() * 4L &&
      byteCount.toLong() == pixelCount * 4L &&
      normalizedMime in supportedMimeTypes
  }
}

internal object ThumbnailEncodingContract {
  private val jpegSignature = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())
  private val pngSignature = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
  private val pngEnd = byteArrayOf(0, 0, 0, 0, 0x49, 0x45, 0x4e, 0x44.toByte(), 0xae.toByte(), 0x42, 0x60, 0x82.toByte())

  fun normalizeMimeType(mimeType: String?): String? = when (mimeType?.lowercase()) {
    "image/jpeg", "image/jpg" -> "image/jpeg"
    "image/png" -> "image/png"
    "image/webp" -> "image/webp"
    "image/gif" -> "image/gif"
    "image/bmp", "image/x-ms-bmp" -> "image/bmp"
    else -> null
  }

  fun detectMimeType(bytes: ByteArray): String? {
    if (bytes.size >= jpegSignature.size && jpegSignature.indices.all { i -> bytes[i] == jpegSignature[i] }) {
      return "image/jpeg"
    }
    if (bytes.size >= pngSignature.size && pngSignature.indices.all { i -> bytes[i] == pngSignature[i] }) {
      return "image/png"
    }
    if (bytes.size >= 12 &&
      bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
      bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
      bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
      bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
    ) {
      return "image/webp"
    }
    if (bytes.size >= 6 &&
      bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() &&
      bytes[3] == '8'.code.toByte() && (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
      bytes[5] == 'a'.code.toByte()
    ) {
      return "image/gif"
    }
    if (bytes.size >= 2 && bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte()) {
      return "image/bmp"
    }
    return null
  }

  fun hasSignature(bytes: ByteArray, mimeType: String?): Boolean {
    val detected = detectMimeType(bytes) ?: return false
    if (mimeType == null) return true
    val expected = normalizeMimeType(mimeType) ?: return false
    return detected == expected
  }

  fun isComplete(bytes: ByteArray, mimeType: String?): Boolean {
    val normalized = normalizeMimeType(mimeType) ?: return false
    return when (normalized) {
      "image/jpeg" -> bytes.size >= 4 && bytes[bytes.lastIndex - 1] == 0xff.toByte() && bytes.last() == 0xd9.toByte()
      "image/png" -> bytes.size >= pngEnd.size && pngEnd.indices.all { i -> bytes[bytes.size - pngEnd.size + i] == pngEnd[i] }
      "image/webp" -> bytes.size >= 12
      "image/gif" -> bytes.size >= 7 && bytes.last() == 0x3b.toByte()
      "image/bmp" -> bytes.size >= 14
      "image/heif", "image/avif" -> bytes.size >= 12
      else -> false
    }
  }

  /**
   * Bounded PNG chunk header walk to detect whether an `eXIf` chunk is present.
   * Returns true on malformed chunk lengths so the caller falls back safely.
   */
  fun pngHasExifChunk(bytes: ByteArray): Boolean {
    if (!hasSignature(bytes, "image/png")) return false
    var offset = 8
    var chunksVisited = 0
    while (offset + 12 <= bytes.size && chunksVisited < 1024) {
      chunksVisited++
      val length = ((bytes[offset].toInt() and 0xff) shl 24) or
        ((bytes[offset + 1].toInt() and 0xff) shl 16) or
        ((bytes[offset + 2].toInt() and 0xff) shl 8) or
        (bytes[offset + 3].toInt() and 0xff)
      if (length < 0) return true
      val isExif = bytes[offset + 4] == 'e'.code.toByte() &&
        bytes[offset + 5] == 'X'.code.toByte() &&
        bytes[offset + 6] == 'I'.code.toByte() &&
        bytes[offset + 7] == 'f'.code.toByte()
      if (isExif) return true
      val isIend = bytes[offset + 4] == 'I'.code.toByte() &&
        bytes[offset + 5] == 'E'.code.toByte() &&
        bytes[offset + 6] == 'N'.code.toByte() &&
        bytes[offset + 7] == 'D'.code.toByte()
      if (isIend) return false
      val next = offset.toLong() + 12L + length.toLong()
      if (next > bytes.size.toLong() || next <= offset.toLong()) return true
      offset = next.toInt()
    }
    return false
  }
}

/**
 * Framed binary wire protocol carried over the host-created output pipe.
 * Header: 4-byte magic ("CIT1"), 1-byte status (0 = OK, 1 = ERROR).
 * On OK: width (int32), height (int32), rowBytes (int32), byteCount (int32),
 * mimeCode (uint8), followed by exact [byteCount] bytes of big-endian ARGB_8888 pixels and EOF.
 */
internal object ThumbnailPipeProtocol {
  private const val MAGIC = 0x43495431 // "CIT1"
  private const val STATUS_OK = 0
  private const val STATUS_REJECTED = 1
  private const val STATUS_INTERNAL_ERROR = 2
  private const val MIME_JPEG = 1
  private const val MIME_PNG = 2
  private const val MIME_WEBP = 3
  private const val MIME_GIF = 4
  private const val MIME_BMP = 5
  private const val MIME_HEIF = 6
  private const val MIME_AVIF = 7

  class TerminalDecodeRejectionException(message: String) : IOException(message)

  data class FrameHeader(
    val width: Int,
    val height: Int,
    val rowBytes: Int,
    val byteCount: Int,
    val mimeType: String
  )

  fun mimeToCode(mimeType: String?): Int = when (ThumbnailEncodingContract.normalizeMimeType(mimeType)) {
    "image/jpeg" -> MIME_JPEG
    "image/png" -> MIME_PNG
    "image/webp" -> MIME_WEBP
    "image/gif" -> MIME_GIF
    "image/bmp" -> MIME_BMP
    "image/heif" -> MIME_HEIF
    "image/avif" -> MIME_AVIF
    else -> throw IllegalArgumentException("Unsupported mime type")
  }

  fun codeToMime(code: Int): String? = when (code) {
    MIME_JPEG -> "image/jpeg"
    MIME_PNG -> "image/png"
    MIME_WEBP -> "image/webp"
    MIME_GIF -> "image/gif"
    MIME_BMP -> "image/bmp"
    MIME_HEIF -> "image/heif"
    MIME_AVIF -> "image/avif"
    else -> null
  }

  @Throws(IOException::class)
  fun writeError(output: OutputStream, terminalRejection: Boolean = true) {
    val data = DataOutputStream(output)
    data.writeInt(MAGIC)
    data.writeByte(if (terminalRejection) STATUS_REJECTED else STATUS_INTERNAL_ERROR)
    data.flush()
  }

  @Throws(IOException::class)
  fun writeOkHeader(
    output: OutputStream,
    width: Int,
    height: Int,
    rowBytes: Int,
    byteCount: Int,
    mimeType: String
  ) {
    val data = DataOutputStream(output)
    data.writeInt(MAGIC)
    data.writeByte(STATUS_OK)
    data.writeInt(width)
    data.writeInt(height)
    data.writeInt(rowBytes)
    data.writeInt(byteCount)
    data.writeByte(mimeToCode(mimeType))
    data.flush()
  }

  @Throws(IOException::class)
  fun readValidatedHeader(
    input: InputStream,
    expectedMimeType: String?,
    requestedWidth: Int,
    requestedHeight: Int
  ): FrameHeader {
    val data = DataInputStream(input)
    val magic = data.readInt()
    if (magic != MAGIC) {
      throw IOException("Isolated thumbnail worker returned invalid frame magic")
    }
    val status = data.readUnsignedByte()
    if (status == STATUS_REJECTED) {
      throw TerminalDecodeRejectionException("Isolated thumbnail worker rejected invalid image")
    }
    if (status == STATUS_INTERNAL_ERROR) {
      throw IOException("Isolated thumbnail worker encountered a transient error")
    }
    if (status != STATUS_OK) {
      throw IOException("Isolated thumbnail worker returned unknown status: $status")
    }
    val width = data.readInt()
    val height = data.readInt()
    val rowBytes = data.readInt()
    val byteCount = data.readInt()
    val mimeType = codeToMime(data.readUnsignedByte())
    val expectedNormalized = if (expectedMimeType != null) {
      ThumbnailEncodingContract.normalizeMimeType(expectedMimeType)
        ?: throw IOException("Unsupported expected thumbnail MIME type")
    } else {
      null
    }
    if (mimeType == null ||
      (expectedNormalized != null && mimeType != expectedNormalized) ||
      !ThumbnailPixelContract.isValid(
        width,
        height,
        rowBytes,
        byteCount,
        mimeType,
        requestedWidth,
        requestedHeight
      )
    ) {
      throw IOException("Isolated thumbnail worker returned invalid pixel metadata")
    }
    return FrameHeader(width, height, rowBytes, byteCount, mimeType)
  }
}
