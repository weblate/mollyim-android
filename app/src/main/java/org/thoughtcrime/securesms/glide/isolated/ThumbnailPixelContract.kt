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
  private val supportedMimeTypes = setOf("image/jpeg", "image/png")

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
    val pixelCount = width.toLong() * height.toLong()
    return width > 0 && height > 0 &&
      width <= requestedWidth && height <= requestedHeight &&
      pixelCount <= MAX_OUTPUT_PIXELS &&
      rowBytes.toLong() == width.toLong() * 4L &&
      byteCount.toLong() == pixelCount * 4L &&
      mimeType in supportedMimeTypes
  }
}

internal object ThumbnailEncodingContract {
  private val jpegSignature = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())
  private val pngSignature = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
  private val pngEnd = byteArrayOf(0, 0, 0, 0, 0x49, 0x45, 0x4e, 0x44.toByte(), 0xae.toByte(), 0x42, 0x60, 0x82.toByte())

  fun hasSignature(bytes: ByteArray, mimeType: String?): Boolean {
    val signature = when (mimeType) {
      "image/jpeg" -> jpegSignature
      "image/png" -> pngSignature
      else -> return false
    }
    return bytes.size >= signature.size && signature.indices.all { i -> bytes[i] == signature[i] }
  }

  fun isComplete(bytes: ByteArray, mimeType: String?): Boolean = when (mimeType) {
    "image/jpeg" -> bytes.size >= 4 && bytes[bytes.lastIndex - 1] == 0xff.toByte() && bytes.last() == 0xd9.toByte()
    "image/png" -> bytes.size >= pngEnd.size && pngEnd.indices.all { i -> bytes[bytes.size - pngEnd.size + i] == pngEnd[i] }
    else -> false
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
 * mimeCode (uint8: 1 = JPEG, 2 = PNG), followed by exact [byteCount] bytes of
 * big-endian ARGB_8888 pixels and EOF.
 */
internal object ThumbnailPipeProtocol {
  private const val MAGIC = 0x43495431 // "CIT1"
  private const val STATUS_OK = 0
  private const val STATUS_ERROR = 1
  private const val MIME_JPEG = 1
  private const val MIME_PNG = 2

  data class FrameHeader(
    val width: Int,
    val height: Int,
    val rowBytes: Int,
    val byteCount: Int,
    val mimeType: String
  )

  fun mimeToCode(mimeType: String?): Int = when (mimeType) {
    "image/jpeg" -> MIME_JPEG
    "image/png" -> MIME_PNG
    else -> throw IllegalArgumentException("Unsupported mime type")
  }

  fun codeToMime(code: Int): String? = when (code) {
    MIME_JPEG -> "image/jpeg"
    MIME_PNG -> "image/png"
    else -> null
  }

  @Throws(IOException::class)
  fun writeError(output: OutputStream) {
    val data = DataOutputStream(output)
    data.writeInt(MAGIC)
    data.writeByte(STATUS_ERROR)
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

  class TerminalDecodeRejectionException(message: String) : IOException(message)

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
    if (status != STATUS_OK) {
      throw TerminalDecodeRejectionException("Isolated thumbnail worker rejected or failed to decode image")
    }
    val width = data.readInt()
    val height = data.readInt()
    val rowBytes = data.readInt()
    val byteCount = data.readInt()
    val mimeType = codeToMime(data.readUnsignedByte())
    if (mimeType == null || mimeType != expectedMimeType || !ThumbnailPixelContract.isValid(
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
