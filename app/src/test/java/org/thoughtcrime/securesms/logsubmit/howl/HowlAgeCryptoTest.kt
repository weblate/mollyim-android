/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.logsubmit.howl

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.rfc7748.X25519
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Test
import org.signal.libsignal.protocol.ecc.ECKeyPair
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream

class HowlAgeCryptoTest {

  private fun generateTestKeypair(): Pair<String, String> {
    val pair = try {
      ECKeyPair.generate()
    } catch (error: UnsatisfiedLinkError) {
      if (error.message?.contains("no signal_jni in java.library.path") != true) throw error
      assumeNoException("Host libsignal JNI is unavailable", error)
      throw error
    }
    val pubRaw = pair.publicKey.serialize().copyOfRange(1, 33)
    val secRaw = pair.privateKey.serialize()
    return AgeBech32.encodeRecipient(pubRaw) to AgeBech32.encodeIdentity(secRaw)
  }

  @Test
  fun `bech32 encodes and decodes recipients and identities and rejects malformed inputs`() {
    val rawKey = ByteArray(32) { (it * 7 + 3).toByte() }
    val recipient = AgeBech32.encodeRecipient(rawKey)
    assertTrue(recipient.startsWith("age1"))
    assertEquals(62, recipient.length)
    assertArrayEquals(rawKey, AgeBech32.decodeRecipient(recipient))

    val identity = AgeBech32.encodeIdentity(rawKey)
    assertTrue(identity.startsWith("AGE-SECRET-KEY-1"))
    assertEquals(74, identity.length)
    assertArrayEquals(rawKey, AgeBech32.decodeIdentity(identity))

    // Reject uppercase, mixed case, wrong HRP, bad checksum, wrong length, invalid characters.
    assertThrows(IllegalArgumentException::class.java) {
      AgeBech32.decodeRecipient(recipient.uppercase(java.util.Locale.US))
    }
    assertThrows(IllegalArgumentException::class.java) {
      AgeBech32.decodeRecipient("Age1" + recipient.substring(4))
    }
    assertThrows(IllegalArgumentException::class.java) {
      AgeBech32.decodeRecipient(identity)
    }
    assertThrows(IllegalArgumentException::class.java) {
      val corrupted = recipient.dropLast(1) + if (recipient.last() == 'q') 'p' else 'q'
      AgeBech32.decodeRecipient(corrupted)
    }
    assertThrows(IllegalArgumentException::class.java) {
      AgeBech32.decodeRecipient(AgeBech32.encode("age", ByteArray(31)))
    }
    assertThrows(IllegalArgumentException::class.java) {
      AgeBech32.decodeRecipient("")
    }
  }

  @Test
  fun `small-order and non-canonical X25519 recipient public keys are rejected`() {
    val smallOrderBase64 = listOf(
      "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
      "AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
      "7P///////////////////////////////////////38",
      "4Ot6fDtBuK4WVuP68Z/EatoJjeucMrH9hmIFFl9JuAA",
      "X5yVvKNQjCSx0LFVnIPvWwREXMRYHI6G2CJO3dCfEVc"
    )
    for (b64 in smallOrderBase64) {
      val raw = Base64.getDecoder().decode(b64)
      val recipient = AgeBech32.encodeRecipient(raw)
      assertThrows("Expected rejection for small-order key $b64", IllegalArgumentException::class.java) {
        AgeX25519.validateRecipient(recipient)
      }
    }

    // Non-canonical u-coordinate with top bit set (>= 2^255 - 19).
    val nonCanonical = ByteArray(32) { 0x11 }.also { it[31] = 0x80.toByte() }
    val nonCanonicalRecipient = AgeBech32.encodeRecipient(nonCanonical)
    assertThrows(IllegalArgumentException::class.java) {
      AgeX25519.validateRecipient(nonCanonicalRecipient)
    }
  }

  @Test
  fun `age v1 X25519 seal matches independent BouncyCastle reference decryption across chunk boundaries`() {
    val (recipient, identity) = generateTestKeypair()
    val secretRaw = AgeBech32.decodeIdentity(identity)

    val sizes = listOf(0, 1, 17, 65_535, 65_536, 65_537, 131_072, 131_073)
    for (size in sizes) {
      val plaintext = ByteArray(size) { ((it * 31 + 13) and 0xFF).toByte() }
      val ciphertext = AgeX25519.seal(recipient, plaintext)

      val headerText = String(ciphertext, 0, minOf(ciphertext.size, 256), StandardCharsets.US_ASCII)
      assertTrue("Missing age v1 banner for size=$size", headerText.startsWith("age-encryption.org/v1\n-> X25519 "))

      // Verify round-trip with our own decryptor.
      assertArrayEquals("AgeX25519 round-trip failed for size=$size", plaintext, AgeX25519.decrypt(identity, ciphertext))

      // Cross-verify against an independent BouncyCastle RFC 7748 + HKDF + ChaCha20-Poly1305 implementation.
      val independentPlaintext = independentBouncyCastleAgeDecrypt(secretRaw, ciphertext)
      assertArrayEquals("Independent BC decrypt failed for size=$size", plaintext, independentPlaintext)
    }
  }

  @Test
  fun `deterministic seal produces byte-exact repeatable age v1 ciphertext and normal seal randomizes keys`() {
    val (recipient, identity) = generateTestKeypair()
    val ephemeralSecret = ByteArray(32) { (it + 1).toByte() }
    val fileKey = ByteArray(16) { (it + 0x20).toByte() }
    val payloadNonce = ByteArray(16) { (it + 0x40).toByte() }
    val plaintext = "deterministic age v1 payload\n".toByteArray(StandardCharsets.UTF_8)

    val first = AgeX25519.sealDeterministicForTest(recipient, ephemeralSecret, fileKey, payloadNonce, plaintext)
    val second = AgeX25519.sealDeterministicForTest(recipient, ephemeralSecret, fileKey, payloadNonce, plaintext)
    assertArrayEquals(first, second)
    assertArrayEquals(plaintext, AgeX25519.decrypt(identity, first))
    assertArrayEquals(plaintext, independentBouncyCastleAgeDecrypt(AgeBech32.decodeIdentity(identity), first))

    val randomA = AgeX25519.seal(recipient, plaintext)
    val randomB = AgeX25519.seal(recipient, plaintext)
    assertFalse("Fresh seal calls must not produce identical ciphertext", randomA.contentEquals(randomB))
    assertArrayEquals(plaintext, AgeX25519.decrypt(identity, randomA))
    assertArrayEquals(plaintext, AgeX25519.decrypt(identity, randomB))
  }

  @Test
  fun `tampered header, MAC, payload, trailing bytes, and wrong identity all fail closed`() {
    val (recipient, identity) = generateTestKeypair()
    val (_, wrongIdentity) = generateTestKeypair()
    val plaintext = "sensitive scrubbed debug log".toByteArray(StandardCharsets.UTF_8)
    val ciphertext = AgeX25519.seal(recipient, plaintext)

    // Wrong identity.
    assertThrows(IOException::class.java) { AgeX25519.decrypt(wrongIdentity, ciphertext) }

    // Tamper header MAC byte.
    val macStart = String(ciphertext, StandardCharsets.US_ASCII).indexOf("--- ") + 4
    val tamperedMac = ciphertext.copyOf().also { it[macStart] = if (it[macStart] == 'A'.code.toByte()) 'B'.code.toByte() else 'A'.code.toByte() }
    assertThrows(IOException::class.java) { AgeX25519.decrypt(identity, tamperedMac) }

    // Tamper last payload authentication tag byte.
    val tamperedTag = ciphertext.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
    assertThrows(IOException::class.java) { AgeX25519.decrypt(identity, tamperedTag) }

    // Truncated payload.
    assertThrows(IOException::class.java) { AgeX25519.decrypt(identity, ciphertext.copyOf(ciphertext.size - 1)) }

    // Appended trailing garbage after final chunk.
    assertThrows(IOException::class.java) { AgeX25519.decrypt(identity, ciphertext + byteArrayOf(0x00)) }
  }

  @Test
  fun `HowlDebugLogSealer gzips locally, seals with age v1, and enforces ciphertext size cap`() {
    val (recipient, identity) = generateTestKeypair()
    val logContent = buildString {
      append("===== SYSINFO =====\n")
      repeat(500) { i ->
        append("2026-12-16 12:00:00.000 I Main: scrubbed log line #$i\n")
      }
    }
    val logBytes = logContent.toByteArray(StandardCharsets.UTF_8)

    val sealed = HowlDebugLogSealer.compressAndSeal(recipient) { out ->
      out.write(logBytes)
    }

    assertTrue("Repetitive text log should compress well below plaintext size", sealed.size < logBytes.size)
    assertFalse(
      "Sealed ciphertext must never contain plaintext log lines",
      String(sealed, StandardCharsets.ISO_8859_1).contains("scrubbed log line")
    )

    // Verify inner payload is valid gzip containing exact scrubbed log bytes.
    val decryptedGzip = AgeX25519.decrypt(identity, sealed)
    assertEquals(0x1f.toByte(), decryptedGzip[0])
    assertEquals(0x8b.toByte(), decryptedGzip[1])
    val gunzipped = GZIPInputStream(ByteArrayInputStream(decryptedGzip)).use { it.readBytes() }
    assertArrayEquals(logBytes, gunzipped)
    assertArrayEquals(logBytes, HowlDebugLogSealer.decryptAndDecompress(identity, sealed))

    // Enforce exact boundary: sealed.size passes, sealed.size - 1 fails with PAYLOAD_TOO_LARGE.
    val atLimit = HowlDebugLogSealer.compressAndSeal(recipient, maxUploadBytes = sealed.size) { out ->
      out.write(logBytes)
    }
    assertEquals(sealed.size, atLimit.size)

    val overLimit = assertThrows(HowlUploadException::class.java) {
      HowlDebugLogSealer.compressAndSeal(recipient, maxUploadBytes = sealed.size - 1) { out ->
        out.write(logBytes)
      }
    }
    assertEquals(HowlUploadError.PAYLOAD_TOO_LARGE, overLimit.error)

    // Verify 5 MiB contract cap rejects incompressible random bytes larger than 5 MiB locally.
    val incompressible = ByteArray(HowlDebugLogContract.MAX_UPLOAD_BYTES + 4096)
    SecureRandom().nextBytes(incompressible)
    val fiveMibOverflow = assertThrows(HowlUploadException::class.java) {
      HowlDebugLogSealer.compressAndSeal(recipient) { out ->
        out.write(incompressible)
      }
    }
    assertEquals(HowlUploadError.PAYLOAD_TOO_LARGE, fiveMibOverflow.error)
    assertNotEquals(0, incompressible.size)
  }

  /**
   * Independent age v1 X25519 decryptor built purely on BouncyCastle primitives so test
   * verification does not share crypto code with [AgeX25519].
   */
  private fun independentBouncyCastleAgeDecrypt(identitySecretRaw: ByteArray, ciphertext: ByteArray): ByteArray {
    val recipientPublic = ByteArray(32)
    X25519.scalarMultBase(identitySecretRaw, 0, recipientPublic, 0)

    val text = String(ciphertext, StandardCharsets.ISO_8859_1)
    val footerIdx = text.indexOf("\n--- ")
    assertTrue("Expected age footer separator", footerIdx > 0)
    val footerEnd = text.indexOf('\n', footerIdx + 1)
    assertTrue("Expected age footer newline", footerEnd > footerIdx)

    val headerWithoutMac = ciphertext.copyOfRange(0, footerIdx + 4) // includes "\n---"
    val footerMacB64 = text.substring(footerIdx + 5, footerEnd)
    val headerMac = Base64.getDecoder().decode(footerMacB64)

    val headerLines = text.substring(0, footerIdx).split('\n')
    assertEquals("age-encryption.org/v1", headerLines[0])
    assertTrue(headerLines[1].startsWith("-> X25519 "))
    val ephemeralPub = Base64.getDecoder().decode(headerLines[1].removePrefix("-> X25519 "))
    val wrappedFileKey = Base64.getDecoder().decode(headerLines[2])

    val shared = ByteArray(32)
    X25519.scalarMult(identitySecretRaw, 0, ephemeralPub, 0, shared, 0)

    val wrapKey = bcHkdfSha256(
      ikm = shared,
      salt = ephemeralPub + recipientPublic,
      info = "age-encryption.org/v1/X25519".toByteArray(StandardCharsets.US_ASCII),
      length = 32
    )
    val fileKey = bcChaCha20Poly1305Open(wrapKey, ByteArray(12), wrappedFileKey)
    assertEquals(16, fileKey.size)

    val macKey = bcHkdfSha256(
      ikm = fileKey,
      salt = ByteArray(0),
      info = "header".toByteArray(StandardCharsets.US_ASCII),
      length = 32
    )
    val expectedMac = bcHmacSha256(macKey, headerWithoutMac)
    assertArrayEquals("Header MAC mismatch in independent BC check", expectedMac, headerMac)

    val payloadOffset = footerEnd + 1
    val payloadNonce = ciphertext.copyOfRange(payloadOffset, payloadOffset + 16)
    val payloadKey = bcHkdfSha256(
      ikm = fileKey,
      salt = payloadNonce,
      info = "payload".toByteArray(StandardCharsets.US_ASCII),
      length = 32
    )

    val out = ByteArrayOutputStream()
    var pos = payloadOffset + 16
    var chunkIndex = 0L
    val maxEncChunk = 64 * 1024 + 16
    while (pos < ciphertext.size) {
      val rem = ciphertext.size - pos
      val isFinal = rem <= maxEncChunk
      val len = minOf(rem, maxEncChunk)
      val nonce = ByteArray(12)
      for (i in 0 until 8) {
        nonce[3 + i] = ((chunkIndex ushr (56 - i * 8)) and 0xFFL).toByte()
      }
      nonce[11] = if (isFinal) 0x01 else 0x00
      val dec = bcChaCha20Poly1305Open(payloadKey, nonce, ciphertext.copyOfRange(pos, pos + len))
      if (isFinal && chunkIndex > 0L) {
        assertTrue("Non-empty payload must not have empty final chunk", dec.isNotEmpty())
      }
      out.write(dec)
      pos += len
      chunkIndex++
    }
    return out.toByteArray()
  }

  private fun bcHkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
    val gen = HKDFBytesGenerator(SHA256Digest())
    gen.init(HKDFParameters(ikm, if (salt.isEmpty()) null else salt, info))
    val out = ByteArray(length)
    gen.generateBytes(out, 0, length)
    return out
  }

  private fun bcHmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    val hmac = HMac(SHA256Digest())
    hmac.init(KeyParameter(key))
    hmac.update(data, 0, data.size)
    val out = ByteArray(32)
    hmac.doFinal(out, 0)
    return out
  }

  private fun bcChaCha20Poly1305Open(key: ByteArray, nonce: ByteArray, input: ByteArray): ByteArray {
    val aead = ChaCha20Poly1305()
    aead.init(false, AEADParameters(KeyParameter(key), 128, nonce, ByteArray(0)))
    val out = ByteArray(aead.getOutputSize(input.size))
    var len = aead.processBytes(input, 0, input.size, out, 0)
    len += aead.doFinal(out, len)
    return out.copyOf(len)
  }
}
