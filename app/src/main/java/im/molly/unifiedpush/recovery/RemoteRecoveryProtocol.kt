/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParseException
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.conscrypt.Conscrypt
import org.thoughtcrime.securesms.BuildConfig
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Provider
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID

/**
 * Pure protocol parser and Ed25519 signature verifier for `remote-control/v1`
 * (pinned to CollieSocket `b0156e72ec74cd0e038c7979fa1028051c0bc2e6`).
 *
 * Completely separate from `EncryptedPush` (`encrypted-push/v1..v4`).
 */
object RemoteRecoveryProtocol {

  const val CONTRACT_COMMIT = "b0156e72ec74cd0e038c7979fa1028051c0bc2e6"
  const val PROTOCOL_DISCRIMINANT = "remote-control/v1"
  const val VERSION = 1
  const val PURPOSE = "owner-recovery"
  const val PRODUCT_STABLE = "collieim-android"
  const val PRODUCT_TRAILBLAZER = "collieim-android-trailblazer"

  const val MAX_INPUT_BYTES = 3993
  const val MAX_JSON_BYTES = 3072
  const val MAX_PRODUCT_BYTES = 64
  const val MAX_LIFETIME_SECONDS = 86_400L
  const val CLOCK_TOLERANCE_SECONDS = 60L

  private val MAGIC = "COLLIESOCKET-RC\u0001".toByteArray(Charsets.US_ASCII)
  private val BASE64URL_RE = Regex("[A-Za-z0-9_-]+")
  private val PRODUCT_RE = Regex("^[a-z0-9][a-z0-9._-]*$")
  private val UUID_V4_RE = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

  // ASN.1 SubjectPublicKeyInfo prefix for raw 32-byte Ed25519 public key (OID 1.3.101.112).
  private val ED25519_SPKI_PREFIX = byteArrayOf(
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
  )

  private val lenientMapper = ObjectMapper()
  private val strictMapper = ObjectMapper(JsonFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION))

  private val conscryptEd25519Provider: Provider? by lazy {
    runCatching {
      val provider = Conscrypt.newProvider()
      KeyFactory.getInstance("Ed25519", provider)
      Signature.getInstance("Ed25519", provider)
      provider
    }.getOrNull()
  }

  enum class Action(val wireByte: Int, val wireName: String) {
    LOCK(1, "lock"),
    ERASE(2, "erase");

    companion object {
      fun fromWireByte(value: Int): Action? = when (value) {
        1 -> LOCK
        2 -> ERASE
        else -> null
      }
    }
  }

  data class Command(
    val version: Int,
    val purpose: String,
    val action: Action,
    val product: String,
    val installationId: String,
    val enrollmentGeneration: Long,
    val commandId: String,
    val issuedAt: Long,
    val expiresAt: Long,
  )

  sealed interface VerifyResult {
    data class Verified(val command: Command, val unpaddedWrapperJson: String) : VerifyResult
    data class Rejected(val errorCode: String) : VerifyResult
  }

  @JvmStatic
  fun expectedProduct(applicationId: String = BuildConfig.APPLICATION_ID): String =
    if (applicationId == "im.collie.app.trailblazer" || applicationId.endsWith(".trailblazer")) {
      PRODUCT_TRAILBLAZER
    } else {
      PRODUCT_STABLE
    }

  /**
   * Fast discriminant detector used before the locked-state drop gate so `remote-control/v1` payloads
   * (even malformed ones) are routed exclusively to [RemoteRecoveryHandler] and never fall through to
   * ordinary wake or plaintext handling.
   */
  fun isRemoteControlPayload(bytes: ByteArray): Boolean {
    if (bytes.isEmpty() || bytes.size > MAX_INPUT_BYTES) return false
    var end = bytes.size
    while (end > 0 && bytes[end - 1] == ' '.code.toByte()) end--
    if (end == 0) return false
    var start = 0
    if (end >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
      start = 3
    }
    return try {
      val text = decodeUtf8Strict(bytes, start, end) ?: return false
      val clean = text.removePrefix("\uFEFF").trimStart()
      if (!clean.startsWith("{")) return false
      val root = lenientMapper.readTree(clean)
      root != null && root.isObject && root["protocol"]?.takeIf { it.isTextual }?.asText() == PROTOCOL_DISCRIMINANT
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Strictly parses and cryptographically verifies a `remote-control/v1` payload.
   * Check order mirrors `contracts/remote-control/v1/tools/conformance.py`.
   */
  fun parseAndVerify(
    payloadBytes: ByteArray,
    publicKeyBytes: ByteArray,
    expectedProduct: String,
    expectedInstallationId: String,
    expectedGeneration: Long,
    now: Long,
  ): VerifyResult {
    if (payloadBytes.size > MAX_INPUT_BYTES) return VerifyResult.Rejected("payload_too_large")
    var end = payloadBytes.size
    while (end > 0 && payloadBytes[end - 1] == ' '.code.toByte()) end--
    if (end > MAX_JSON_BYTES) return VerifyResult.Rejected("payload_too_large")
    if (end >= 3 && payloadBytes[0] == 0xEF.toByte() && payloadBytes[1] == 0xBB.toByte() && payloadBytes[2] == 0xBF.toByte()) {
      return VerifyResult.Rejected("bom")
    }

    val text = decodeUtf8Strict(payloadBytes, 0, end) ?: return VerifyResult.Rejected("invalid_utf8")
    if (text.startsWith("\uFEFF")) return VerifyResult.Rejected("bom")

    val root: JsonNode = try {
      strictMapper.factory.createParser(text).use { parser ->
        val node = strictMapper.readTree<JsonNode>(parser) ?: return VerifyResult.Rejected("invalid_json")
        if (parser.nextToken() != null) return VerifyResult.Rejected("trailing_bytes")
        node
      }
    } catch (e: JsonParseException) {
      val msg = e.message.orEmpty()
      return if (msg.contains("Duplicate field", ignoreCase = true)) {
        VerifyResult.Rejected("duplicate_key")
      } else {
        VerifyResult.Rejected("invalid_json")
      }
    } catch (_: Exception) {
      return VerifyResult.Rejected("invalid_json")
    }

    if (!root.isObject) return VerifyResult.Rejected("not_object")
    val fieldNames = root.fieldNames().asSequence().toSet()
    if (fieldNames != setOf("protocol", "command")) return VerifyResult.Rejected("invalid_payload_keys")

    val protocolNode = root["protocol"]
    if (protocolNode == null || !protocolNode.isTextual || protocolNode.asText() != PROTOCOL_DISCRIMINANT) {
      return VerifyResult.Rejected("wrong_protocol")
    }

    val commandNode = root["command"]
    if (commandNode == null || !commandNode.isTextual) {
      return VerifyResult.Rejected("invalid_base64url")
    }

    val frame = decodeCanonicalBase64Url(commandNode.asText())
      ?: return VerifyResult.Rejected(if (commandNode.asText().isEmpty()) "invalid_base64url" else "non_canonical_base64url")

    if (frame.size < 64) return VerifyResult.Rejected("truncated")
    val transcript = frame.copyOfRange(0, frame.size - 64)
    val signature = frame.copyOfRange(frame.size - 64, frame.size)

    val command = when (val decoded = decodeTranscript(transcript)) {
      is TranscriptDecode.Ok -> decoded.command
      is TranscriptDecode.Error -> return VerifyResult.Rejected(decoded.code)
    }

    if (!verifyEd25519(publicKeyBytes, transcript, signature)) {
      return VerifyResult.Rejected("invalid_signature")
    }

    if (command.product != expectedProduct) return VerifyResult.Rejected("product_mismatch")
    if (command.installationId != expectedInstallationId) return VerifyResult.Rejected("installation_mismatch")
    if (command.enrollmentGeneration != expectedGeneration) return VerifyResult.Rejected("generation_mismatch")
    if (command.expiresAt <= command.issuedAt) return VerifyResult.Rejected("non_positive_lifetime")
    if (command.expiresAt - command.issuedAt > MAX_LIFETIME_SECONDS) return VerifyResult.Rejected("lifetime_too_long")
    if (command.issuedAt > now + CLOCK_TOLERANCE_SECONDS) return VerifyResult.Rejected("future_command")
    if (now >= command.expiresAt) return VerifyResult.Rejected("expired")

    return VerifyResult.Verified(command, text)
  }

  fun parseCanonicalPublicKey(keyB64Url: String): ByteArray? {
    val raw = decodeCanonicalBase64Url(keyB64Url) ?: return null
    if (raw.size != 32 || raw.all { it == 0.toByte() }) return null
    return if (toEd25519PublicKey(raw) != null) raw else null
  }

  fun encodeCanonicalBase64Url(bytes: ByteArray): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

  fun decodeCanonicalBase64Url(value: String): ByteArray? {
    if (value.isEmpty() || value.contains('=') || !BASE64URL_RE.matches(value)) return null
    val decoded = try {
      Base64.getUrlDecoder().decode(value)
    } catch (_: IllegalArgumentException) {
      return null
    }
    return if (encodeCanonicalBase64Url(decoded) == value) decoded else null
  }

  fun publicKeyFingerprint(publicKeyBytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(publicKeyBytes)
    return digest.joinToString("") { "%02X".format(it) }.chunked(4).joinToString(" ")
  }

  fun newUuidV4(): String {
    var uuid = UUID.randomUUID()
    // Ensure canonical RFC 4122 v4 lowercase string.
    while (uuid.version() != 4 || uuid.variant() != 2) {
      uuid = UUID.randomUUID()
    }
    return uuid.toString()
  }

  fun isValidUuidV4(value: String): Boolean = UUID_V4_RE.matches(value)

  internal fun encodeTranscriptForTest(command: Command): ByteArray {
    require(command.version == VERSION) { "wrong_version" }
    require(command.purpose == PURPOSE) { "wrong_purpose" }
    require(PRODUCT_RE.matches(command.product)) { "invalid_product" }
    val purposeBytes = command.purpose.toByteArray(Charsets.UTF_8)
    val productBytes = command.product.toByteArray(Charsets.UTF_8)
    require(productBytes.size in 1..MAX_PRODUCT_BYTES) { "invalid_product" }
    require(command.enrollmentGeneration >= 1L) { "invalid_generation" }

    val out = ByteArrayOutputStream()
    out.write(MAGIC)
    out.write(command.version)
    out.write(ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(purposeBytes.size.toShort()).array())
    out.write(purposeBytes)
    out.write(command.action.wireByte)
    out.write(ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(productBytes.size.toShort()).array())
    out.write(productBytes)
    out.write(uuidToBytes(command.installationId))
    out.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(command.enrollmentGeneration).array())
    out.write(uuidToBytes(command.commandId))
    out.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(command.issuedAt).array())
    out.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(command.expiresAt).array())
    return out.toByteArray()
  }

  private sealed interface TranscriptDecode {
    data class Ok(val command: Command) : TranscriptDecode
    data class Error(val code: String) : TranscriptDecode
  }

  private fun decodeTranscript(data: ByteArray): TranscriptDecode {
    if (data.size < MAGIC.size + 1) return TranscriptDecode.Error("truncated")
    for (i in MAGIC.indices) {
      if (data[i] != MAGIC[i]) return TranscriptDecode.Error("bad_magic")
    }
    var pos = MAGIC.size

    val version = data[pos].toInt() and 0xFF
    pos += 1
    if (version != VERSION) return TranscriptDecode.Error("wrong_version")

    if (pos + 2 > data.size) return TranscriptDecode.Error("truncated")
    val purposeLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
    pos += 2
    if (pos + purposeLen > data.size) return TranscriptDecode.Error("truncated")
    val purpose = decodeUtf8Strict(data, pos, pos + purposeLen) ?: return TranscriptDecode.Error("wrong_purpose")
    pos += purposeLen
    if (purpose != PURPOSE) return TranscriptDecode.Error("wrong_purpose")

    if (pos + 1 > data.size) return TranscriptDecode.Error("truncated")
    val actionByte = data[pos].toInt() and 0xFF
    pos += 1
    val action = Action.fromWireByte(actionByte) ?: return TranscriptDecode.Error("unknown_action")

    if (pos + 2 > data.size) return TranscriptDecode.Error("truncated")
    val productLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
    pos += 2
    if (productLen == 0 || productLen > MAX_PRODUCT_BYTES || pos + productLen > data.size) {
      return TranscriptDecode.Error("invalid_product")
    }
    val product = decodeUtf8Strict(data, pos, pos + productLen) ?: return TranscriptDecode.Error("invalid_product")
    pos += productLen
    if (!PRODUCT_RE.matches(product)) return TranscriptDecode.Error("invalid_product")

    if (pos + 56 > data.size) return TranscriptDecode.Error("truncated")
    val installationId = bytesToUuidV4(data, pos) ?: return TranscriptDecode.Error("invalid_uuidv4")
    pos += 16

    val generation = readLongBigEndian(data, pos)
    pos += 8
    if (generation < 1L) return TranscriptDecode.Error("invalid_generation")

    val commandId = bytesToUuidV4(data, pos) ?: return TranscriptDecode.Error("invalid_uuidv4")
    pos += 16

    val issuedAt = readLongBigEndian(data, pos)
    pos += 8

    val expiresAt = readLongBigEndian(data, pos)
    pos += 8

    if (pos != data.size) return TranscriptDecode.Error("trailing_bytes")

    return TranscriptDecode.Ok(
      Command(
        version = version,
        purpose = purpose,
        action = action,
        product = product,
        installationId = installationId,
        enrollmentGeneration = generation,
        commandId = commandId,
        issuedAt = issuedAt,
        expiresAt = expiresAt,
      )
    )
  }

  private fun verifyEd25519(publicKeyBytes: ByteArray, message: ByteArray, signatureBytes: ByteArray): Boolean {
    if (publicKeyBytes.size != 32 || signatureBytes.size != 64 || publicKeyBytes.all { it == 0.toByte() }) {
      return false
    }
    val publicKey = toEd25519PublicKey(publicKeyBytes) ?: return false
    return try {
      val verifier = conscryptEd25519Provider?.let { Signature.getInstance("Ed25519", it) }
        ?: Signature.getInstance("Ed25519")
      verifier.initVerify(publicKey)
      verifier.update(message)
      verifier.verify(signatureBytes)
    } catch (_: Exception) {
      false
    }
  }

  private fun toEd25519PublicKey(raw32: ByteArray): PublicKey? {
    if (raw32.size != 32) return null
    val x509Bytes = ByteArray(ED25519_SPKI_PREFIX.size + 32)
    System.arraycopy(ED25519_SPKI_PREFIX, 0, x509Bytes, 0, ED25519_SPKI_PREFIX.size)
    System.arraycopy(raw32, 0, x509Bytes, ED25519_SPKI_PREFIX.size, 32)
    return try {
      val keyFactory = conscryptEd25519Provider?.let { KeyFactory.getInstance("Ed25519", it) }
        ?: KeyFactory.getInstance("Ed25519")
      keyFactory.generatePublic(X509EncodedKeySpec(x509Bytes))
    } catch (_: Exception) {
      null
    }
  }

  private fun decodeUtf8Strict(bytes: ByteArray, start: Int, end: Int): String? = try {
    Charsets.UTF_8.newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
      .decode(ByteBuffer.wrap(bytes, start, end - start))
      .toString()
  } catch (_: CharacterCodingException) {
    null
  }

  private fun bytesToUuidV4(bytes: ByteArray, offset: Int): String? {
    val buf = ByteBuffer.wrap(bytes, offset, 16).order(ByteOrder.BIG_ENDIAN)
    val msb = buf.getLong()
    val lsb = buf.getLong()
    val uuid = UUID(msb, lsb)
    if (uuid.version() != 4 || uuid.variant() != 2) return null
    return uuid.toString()
  }

  private fun uuidToBytes(value: String): ByteArray {
    val uuid = UUID.fromString(value)
    return ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
      .putLong(uuid.mostSignificantBits)
      .putLong(uuid.leastSignificantBits)
      .array()
  }

  private fun readLongBigEndian(bytes: ByteArray, offset: Int): Long =
    ByteBuffer.wrap(bytes, offset, 8).order(ByteOrder.BIG_ENDIAN).getLong()
}
