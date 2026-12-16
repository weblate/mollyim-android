/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.logsubmit.howl

import org.signal.libsignal.protocol.InvalidKeyException as LibSignalInvalidKeyException
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import org.signal.libsignal.protocol.ecc.ECPublicKey
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin/JVM implementation of standard C2SP `age-encryption.org/v1` X25519 encryption and
 * decryption using `libsignal`'s native Curve25519/X25519 and JCA HMAC-SHA256 + ChaCha20-Poly1305.
 */
object AgeX25519 {
  private const val VERSION_LINE = "age-encryption.org/v1"
  private const val X25519_STANZA_PREFIX = "-> X25519 "
  private const val X25519_INFO = "age-encryption.org/v1/X25519"
  private const val HEADER_MAC_INFO = "header"
  private const val PAYLOAD_KEY_INFO = "payload"
  private const val FOOTER_PREFIX = "---"
  private const val KEY_BYTES = 32
  private const val FILE_KEY_BYTES = 16
  private const val STREAM_NONCE_BYTES = 16
  private const val AEAD_NONCE_BYTES = 12
  private const val POLY1305_TAG_BYTES = 16
  private const val CHUNK_SIZE = 64 * 1024
  private const val MAX_HEADER_BYTES = 64 * 1024
  private const val CURVE25519_PREFIX: Byte = 0x05
  private val X25519_BASEPOINT = ByteArray(KEY_BYTES).apply { this[0] = 9 }

  private val X25519_PRIME = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))

  // Canonical small-order Curve25519 u-coordinates (matches libsodium / RFC 7748 validation).
  private val SMALL_ORDER_COORDINATES = setOf(
    BigInteger.ZERO,
    BigInteger.ONE,
    X25519_PRIME.subtract(BigInteger.ONE),
    BigInteger("325606250916557431795983626356110631294008115727848805560023387167927233504"),
    BigInteger("39382357235489614581723060781553021112529911719440698176882885853963445705823")
  )

  private val BASE64_ENCODER = Base64.getEncoder().withoutPadding()
  private val BASE64_DECODER = Base64.getDecoder()

  /**
   * Validates that [recipientBech32] is a syntactically valid age v1 X25519 Bech32 recipient
   * whose decoded public key is a canonical, non-small-order X25519 u-coordinate.
   */
  @JvmStatic
  fun validateRecipient(recipientBech32: String): ByteArray {
    val raw = AgeBech32.decodeRecipient(recipientBech32)
    requireValidX25519PublicKey(raw)
    return raw
  }

  /**
   * Seals [plaintext] to a single age v1 X25519 [recipientBech32].
   */
  @JvmStatic
  @JvmOverloads
  @Throws(IOException::class)
  fun seal(
    recipientBech32: String,
    plaintext: ByteArray,
    maxCiphertextBytes: Long = HowlDebugLogContract.MAX_UPLOAD_BYTES.toLong(),
    random: SecureRandom = SecureRandom(),
    isCancelled: () -> Boolean = { false }
  ): ByteArray {
    val out = ByteArrayOutputStream()
    sealStream(
      recipientBech32 = recipientBech32,
      input = ByteArrayInputStream(plaintext),
      output = out,
      maxCiphertextBytes = maxCiphertextBytes,
      random = random,
      isCancelled = isCancelled
    )
    return out.toByteArray()
  }

  /**
   * Streams [input] into standard age v1 X25519 ciphertext written to [output], aborting with
   * [HowlUploadException] (`PAYLOAD_TOO_LARGE`) before exceeding [maxCiphertextBytes].
   */
  @JvmStatic
  @JvmOverloads
  @Throws(IOException::class)
  fun sealStream(
    recipientBech32: String,
    input: InputStream,
    output: OutputStream,
    maxCiphertextBytes: Long = HowlDebugLogContract.MAX_UPLOAD_BYTES.toLong(),
    random: SecureRandom = SecureRandom(),
    isCancelled: () -> Boolean = { false }
  ): Long {
    require(maxCiphertextBytes > 0L) { "maxCiphertextBytes must be positive" }
    val recipientPublicKey = validateRecipient(recipientBech32)
    var sharedSecret: ByteArray? = null
    val fileKey = ByteArray(FILE_KEY_BYTES)
    val payloadNonce = ByteArray(STREAM_NONCE_BYTES)

    return try {
      val ephemeralPair = ECKeyPair.generate()
      val ephemeralPublicKey = extractRawPublicKey(ephemeralPair.publicKey)
      sharedSecret = computeSharedSecret(ephemeralPair.privateKey, recipientPublicKey)
      random.nextBytes(fileKey)
      random.nextBytes(payloadNonce)

      sealStreamWithMaterial(
        recipientPublicKey = recipientPublicKey,
        ephemeralPublicKey = ephemeralPublicKey,
        sharedSecret = sharedSecret,
        fileKey = fileKey,
        payloadNonce = payloadNonce,
        input = input,
        output = output,
        maxCiphertextBytes = maxCiphertextBytes,
        isCancelled = isCancelled
      )
    } catch (e: GeneralSecurityException) {
      throw IOException("Age X25519 sealing failed", e)
    } catch (e: LibSignalInvalidKeyException) {
      throw IOException("Age X25519 key agreement failed", e)
    } finally {
      sharedSecret?.fill(0)
      fileKey.fill(0)
      payloadNonce.fill(0)
    }
  }

  /**
   * Deterministic test seam that supplies the ephemeral X25519 keypair, file key, and STREAM nonce
   * while exercising the exact production header, MAC, KDF, and STREAM AEAD framing.
   */
  @Throws(IOException::class)
  internal fun sealDeterministicForTest(
    recipientBech32: String,
    ephemeralSecretKey: ByteArray,
    fileKey: ByteArray,
    payloadNonce: ByteArray,
    plaintext: ByteArray,
    maxCiphertextBytes: Long = HowlDebugLogContract.MAX_UPLOAD_BYTES.toLong()
  ): ByteArray {
    require(ephemeralSecretKey.size == KEY_BYTES) { "ephemeralSecretKey must be 32 bytes" }
    require(fileKey.size == FILE_KEY_BYTES) { "fileKey must be 16 bytes" }
    require(payloadNonce.size == STREAM_NONCE_BYTES) { "payloadNonce must be 16 bytes" }

    val recipientPublicKey = validateRecipient(recipientBech32)
    var sharedSecret: ByteArray? = null
    val fileKeyCopy = fileKey.copyOf()
    val payloadNonceCopy = payloadNonce.copyOf()
    val out = ByteArrayOutputStream()

    return try {
      val ephemeralPrivate = ECPrivateKey(ephemeralSecretKey)
      val ephemeralPublicKey = computeSharedSecret(ephemeralPrivate, X25519_BASEPOINT)
      sharedSecret = computeSharedSecret(ephemeralPrivate, recipientPublicKey)

      sealStreamWithMaterial(
        recipientPublicKey = recipientPublicKey,
        ephemeralPublicKey = ephemeralPublicKey,
        sharedSecret = sharedSecret,
        fileKey = fileKeyCopy,
        payloadNonce = payloadNonceCopy,
        input = ByteArrayInputStream(plaintext),
        output = out,
        maxCiphertextBytes = maxCiphertextBytes,
        isCancelled = { false }
      )
      out.toByteArray()
    } catch (e: GeneralSecurityException) {
      throw IOException("Age X25519 sealing failed", e)
    } catch (e: LibSignalInvalidKeyException) {
      throw IOException("Age X25519 key agreement failed", e)
    } finally {
      sharedSecret?.fill(0)
      fileKeyCopy.fill(0)
      payloadNonceCopy.fill(0)
    }
  }

  /**
   * Decrypts a standard age v1 X25519 [ciphertext] using the Bech32 [identityBech32]
   * (`AGE-SECRET-KEY-1...`), verifying header MAC and all STREAM chunk authentication tags.
   */
  @Throws(IOException::class)
  internal fun decrypt(identityBech32: String, ciphertext: ByteArray): ByteArray {
    val secretKeyRaw = AgeBech32.decodeIdentity(identityBech32)
    var unwrappedFileKey: ByteArray? = null
    var macKey: ByteArray? = null
    var payloadKey: ByteArray? = null

    return try {
      val identityPrivate = ECPrivateKey(secretKeyRaw)
      val recipientPublicKey = computeSharedSecret(identityPrivate, X25519_BASEPOINT)
      requireValidX25519PublicKey(recipientPublicKey)

      val parsedHeader = parseHeader(ciphertext)
      var fileKey: ByteArray? = null
      for (stanza in parsedHeader.x25519Stanzas) {
        val ephemeralPublicKey = stanza.ephemeralPublicKey
        if (!isValidX25519PublicKey(ephemeralPublicKey)) continue
        val sharedSecret = try {
          computeSharedSecret(identityPrivate, ephemeralPublicKey)
        } catch (_: Exception) {
          continue
        }
        val wrapKey = deriveWrapKey(sharedSecret, ephemeralPublicKey, recipientPublicKey)
        try {
          val candidate = chacha20Poly1305Open(
            key = wrapKey,
            nonce = ByteArray(AEAD_NONCE_BYTES),
            ciphertextWithTag = stanza.wrappedFileKey
          )
          if (candidate.size == FILE_KEY_BYTES) {
            fileKey = candidate
            break
          }
        } catch (_: GeneralSecurityException) {
          // Stanza is not for this identity.
        } finally {
          sharedSecret.fill(0)
          wrapKey.fill(0)
        }
      }

      unwrappedFileKey = fileKey ?: throw IOException("No matching X25519 recipient stanza")
      macKey = hkdfSha256(
        ikm = unwrappedFileKey,
        salt = ByteArray(0),
        info = HEADER_MAC_INFO.toByteArray(StandardCharsets.US_ASCII),
        length = KEY_BYTES
      )

      val expectedMac = hmacSha256(macKey, parsedHeader.headerWithoutMac)
      if (!MessageDigest.isEqual(expectedMac, parsedHeader.headerMac)) {
        throw IOException("Invalid age header MAC")
      }

      val payloadStart = parsedHeader.payloadOffset
      if (ciphertext.size - payloadStart < STREAM_NONCE_BYTES + POLY1305_TAG_BYTES) {
        throw IOException("Truncated age STREAM payload")
      }

      val payloadNonce = ciphertext.copyOfRange(payloadStart, payloadStart + STREAM_NONCE_BYTES)
      payloadKey = hkdfSha256(
        ikm = unwrappedFileKey,
        salt = payloadNonce,
        info = PAYLOAD_KEY_INFO.toByteArray(StandardCharsets.US_ASCII),
        length = KEY_BYTES
      )

      val plaintext = ByteArrayOutputStream()
      val encryptedChunkMax = CHUNK_SIZE + POLY1305_TAG_BYTES
      var offset = payloadStart + STREAM_NONCE_BYTES
      var chunkIndex = 0L
      var sawFinalChunk = false

      while (offset < ciphertext.size) {
        val remaining = ciphertext.size - offset
        val isLastRemaining = remaining <= encryptedChunkMax
        val chunkLen = minOf(remaining, encryptedChunkMax)
        val chunk = ciphertext.copyOfRange(offset, offset + chunkLen)

        if (isLastRemaining) {
          // Try final chunk first; per age STREAM spec, final chunk must not be empty unless chunkIndex == 0.
          val decrypted = try {
            chacha20Poly1305Open(payloadKey, streamNonce(chunkIndex, isFinal = true), chunk)
          } catch (e: GeneralSecurityException) {
            throw IOException("Failed to authenticate final age STREAM chunk", e)
          }
          if (chunkIndex > 0L && decrypted.isEmpty()) {
            throw IOException("Empty final chunk is illegal for non-empty age payload")
          }
          plaintext.write(decrypted)
          sawFinalChunk = true
          offset += chunkLen
        } else {
          val decrypted = try {
            chacha20Poly1305Open(payloadKey, streamNonce(chunkIndex, isFinal = false), chunk)
          } catch (e: GeneralSecurityException) {
            throw IOException("Failed to authenticate age STREAM chunk", e)
          }
          if (decrypted.size != CHUNK_SIZE) {
            throw IOException("Invalid non-final age STREAM chunk length")
          }
          plaintext.write(decrypted)
          offset += chunkLen
          chunkIndex++
        }
      }

      if (!sawFinalChunk) {
        throw IOException("Missing final age STREAM chunk")
      }
      plaintext.toByteArray()
    } catch (e: GeneralSecurityException) {
      throw IOException("Age X25519 decryption failed", e)
    } catch (e: LibSignalInvalidKeyException) {
      throw IOException("Age X25519 key agreement failed", e)
    } finally {
      secretKeyRaw.fill(0)
      unwrappedFileKey?.fill(0)
      macKey?.fill(0)
      payloadKey?.fill(0)
    }
  }

  private fun sealStreamWithMaterial(
    recipientPublicKey: ByteArray,
    ephemeralPublicKey: ByteArray,
    sharedSecret: ByteArray,
    fileKey: ByteArray,
    payloadNonce: ByteArray,
    input: InputStream,
    output: OutputStream,
    maxCiphertextBytes: Long,
    isCancelled: () -> Boolean
  ): Long {
    val wrapKey = deriveWrapKey(sharedSecret, ephemeralPublicKey, recipientPublicKey)
    val macKey = hkdfSha256(
      ikm = fileKey,
      salt = ByteArray(0),
      info = HEADER_MAC_INFO.toByteArray(StandardCharsets.US_ASCII),
      length = KEY_BYTES
    )
    val payloadKey = hkdfSha256(
      ikm = fileKey,
      salt = payloadNonce,
      info = PAYLOAD_KEY_INFO.toByteArray(StandardCharsets.US_ASCII),
      length = KEY_BYTES
    )
    val buffer = ByteArray(CHUNK_SIZE)

    try {
      fun checkNotCancelled() {
        if (isCancelled() || Thread.currentThread().isInterrupted()) {
          throw HowlUploadException(
            error = HowlUploadError.CANCELLED,
            message = "Howl debug log sealing was cancelled"
          )
        }
      }

      checkNotCancelled()

      val wrappedFileKey = chacha20Poly1305Seal(
        key = wrapKey,
        nonce = ByteArray(AEAD_NONCE_BYTES),
        plaintext = fileKey,
        offset = 0,
        length = fileKey.size
      )

      val headerPrefixText = buildString {
        append(VERSION_LINE).append('\n')
        append(X25519_STANZA_PREFIX).append(BASE64_ENCODER.encodeToString(ephemeralPublicKey)).append('\n')
        append(BASE64_ENCODER.encodeToString(wrappedFileKey)).append('\n')
        append(FOOTER_PREFIX)
      }
      val headerPrefixBytes = headerPrefixText.toByteArray(StandardCharsets.US_ASCII)
      val headerMac = hmacSha256(macKey, headerPrefixBytes)
      val headerSuffixBytes = (" " + BASE64_ENCODER.encodeToString(headerMac) + "\n").toByteArray(StandardCharsets.US_ASCII)

      var totalWritten = 0L
      fun writeChecked(bytes: ByteArray) {
        totalWritten += bytes.size.toLong()
        if (totalWritten > maxCiphertextBytes) {
          throw HowlUploadException(
            error = HowlUploadError.PAYLOAD_TOO_LARGE,
            message = "Sealed debug log exceeds maximum upload size of $maxCiphertextBytes bytes"
          )
        }
        output.write(bytes)
      }

      writeChecked(headerPrefixBytes)
      writeChecked(headerSuffixBytes)
      writeChecked(payloadNonce)

      // 1-byte lookahead guarantees exact STREAM final-flag signaling without trailing empty chunks.
      var pendingByte = input.read()
      var chunkIndex = 0L

      if (pendingByte == -1) {
        checkNotCancelled()
        val emptyFinal = chacha20Poly1305Seal(
          key = payloadKey,
          nonce = streamNonce(0L, isFinal = true),
          plaintext = buffer,
          offset = 0,
          length = 0
        )
        writeChecked(emptyFinal)
        return totalWritten
      }

      while (true) {
        checkNotCancelled()
        buffer[0] = pendingByte.toByte()
        var filled = 1
        while (filled < CHUNK_SIZE) {
          val read = input.read(buffer, filled, CHUNK_SIZE - filled)
          if (read == -1) break
          filled += read
        }

        val nextByte = if (filled == CHUNK_SIZE) input.read() else -1
        val isFinal = (nextByte == -1)
        val encryptedChunk = chacha20Poly1305Seal(
          key = payloadKey,
          nonce = streamNonce(chunkIndex, isFinal = isFinal),
          plaintext = buffer,
          offset = 0,
          length = filled
        )
        writeChecked(encryptedChunk)

        if (isFinal) break
        pendingByte = nextByte
        chunkIndex++
      }

      return totalWritten
    } finally {
      buffer.fill(0)
      wrapKey.fill(0)
      macKey.fill(0)
      payloadKey.fill(0)
    }
  }

  private data class X25519Stanza(
    val ephemeralPublicKey: ByteArray,
    val wrappedFileKey: ByteArray
  )

  private data class ParsedHeader(
    val x25519Stanzas: List<X25519Stanza>,
    val headerWithoutMac: ByteArray,
    val headerMac: ByteArray,
    val payloadOffset: Int
  )

  private fun parseHeader(ciphertext: ByteArray): ParsedHeader {
    val lines = mutableListOf<String>()
    val lineStarts = mutableListOf<Int>()
    var pos = 0
    val limit = minOf(ciphertext.size, MAX_HEADER_BYTES)

    var footerLineIndex = -1
    var payloadOffset = -1
    while (pos < limit) {
      val newline = findNewline(ciphertext, pos, limit)
      if (newline < 0) break
      val line = String(ciphertext, pos, newline - pos, StandardCharsets.US_ASCII)
      lines.add(line)
      lineStarts.add(pos)
      if (line.startsWith("$FOOTER_PREFIX ")) {
        footerLineIndex = lines.lastIndex
        payloadOffset = newline + 1
        break
      }
      pos = newline + 1
    }

    if (footerLineIndex < 1 || lines[0] != VERSION_LINE) {
      throw IOException("Invalid age v1 header")
    }

    val footerLine = lines[footerLineIndex]
    val macBase64 = footerLine.removePrefix("$FOOTER_PREFIX ")
    val headerMac = decodeCanonicalBase64(macBase64)
    if (headerMac.size != KEY_BYTES) {
      throw IOException("Invalid age header MAC length")
    }
    val headerWithoutMacEnd = lineStarts[footerLineIndex] + FOOTER_PREFIX.length
    val headerWithoutMac = ciphertext.copyOfRange(0, headerWithoutMacEnd)

    val stanzas = mutableListOf<X25519Stanza>()
    var i = 1
    while (i < footerLineIndex) {
      val headerLine = lines[i]
      if (!headerLine.startsWith("-> ")) {
        throw IOException("Expected age stanza header")
      }
      val args = headerLine.substring(3).split(' ')
      if (args.isEmpty() || args.any { it.isEmpty() }) {
        throw IOException("Malformed age stanza arguments")
      }
      i++

      val bodyBuilder = StringBuilder()
      var sawShortLine = false
      while (i < footerLineIndex) {
        val bodyLine = lines[i]
        if (bodyLine.startsWith("-> ")) {
          throw IOException("Unterminated age stanza body")
        }
        if (bodyLine.length > 64) {
          throw IOException("Age stanza body line exceeds 64 chars")
        }
        bodyBuilder.append(bodyLine)
        i++
        if (bodyLine.length < 64) {
          sawShortLine = true
          break
        }
      }
      if (!sawShortLine) {
        throw IOException("Missing terminating short line in age stanza body")
      }

      val bodyBytes = decodeCanonicalBase64(bodyBuilder.toString())
      if (args[0] == "X25519") {
        if (args.size != 2) {
          throw IOException("Invalid X25519 stanza argument count")
        }
        val ephemeral = decodeCanonicalBase64(args[1])
        if (ephemeral.size != KEY_BYTES || bodyBytes.size != FILE_KEY_BYTES + POLY1305_TAG_BYTES) {
          throw IOException("Invalid X25519 stanza payload sizes")
        }
        stanzas.add(X25519Stanza(ephemeral, bodyBytes))
      }
    }

    if (stanzas.isEmpty()) {
      throw IOException("No X25519 recipient stanza found")
    }

    return ParsedHeader(
      x25519Stanzas = stanzas,
      headerWithoutMac = headerWithoutMac,
      headerMac = headerMac,
      payloadOffset = payloadOffset
    )
  }

  private fun findNewline(bytes: ByteArray, start: Int, endExclusive: Int): Int {
    for (i in start until endExclusive) {
      if (bytes[i] == '\n'.code.toByte()) return i
    }
    return -1
  }

  private fun decodeCanonicalBase64(encoded: String): ByteArray {
    if (encoded.contains('=') || encoded.any { it.isWhitespace() }) {
      throw IOException("Non-canonical Base64 in age header")
    }
    val decoded = try {
      BASE64_DECODER.decode(encoded)
    } catch (e: IllegalArgumentException) {
      throw IOException("Invalid Base64 in age header", e)
    }
    if (BASE64_ENCODER.encodeToString(decoded) != encoded) {
      throw IOException("Non-canonical Base64 encoding in age header")
    }
    return decoded
  }

  private fun extractRawPublicKey(publicKey: ECPublicKey): ByteArray {
    val serialized = publicKey.serialize()
    if (serialized.size != KEY_BYTES + 1 || serialized[0] != CURVE25519_PREFIX) {
      throw IOException("Unexpected Curve25519 public key serialization")
    }
    return serialized.copyOfRange(1, serialized.size)
  }

  private fun computeSharedSecret(privateKey: ECPrivateKey, peerPublicKeyRaw: ByteArray): ByteArray {
    requireValidX25519PublicKey(peerPublicKeyRaw)
    val serializedPeer = ByteArray(KEY_BYTES + 1)
    serializedPeer[0] = CURVE25519_PREFIX
    System.arraycopy(peerPublicKeyRaw, 0, serializedPeer, 1, KEY_BYTES)
    val shared = try {
      val peerKey = ECPublicKey(serializedPeer, 0, serializedPeer.size)
      privateKey.calculateAgreement(peerKey)
    } catch (e: LibSignalInvalidKeyException) {
      throw IOException("X25519 key agreement failed", e)
    }
    if (shared.size != KEY_BYTES || isAllZero(shared)) {
      shared.fill(0)
      throw IOException("X25519 key agreement produced an invalid all-zero shared secret")
    }
    return shared
  }

  private fun deriveWrapKey(
    sharedSecret: ByteArray,
    ephemeralPublicKey: ByteArray,
    recipientPublicKey: ByteArray
  ): ByteArray {
    val salt = ByteArray(KEY_BYTES * 2)
    System.arraycopy(ephemeralPublicKey, 0, salt, 0, KEY_BYTES)
    System.arraycopy(recipientPublicKey, 0, salt, KEY_BYTES, KEY_BYTES)
    return hkdfSha256(
      ikm = sharedSecret,
      salt = salt,
      info = X25519_INFO.toByteArray(StandardCharsets.US_ASCII),
      length = KEY_BYTES
    )
  }

  private fun streamNonce(chunkIndex: Long, isFinal: Boolean): ByteArray {
    require(chunkIndex >= 0L) { "Negative chunk index" }
    val nonce = ByteArray(AEAD_NONCE_BYTES)
    for (i in 0 until 8) {
      nonce[3 + i] = ((chunkIndex ushr (56 - i * 8)) and 0xFFL).toByte()
    }
    nonce[11] = if (isFinal) 0x01 else 0x00
    return nonce
  }

  private fun chacha20Poly1305Seal(
    key: ByteArray,
    nonce: ByteArray,
    plaintext: ByteArray,
    offset: Int,
    length: Int
  ): ByteArray {
    return try {
      val cipher = Cipher.getInstance("ChaCha20-Poly1305")
      cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
      if (length == 0) {
        cipher.doFinal()
      } else {
        cipher.doFinal(plaintext, offset, length)
      }
    } catch (e: GeneralSecurityException) {
      throw IOException("ChaCha20-Poly1305 encryption failed", e)
    }
  }

  private fun chacha20Poly1305Open(
    key: ByteArray,
    nonce: ByteArray,
    ciphertextWithTag: ByteArray
  ): ByteArray {
    val cipher = Cipher.getInstance("ChaCha20-Poly1305")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
    return cipher.doFinal(ciphertextWithTag)
  }

  private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
    val prk = hmacSha256(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
    var previous = ByteArray(0)
    try {
      val out = ByteArray(length)
      var offset = 0
      var counter = 1
      while (offset < length) {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(previous)
        mac.update(info)
        mac.update(counter.toByte())
        val next = mac.doFinal()
        previous.fill(0)
        previous = next
        val copyLen = minOf(previous.size, length - offset)
        System.arraycopy(previous, 0, out, offset, copyLen)
        offset += copyLen
        counter++
      }
      return out
    } catch (e: GeneralSecurityException) {
      throw IOException("HKDF-SHA256 derivation failed", e)
    } finally {
      prk.fill(0)
      previous.fill(0)
    }
  }

  private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    return try {
      val mac = Mac.getInstance("HmacSHA256")
      mac.init(SecretKeySpec(key, "HmacSHA256"))
      mac.doFinal(data)
    } catch (e: GeneralSecurityException) {
      throw IOException("HMAC-SHA256 computation failed", e)
    }
  }

  private fun isValidX25519PublicKey(raw: ByteArray): Boolean {
    if (raw.size != KEY_BYTES) return false
    val coordinate = BigInteger(1, raw.reversedArray())
    return coordinate < X25519_PRIME && coordinate !in SMALL_ORDER_COORDINATES
  }

  private fun requireValidX25519PublicKey(raw: ByteArray) {
    if (!isValidX25519PublicKey(raw)) {
      throw IllegalArgumentException("Invalid or small-order X25519 public key")
    }
  }

  private fun isAllZero(bytes: ByteArray): Boolean {
    var acc = 0
    for (b in bytes) {
      acc = acc or (b.toInt() and 0xFF)
    }
    return acc == 0
  }
}
