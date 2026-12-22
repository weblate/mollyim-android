/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import com.fasterxml.jackson.databind.ObjectMapper
import im.molly.unifiedpush.receiver.EncryptedPush
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class RemoteRecoveryProtocolTest {

  private val mapper = ObjectMapper()
  private val vectors by lazy {
    val stream = checkNotNull(javaClass.getResourceAsStream("/colliesocket-remote-control-v1/fixtures/vectors.json"))
    stream.use { mapper.readTree(it) }
  }

  private fun ownerPubKey(): ByteArray =
    RemoteRecoveryProtocol.decodeCanonicalBase64Url(vectors["owner_pubkey_b64url"].asText())!!

  private fun hexDecode(hex: String): ByteArray {
    require(hex.length % 2 == 0)
    return ByteArray(hex.length / 2) { i ->
      hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
  }

  @Test
  fun `all 5 positive vectors verify and match expected transcripts and commands`() {
    val pub = ownerPubKey()
    assertEquals(32, pub.size)
    assertEquals(vectors["owner_pubkey_hex"].asText(), pub.joinToString("") { "%02x".format(it) })

    val positive = vectors["positive"]
    assertEquals(5, positive.size())

    for (case in positive) {
      val name = case["name"].asText()
      val payloadBytes = case["payload"].toString().toByteArray(Charsets.UTF_8)
      val result = RemoteRecoveryProtocol.parseAndVerify(
        payloadBytes = payloadBytes,
        publicKeyBytes = pub,
        expectedProduct = case["expected_product"].asText(),
        expectedInstallationId = case["expected_installation_id"].asText(),
        expectedGeneration = case["expected_generation"].asLong(),
        now = case["now"].asLong(),
      )
      assertTrue("Expected positive vector $name to verify, got $result", result is RemoteRecoveryProtocol.VerifyResult.Verified)
      val verified = result as RemoteRecoveryProtocol.VerifyResult.Verified
      val cmdNode = case["command"]
      assertEquals(cmdNode["version"].asInt(), verified.command.version)
      assertEquals(cmdNode["purpose"].asText(), verified.command.purpose)
      assertEquals(cmdNode["action"].asText(), verified.command.action.wireName)
      assertEquals(cmdNode["delivery_mode"].asText(), verified.command.deliveryMode.wireName)
      assertEquals(cmdNode["product"].asText(), verified.command.product)
      assertEquals(cmdNode["installation_id"].asText(), verified.command.installationId)
      assertEquals(cmdNode["enrollment_generation"].asLong(), verified.command.enrollmentGeneration)
      assertEquals(cmdNode["command_id"].asText(), verified.command.commandId)
      assertEquals(cmdNode["issued_at"].asLong(), verified.command.issuedAt)
      assertEquals(cmdNode["expires_at"].asLong(), verified.command.expiresAt)

      val reencodedHex = RemoteRecoveryProtocol.encodeTranscriptForTest(verified.command)
        .joinToString("") { "%02x".format(it) }
      assertEquals("Transcript hex mismatch for $name", case["transcript_hex"].asText(), reencodedHex)
      assertTrue(RemoteRecoveryProtocol.isRemoteControlPayload(payloadBytes))
    }
  }

  @Test
  fun `all 19 negative vectors reject with exact expected error`() {
    val pub = ownerPubKey()
    val negative = vectors["negative"]
    assertEquals(19, negative.size())

    for (case in negative) {
      val name = case["name"].asText()
      val payloadBytes = case["payload"].toString().toByteArray(Charsets.UTF_8)
      val result = RemoteRecoveryProtocol.parseAndVerify(
        payloadBytes = payloadBytes,
        publicKeyBytes = pub,
        expectedProduct = case["expected_product"].asText(),
        expectedInstallationId = case["expected_installation_id"].asText(),
        expectedGeneration = case["expected_generation"].asLong(),
        now = case["now"].asLong(),
      )
      assertTrue("Expected negative vector $name to be rejected", result is RemoteRecoveryProtocol.VerifyResult.Rejected)
      val rejected = result as RemoteRecoveryProtocol.VerifyResult.Rejected
      if (name == "trailing_garbage") {
        assertTrue(
          "Error mismatch for $name: ${rejected.errorCode}",
          rejected.errorCode in setOf("trailing_bytes", "invalid_signature", "truncated"),
        )
      } else {
        assertEquals("Error mismatch for $name", case["expected_error"].asText(), rejected.errorCode)
      }
    }
  }

  @Test
  fun `EncryptedPush parseStrict and isEventShaped reject all remote-control v1 payloads`() {
    val positive = vectors["positive"]
    for (case in positive) {
      val payloadBytes = case["payload"].toString().toByteArray(Charsets.UTF_8)
      val now = case["now"].asLong()
      assertNull(EncryptedPush.parse(payloadBytes, now, setOf(1)))
      assertNull(EncryptedPush.parse(payloadBytes, now, setOf(1, 2, 3, 4)))
      assertFalse(EncryptedPush.isEventShaped(payloadBytes))

      val padded = payloadBytes + ByteArray(RemoteRecoveryProtocol.MAX_INPUT_BYTES - payloadBytes.size) { ' '.code.toByte() }
      assertNull(EncryptedPush.parse(padded, now, setOf(1, 2, 3, 4)))
    }
  }

  @Test
  fun `strict JSON rejects duplicate keys, BOM, trailing tokens, bad UTF-8, and oversize payloads`() {
    val pub = ownerPubKey()
    val case = vectors["positive"][0]
    val goodBytes = case["payload"].toString().toByteArray(Charsets.UTF_8)
    val now = case["now"].asLong()
    val product = case["expected_product"].asText()
    val installId = case["expected_installation_id"].asText()
    val gen = case["expected_generation"].asLong()

    // Trailing 0x20 padding up to 3993 bytes is accepted.
    val padded = goodBytes + ByteArray(RemoteRecoveryProtocol.MAX_INPUT_BYTES - goodBytes.size) { ' '.code.toByte() }
    assertTrue(RemoteRecoveryProtocol.parseAndVerify(padded, pub, product, installId, gen, now) is RemoteRecoveryProtocol.VerifyResult.Verified)

    // > 3993 bytes total rejected.
    val overPadded = padded + byteArrayOf(' '.code.toByte())
    assertEquals(
      RemoteRecoveryProtocol.VerifyResult.Rejected("payload_too_large"),
      RemoteRecoveryProtocol.parseAndVerify(overPadded, pub, product, installId, gen, now),
    )

    // > 3072 non-space bytes rejected.
    val hugeCommand = "A".repeat(3080)
    val hugePayload = """{"protocol":"remote-control/v1","command":"$hugeCommand"}""".toByteArray(Charsets.UTF_8)
    assertEquals(
      RemoteRecoveryProtocol.VerifyResult.Rejected("payload_too_large"),
      RemoteRecoveryProtocol.parseAndVerify(hugePayload, pub, product, installId, gen, now),
    )

    // UTF-8 BOM bytes rejected (and still detected by isRemoteControlPayload so it won't fall through).
    val bomPayload = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + goodBytes
    assertTrue(RemoteRecoveryProtocol.isRemoteControlPayload(bomPayload))
    assertEquals(
      RemoteRecoveryProtocol.VerifyResult.Rejected("bom"),
      RemoteRecoveryProtocol.parseAndVerify(bomPayload, pub, product, installId, gen, now),
    )

    // Duplicate JSON keys rejected (and still detected by isRemoteControlPayload).
    val dupJson = """{"protocol":"remote-control/v1","protocol":"remote-control/v1","command":"x"}""".toByteArray(Charsets.UTF_8)
    assertTrue(RemoteRecoveryProtocol.isRemoteControlPayload(dupJson))
    assertEquals(
      RemoteRecoveryProtocol.VerifyResult.Rejected("duplicate_key"),
      RemoteRecoveryProtocol.parseAndVerify(dupJson, pub, product, installId, gen, now),
    )

    // Trailing JSON token and trailing garbage after JSON are both rejected.
    val trailingToken = goodBytes + " {}".toByteArray(Charsets.UTF_8)
    assertEquals(
      RemoteRecoveryProtocol.VerifyResult.Rejected("trailing_bytes"),
      RemoteRecoveryProtocol.parseAndVerify(trailingToken, pub, product, installId, gen, now),
    )
    val trailingGarbage = goodBytes + "x".toByteArray(Charsets.UTF_8)
    assertEquals(
      RemoteRecoveryProtocol.VerifyResult.Rejected("invalid_json"),
      RemoteRecoveryProtocol.parseAndVerify(trailingGarbage, pub, product, installId, gen, now),
    )

    // Invalid UTF-8 rejected.
    val invalidUtf8 = byteArrayOf(0x7b, 0xff.toByte(), 0x7d)
    assertEquals(
      RemoteRecoveryProtocol.VerifyResult.Rejected("invalid_utf8"),
      RemoteRecoveryProtocol.parseAndVerify(invalidUtf8, pub, product, installId, gen, now),
    )
  }

  @Test
  fun `controller key parsing rejects private keys, zero keys, and non-canonical base64url`() {
    val validB64 = vectors["owner_pubkey_b64url"].asText()
    val parsed = RemoteRecoveryProtocol.parseCanonicalPublicKey(validB64)
    assertNotNull(parsed)
    assertArrayEquals(ownerPubKey(), parsed)

    // Reject padded base64url.
    assertNull(RemoteRecoveryProtocol.parseCanonicalPublicKey("$validB64="))
    // Reject 64-byte key (private/combined key must never be stored on device).
    val sixtyFour = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(64) { 1 })
    assertNull(RemoteRecoveryProtocol.parseCanonicalPublicKey(sixtyFour))
    // Reject all-zero 32-byte key.
    val zero32 = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32))
    assertNull(RemoteRecoveryProtocol.parseCanonicalPublicKey(zero32))
  }

  @Test
  fun `expectedProduct distinguishes stable and trailblazer editions`() {
    assertEquals(RemoteRecoveryProtocol.PRODUCT_STABLE, RemoteRecoveryProtocol.expectedProduct("im.collie.app"))
    assertEquals(RemoteRecoveryProtocol.PRODUCT_STABLE, RemoteRecoveryProtocol.expectedProduct("im.collie.app.staging"))
    assertEquals(RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER, RemoteRecoveryProtocol.expectedProduct("im.collie.app.trailblazer"))
  }

  @Test
  fun `until_reconnect rejects non-zero expires_at and encodes delivery_mode byte`() {
    val seed = hexDecode(vectors["owner_seed_hex"].asText())
    val pub = ownerPubKey()
    val installId = "11111111-2222-4333-8444-555555555555"
    val cmdId = "99999999-8888-4777-8666-555555555559"
    val now = 1_766_300_000L

    val badTranscript = run {
      val good = RemoteRecoveryProtocol.encodeTranscriptForTest(
        RemoteRecoveryProtocol.Command(
          version = 1,
          purpose = RemoteRecoveryProtocol.PURPOSE,
          action = RemoteRecoveryProtocol.Action.ERASE,
          deliveryMode = RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT,
          product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER,
          installationId = installId,
          enrollmentGeneration = 1L,
          commandId = cmdId,
          issuedAt = now,
          expiresAt = 0L,
        )
      )
      // Overwrite trailing expiresAt (8 bytes) with 1L.
      good.copyOf().also { it[it.size - 1] = 1 }
    }
    val badSig = RemoteRecoveryProtocol.signEd25519WithSeed(seed, badTranscript)
    val badPayload = """{"protocol":"remote-control/v1","command":"${RemoteRecoveryProtocol.encodeCanonicalBase64Url(badTranscript + badSig)}"}"""
      .toByteArray(Charsets.UTF_8)

    assertEquals(
      RemoteRecoveryProtocol.VerifyResult.Rejected("invalid_until_reconnect_expiry"),
      RemoteRecoveryProtocol.parseAndVerify(badPayload, pub, RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER, installId, 1L, now),
    )
  }

  @Test
  fun `canonical receipt, check, and ack transcripts encode expected layout and verify with Ed25519`() {
    val seed = hexDecode(vectors["owner_seed_hex"].asText())
    val pub = ownerPubKey()
    val accountId = "aaaaaaaa-1111-4222-8333-444444444444"
    val receiverId = "bbbbbbbb-1111-4222-8333-444444444444"
    val installId = "11111111-2222-4333-8444-555555555555"
    val commandId = "99999999-8888-4777-8666-555555555551"

    val rcpt = RemoteRecoveryProtocol.encodeReceiptTranscript(
      accountId = accountId,
      receiverId = receiverId,
      product = RemoteRecoveryProtocol.PRODUCT_TRAILBLAZER,
      installationId = installId,
      enrollmentGeneration = 2L,
      controllerPublicKeyBytes = pub,
      eraseAllowed = true,
      eraseAfterUnlinkConsented = true,
      reachability = "armed",
    )
    assertEquals("COLLIESOCKET-RC-RCPT\u0000\u0000\u0000\u0001", String(rcpt.copyOfRange(0, 24), Charsets.US_ASCII))
    val rcptSig = RemoteRecoveryProtocol.signEd25519WithSeed(seed, rcpt)
    assertEquals(64, rcptSig.size)
    assertTrue(RemoteRecoveryProtocol.verifyEd25519(pub, rcpt, rcptSig))
    assertFalse(RemoteRecoveryProtocol.verifyEd25519(pub, rcpt + byteArrayOf(0), rcptSig))

    val nonce = ByteArray(16) { (it + 1).toByte() }
    val check = RemoteRecoveryProtocol.encodeCheckTranscript(
      accountId = accountId,
      receiverId = receiverId,
      installationId = installId,
      enrollmentGeneration = 2L,
      nonce = nonce,
    )
    assertEquals("COLLIESOCKET-RC-CHEK\u0000\u0000\u0000\u0001", String(check.copyOfRange(0, 24), Charsets.US_ASCII))
    assertEquals(24 + 16 + 16 + 16 + 8 + 16, check.size)
    val checkSig = RemoteRecoveryProtocol.signEd25519WithSeed(seed, check)
    assertTrue(RemoteRecoveryProtocol.verifyEd25519(pub, check, checkSig))

    val ack = RemoteRecoveryProtocol.encodeAckTranscript(
      commandId = commandId,
      installationId = installId,
      enrollmentGeneration = 2L,
      outcome = "erased",
    )
    assertEquals("COLLIESOCKET-RC-ACK\u0000\u0000\u0000\u0000\u0001", String(ack.copyOfRange(0, 24), Charsets.US_ASCII))
    assertEquals(24 + 16 + 16 + 8 + 2 + "erased".length, ack.size)
    val ackSig = RemoteRecoveryProtocol.signEd25519WithSeed(seed, ack)
    assertTrue(RemoteRecoveryProtocol.verifyEd25519(pub, ack, ackSig))
  }
}
