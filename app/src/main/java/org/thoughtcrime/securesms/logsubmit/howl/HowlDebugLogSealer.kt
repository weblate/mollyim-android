/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.logsubmit.howl

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Local gzip compression + standard age v1 X25519 sealing pipeline for Collie Howl debug logs.
 *
 * Enforces the contract ciphertext cap (default 5 MiB) strictly locally before any upload is
 * attempted.
 */
object HowlDebugLogSealer {

  /**
   * Writes scrubbed plain-text debug log bytes via [writePlainText], gzip-compresses them locally,
   * and seals the compressed payload with age v1 X25519 to [recipientBech32].
   *
   * Fails closed with [HowlUploadException] (`PAYLOAD_TOO_LARGE`) if the sealed ciphertext would
   * exceed [maxUploadBytes].
   */
  @JvmStatic
  @JvmOverloads
  @Throws(IOException::class)
  fun compressAndSeal(
    recipientBech32: String,
    maxUploadBytes: Int = HowlDebugLogContract.MAX_UPLOAD_BYTES,
    random: SecureRandom = SecureRandom(),
    writePlainText: PlainTextLogWriter
  ): ByteArray {
    require(maxUploadBytes > 0) { "maxUploadBytes must be positive" }
    AgeX25519.validateRecipient(recipientBech32)

    val gzippedBuffer = BoundedByteArrayOutputStream(maxUploadBytes)
    GZIPOutputStream(gzippedBuffer).use { gzip ->
      writePlainText.writeTo(gzip)
      gzip.finish()
    }
    val gzippedBytes = gzippedBuffer.toByteArray()

    return AgeX25519.seal(
      recipientBech32 = recipientBech32,
      plaintext = gzippedBytes,
      maxCiphertextBytes = maxUploadBytes.toLong(),
      random = random
    )
  }

  /**
   * Decrypts and gunzips a Howl ciphertext bundle using an age v1 identity (`AGE-SECRET-KEY-1...`).
   * Used for local round-trip verification in tests.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun decryptAndDecompress(identityBech32: String, ciphertext: ByteArray): ByteArray {
    val gzipped = AgeX25519.decrypt(identityBech32, ciphertext)
    GZIPInputStream(ByteArrayInputStream(gzipped)).use { gunzip ->
      return gunzip.readBytes()
    }
  }

  fun interface PlainTextLogWriter {
    @Throws(IOException::class)
    fun writeTo(outputStream: OutputStream)
  }

  private class BoundedByteArrayOutputStream(
    private val maxBytes: Int
  ) : ByteArrayOutputStream() {
    override fun write(b: Int) {
      if (count + 1 > maxBytes) {
        throw HowlUploadException(
          error = HowlUploadError.PAYLOAD_TOO_LARGE,
          message = "Compressed debug log exceeds maximum upload size of $maxBytes bytes"
        )
      }
      super.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
      if (len < 0 || off < 0 || off + len > b.size) {
        throw IndexOutOfBoundsException()
      }
      if (count.toLong() + len.toLong() > maxBytes.toLong()) {
        throw HowlUploadException(
          error = HowlUploadError.PAYLOAD_TOO_LARGE,
          message = "Compressed debug log exceeds maximum upload size of $maxBytes bytes"
        )
      }
      super.write(b, off, len)
    }
  }
}
