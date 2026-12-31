/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import com.fasterxml.jackson.databind.JsonNode
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * `remote-control/v2` for the phone: pairing offers, the digest that recognizes a command, and push bodies.
 * The exact bytes are defined in CollieSocket's `contracts/remote-control/v2` and checked against its vectors.
 */
object RemoteEraseProtocol {
  const val PROTOCOL = "remote-control/v2"
  const val SECRET_BYTES = 32
  const val COMMITMENT_BYTES = 32

  /** A push for an erase without a deadline is refused once it is older than this, so a cancelled one cannot be replayed. */
  const val FRESH_SECONDS = 6 * 3600L

  private const val MAX_OFFER_BYTES = 3072
  private val OFFER_MAGIC = "COLLIESOCKET-RC-OFFER\u0000\u0000\u0002".toByteArray(Charsets.US_ASCII)
  private val COMMITMENT_MAGIC = "COLLIESOCKET-RC-PAIR\u0000\u0000\u0000\u0002".toByteArray(Charsets.US_ASCII)
  private val FRAME_MAGIC = "COLLIESOCKET-RCTL\u0002".toByteArray(Charsets.US_ASCII)
  private val DELIVERY_FIELDS = setOf("protocol", "command", "controller_public_key", "pairing_secret", "sent_at")
  private val CONFIRMATION_FIELDS = setOf("protocol", "confirmed_generation", "confirmed_sequence", "pairing_secret")

  class Offer(
    val accountId: String,
    val product: String,
    val installationId: String,
    val generation: Long,
    val sequence: Long,
    val label: String,
    val controllerPublicKey: String,
    val devicePublicKey: String,
    val pairingSecret: String,
    val lockAllowed: Boolean,
    val eraseAllowed: Boolean,
    val endpoint: String,
    val p256dh: String,
    val auth: String,
  ) {
    fun transcript(): ByteArray = ByteArrayOutputStream(512).apply {
      write(OFFER_MAGIC)
      write(RemoteRecoveryProtocol.uuidToBytes(accountId))
      writeText(product)
      write(RemoteRecoveryProtocol.uuidToBytes(installationId))
      write(RemoteRecoveryProtocol.u64BigEndian(generation))
      write(RemoteRecoveryProtocol.u64BigEndian(sequence))
      writeText(label)
      write(bytes(controllerPublicKey, 32))
      write(bytes(devicePublicKey, 32))
      write(bytes(pairingSecret, SECRET_BYTES))
      write(if (lockAllowed) 1 else 0)
      write(if (eraseAllowed) 1 else 0)
      writeText(endpoint)
      write(bytes(p256dh, 65))
      write(bytes(auth, 16))
    }.toByteArray()

    fun toJson(signature: ByteArray): String = RemoteRecoveryProtocol.strictMapper.createObjectNode()
      .put("protocol", PROTOCOL)
      .put("account_id", accountId)
      .put("product", product)
      .put("installation_id", installationId)
      .put("generation", generation)
      .put("sequence", sequence)
      .put("label", label)
      .put("controller_public_key", controllerPublicKey)
      .put("device_public_key", devicePublicKey)
      .put("pairing_secret", pairingSecret)
      .put("lock_allowed", lockAllowed)
      .put("erase_allowed", eraseAllowed)
      .put("endpoint", endpoint)
      .put("p256dh", p256dh)
      .put("auth", auth)
      .put("signature", RemoteRecoveryProtocol.encodeCanonicalBase64Url(signature))
      .toString()
  }

  sealed interface Decision {
    /** [usableUntil] is when the phone must stop acting on this push. */
    data class Accepted(
      val command: RemoteRecoveryProtocol.Command,
      val usableUntil: Long,
      val controllerPublicKey: String = "",
      val commandFrame: String = "",
    ) : Decision
    data class Rejected(val reason: String) : Decision
  }

  data class Confirmation(val generation: Long, val sequence: Long, val pairingSecret: String)

  /** What the phone keeps to recognize a command. The random secret is not stored next to it. */
  fun commitment(
    secret: ByteArray,
    action: RemoteRecoveryProtocol.Action,
    product: String,
    installationId: String,
    generation: Long,
    controllerPublicKey: ByteArray,
  ): ByteArray {
    require(secret.size == SECRET_BYTES && controllerPublicKey.size == 32)
    val input = ByteArrayOutputStream(192).apply {
      write(COMMITMENT_MAGIC)
      write(secret)
      write(action.wireByte)
      writeText(product)
      write(RemoteRecoveryProtocol.uuidToBytes(installationId))
      write(RemoteRecoveryProtocol.u64BigEndian(generation))
      write(controllerPublicKey)
    }.toByteArray()
    return MessageDigest.getInstance("SHA-256").digest(input)
  }

  /** Decides on one decrypted push body. The digest check comes before the signature, so only the paired owner key counts. */
  fun verify(plaintext: ByteArray, stored: (RemoteRecoveryProtocol.Action) -> ByteArray, now: Long): Decision {
    val root = parse(plaintext, DELIVERY_FIELDS) ?: return Decision.Rejected("invalid_json")
    if (root.text("protocol") != PROTOCOL) return Decision.Rejected("wrong_protocol")
    val frame = root.text("command")?.let(RemoteRecoveryProtocol::decodeCanonicalBase64Url)?.takeIf { it.size > 64 }
      ?: return Decision.Rejected("invalid_command")
    val secret = root.key("pairing_secret") ?: return Decision.Rejected("invalid_json")
    val controller = root.key("controller_public_key") ?: return Decision.Rejected("invalid_json")
    val sentAt = root["sent_at"].takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()
      ?: return Decision.Rejected("invalid_json")

    val transcript = frame.copyOf(frame.size - 64)
    val command = when (val decoded = RemoteRecoveryProtocol.decodeTranscript(transcript)) {
      is RemoteRecoveryProtocol.TranscriptDecode.Ok -> decoded.command
      is RemoteRecoveryProtocol.TranscriptDecode.Error -> return Decision.Rejected(decoded.code)
    }
    val expected = commitment(secret, command.action, command.product, command.installationId, command.enrollmentGeneration, controller)
    if (!MessageDigest.isEqual(expected, stored(command.action))) return Decision.Rejected("installation_mismatch")
    if (!RemoteRecoveryProtocol.verifyEd25519(controller, transcript, frame.copyOfRange(frame.size - 64, frame.size))) {
      return Decision.Rejected("invalid_signature")
    }

    val latest = now + RemoteRecoveryProtocol.CLOCK_TOLERANCE_SECONDS
    if (command.issuedAt > latest) return Decision.Rejected("future_command")
    when (command.deliveryMode) {
      RemoteRecoveryProtocol.DeliveryMode.BOUNDED_TTL -> {
        if (command.issuedAt < 0 || command.expiresAt <= command.issuedAt ||
          command.expiresAt - command.issuedAt > RemoteRecoveryProtocol.MAX_LIFETIME_SECONDS
        ) {
          return Decision.Rejected("invalid_lifetime")
        }
        if (now >= command.expiresAt) return Decision.Rejected("expired")
      }
      RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT -> {
        if (command.expiresAt != 0L) return Decision.Rejected("invalid_lifetime")
        if (sentAt > latest) return Decision.Rejected("future_command")
        if (sentAt < now - FRESH_SECONDS - RemoteRecoveryProtocol.CLOCK_TOLERANCE_SECONDS) return Decision.Rejected("expired")
      }
    }
    val untilCancelled = command.deliveryMode == RemoteRecoveryProtocol.DeliveryMode.UNTIL_RECONNECT
    return Decision.Accepted(
      command = command,
      usableUntil = if (untilCancelled) sentAt + FRESH_SECONDS else command.expiresAt,
      controllerPublicKey = root.text("controller_public_key").orEmpty(),
      commandFrame = root.text("command").orEmpty(),
    )
  }

  fun parseConfirmation(plaintext: ByteArray): Confirmation? {
    val root = parse(plaintext, CONFIRMATION_FIELDS) ?: return null
    if (root.text("protocol") != PROTOCOL) return null
    fun number(name: String) = root[name].takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()
    return Confirmation(
      number("confirmed_generation") ?: return null,
      number("confirmed_sequence") ?: return null,
      root.text("pairing_secret") ?: return null,
    )
  }

  /**
   * Seals an offer for this account's CollieSocket device. That device cannot read messages encrypted for Signal
   * sessions, so the frame uses the control key of this phone's own push receiver.
   */
  fun sealOffer(
    offerJson: String,
    accountId: String,
    bridgeDeviceId: Int,
    receiverId: String,
    controlKey: String,
    nonce: ByteArray = ByteArray(12).also(SecureRandom()::nextBytes),
  ): ByteArray {
    val plaintext = offerJson.toByteArray(Charsets.UTF_8)
    require(plaintext.size <= MAX_OFFER_BYTES && nonce.size == 12)
    val header = ByteArrayOutputStream(54).apply {
      write(FRAME_MAGIC)
      write(RemoteRecoveryProtocol.uuidToBytes(accountId))
      write(java.nio.ByteBuffer.allocate(4).putInt(bridgeDeviceId).array())
      write(RemoteRecoveryProtocol.uuidToBytes(receiverId))
    }.toByteArray()
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(bytes(controlKey, 32), "AES"), GCMParameterSpec(128, nonce))
    cipher.updateAAD(header)
    return header + nonce + cipher.doFinal(plaintext)
  }

  private fun parse(plaintext: ByteArray, fields: Set<String>): JsonNode? {
    if (plaintext.size > RemoteRecoveryProtocol.MAX_INPUT_BYTES) return null
    var end = plaintext.size
    while (end > 0 && plaintext[end - 1] == ' '.code.toByte()) end--
    if (end == 0 || end > RemoteRecoveryProtocol.MAX_JSON_BYTES || plaintext[0] != '{'.code.toByte()) return null
    val text = RemoteRecoveryProtocol.decodeUtf8Strict(plaintext, 0, end) ?: return null
    return try {
      RemoteRecoveryProtocol.strictMapper.factory.createParser(text).use { parser ->
        RemoteRecoveryProtocol.strictMapper.readTree<JsonNode>(parser)
          ?.takeIf { it.isObject && parser.nextToken() == null && it.fieldNames().asSequence().toSet() == fields }
      }
    } catch (_: Exception) {
      null
    }
  }

  private fun JsonNode.text(name: String): String? = this[name].takeIf { it.isTextual }?.textValue()

  private fun JsonNode.key(name: String): ByteArray? =
    text(name)?.let(RemoteRecoveryProtocol::decodeCanonicalBase64Url)?.takeIf { it.size == 32 }

  private fun bytes(value: String, size: Int): ByteArray =
    requireNotNull(RemoteRecoveryProtocol.decodeCanonicalBase64Url(value)).also { require(it.size == size) }

  private fun ByteArrayOutputStream.writeText(value: String) {
    val encoded = value.toByteArray(Charsets.UTF_8)
    write(RemoteRecoveryProtocol.u16BigEndian(encoded.size))
    write(encoded)
  }
}
