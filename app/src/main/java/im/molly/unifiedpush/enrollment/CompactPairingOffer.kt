package im.molly.unifiedpush.enrollment

import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

/**
 * Compact single-line binary encoding for `collie_pairing_transport` v2 and v3 offers.
 *
 * Wire format (`collie-pair-2:<unpadded-base64url>` or `collie-pair-3:<unpadded-base64url>`):
 * - u8  version (2 for `collie-pair-2:`, 3 for `collie-pair-3:`)
 * - u8  flags (bit 0: intent 0=pair_bridge / 1=add_receiver, bit 1: has_provider_origin,
 *       bit 2: has_submit_url [pair_bridge only], bits 3..7: must be 0)
 * - 16B session_id (UUID v4 big-endian bytes)
 * - u64 expires_at (big-endian epoch seconds, 1..9_007_199_254_740_991)
 * - 65B vapid_public_key (uncompressed P-256 point)
 * - 32B server_public_key (X25519 u-coordinate)
 * - route:
 *   - pair_bridge:  u8 prov_len (1..64) + prov_len ASCII bytes (`signal_provisioning_uuid`)
 *   - add_receiver: u32 bridge_device_id (big-endian, 2..2147483647)
 *                   + (when version == 3: 16B raw `account_tag`)
 * - u8  host_label_len (1..64) + UTF-8 bytes
 * - if has_provider_origin: u16 len (1..2048) + UTF-8 bytes
 * - if has_submit_url:      u16 len (1..2048) + UTF-8 bytes
 * - no trailing bytes
 */
internal object CompactPairingOffer {
  const val PREFIX = "collie-pair-2:"
  const val PREFIX_V3 = "collie-pair-3:"
  private const val VERSION_V2: Byte = 2
  private const val VERSION_V3: Byte = 3
  private const val ACCOUNT_TAG_BYTES = 16
  private const val FLAG_ADD_RECEIVER = 0x01
  private const val FLAG_HAS_PROVIDER_ORIGIN = 0x02
  private const val FLAG_HAS_SUBMIT_URL = 0x04
  private const val KNOWN_FLAGS = FLAG_ADD_RECEIVER or FLAG_HAS_PROVIDER_ORIGIN or FLAG_HAS_SUBMIT_URL
  private const val MAX_ENCODED_CHARS = 4096
  private const val MAX_EXPIRES_AT = 9_007_199_254_740_991L
  private const val MAX_URL_BYTES = 2048
  private const val MAX_LABEL_BYTES = 64
  private const val MAX_PROV_BYTES = 64
  private const val VAPID_KEY_BYTES = 65
  private const val SERVER_KEY_BYTES = 32
  private const val UUID_BYTES = 16
  private const val FIXED_HEADER_BYTES = 1 + 1 + UUID_BYTES + 8 + VAPID_KEY_BYTES + SERVER_KEY_BYTES

  private val mapper = ObjectMapper()
  private val b64Encoder = Base64.getUrlEncoder().withoutPadding()
  private val b64Decoder = Base64.getUrlDecoder()
  private val unpaddedBase64Url = Regex("[A-Za-z0-9_-]+")

  fun isCompactOffer(input: String): Boolean = input.trim().let {
    it.startsWith(PREFIX) || it.startsWith(PREFIX_V3)
  }

  /**
   * Strictly decodes a `collie-pair-2:` or `collie-pair-3:` offer into its equivalent
   * `collie_pairing_transport` JSON representation so callers can reuse [PairingTransport.parse] unchanged.
   */
  fun decodeToTransportJson(input: String): String {
    if (input.startsWith('\uFEFF')) invalid()
    val trimmed = input.trim()
    if (trimmed.length > MAX_ENCODED_CHARS) invalid()
    val (prefix, expectedVersion) = when {
      trimmed.startsWith(PREFIX) -> PREFIX to VERSION_V2
      trimmed.startsWith(PREFIX_V3) -> PREFIX_V3 to VERSION_V3
      else -> invalid()
    }
    val body = trimmed.substring(prefix.length)
    if (body.isEmpty() || !unpaddedBase64Url.matches(body)) invalid()

    val bytes = try {
      b64Decoder.decode(body)
    } catch (_: IllegalArgumentException) {
      invalid()
    }
    // Reject non-canonical trailing bits in the final base64url character.
    if (b64Encoder.encodeToString(bytes) != body) invalid()
    if (bytes.size < FIXED_HEADER_BYTES) invalid()

    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
    if (buffer.get() != expectedVersion) invalid()
    val flags = buffer.get().toInt() and 0xFF
    if ((flags and KNOWN_FLAGS.inv()) != 0) invalid()

    val addReceiver = (flags and FLAG_ADD_RECEIVER) != 0
    val hasProviderOrigin = (flags and FLAG_HAS_PROVIDER_ORIGIN) != 0
    val hasSubmitUrl = (flags and FLAG_HAS_SUBMIT_URL) != 0
    if (addReceiver && hasSubmitUrl) invalid()

    val sessionUuid = UUID(buffer.long, buffer.long).toString()
    val expiresAt = buffer.long
    if (expiresAt !in 1..MAX_EXPIRES_AT) invalid()

    val vapidKey = readFixed(buffer, VAPID_KEY_BYTES)
    val serverKey = readFixed(buffer, SERVER_KEY_BYTES)

    val provAddress: String?
    val bridgeDeviceId: Int?
    val accountTag: String?
    if (addReceiver) {
      if (buffer.remaining() < 4) invalid()
      val deviceId = buffer.int
      if (deviceId < 2) invalid()
      provAddress = null
      bridgeDeviceId = deviceId
      accountTag = if (expectedVersion == VERSION_V3) {
        b64Encoder.encodeToString(readFixed(buffer, ACCOUNT_TAG_BYTES))
      } else {
        null
      }
    } else {
      val provLen = readU8(buffer)
      if (provLen !in 1..MAX_PROV_BYTES) invalid()
      val provBytes = readFixed(buffer, provLen)
      val addr = decodeStrictUtf8(provBytes)
      if (!PairingTransport.isSignalProvisioningAddress(addr)) invalid()
      provAddress = addr
      bridgeDeviceId = null
      accountTag = null
    }

    val hostLabelLen = readU8(buffer)
    if (hostLabelLen !in 1..MAX_LABEL_BYTES) invalid()
    val hostLabel = decodeStrictUtf8(readFixed(buffer, hostLabelLen))

    val providerOrigin = if (hasProviderOrigin) {
      val len = readU16(buffer)
      if (len !in 1..MAX_URL_BYTES) invalid()
      decodeStrictUtf8(readFixed(buffer, len))
    } else {
      null
    }

    val submitUrl = if (hasSubmitUrl) {
      val len = readU16(buffer)
      if (len !in 1..MAX_URL_BYTES) invalid()
      decodeStrictUtf8(readFixed(buffer, len))
    } else {
      null
    }

    if (buffer.hasRemaining()) invalid()

    val offer = mapper.createObjectNode().apply {
      put("pairing_version", 1)
      put("session_id", sessionUuid)
      put("intent", if (addReceiver) "add_receiver" else "pair_bridge")
      put("expires_at", expiresAt)
      put("host_label", hostLabel)
      if (providerOrigin != null) put("provider_origin", providerOrigin)
      put("vapid_public_key", b64Encoder.encodeToString(vapidKey))
      put("server_public_key", b64Encoder.encodeToString(serverKey))
    }
    val envelope = mapper.createObjectNode().apply {
      put("collie_pairing_transport", expectedVersion.toInt())
      if (addReceiver) {
        put("bridge_device_id", bridgeDeviceId!!)
        put("signal_bridge_submit", true)
        if (accountTag != null) put("account_tag", accountTag)
      } else {
        put("signal_provisioning_uuid", provAddress!!)
        if (submitUrl != null) put("submit_url", submitUrl)
      }
      set<com.fasterxml.jackson.databind.JsonNode>("offer", offer)
    }
    return mapper.writeValueAsString(envelope)
  }

  /**
   * Encodes a valid `collie_pairing_transport` v2 or v3 offer into `collie-pair-2:<base64url>`
   * or `collie-pair-3:<base64url>` (when [PairingTransport.Scan.accountTag] is present).
   */
  fun encodeFromScan(scan: PairingTransport.Scan): String {
    val offer = scan.offer
    val addReceiver = when (offer.intent) {
      "pair_bridge" -> false
      "add_receiver" -> true
      else -> invalid()
    }
    val tagBytes = scan.accountTag?.let { tag ->
      if (!addReceiver) invalid()
      PairingTransport.decodeAccountTagBytes(tag) ?: invalid()
    }
    val prefix = if (tagBytes != null) PREFIX_V3 else PREFIX
    val version = if (tagBytes != null) VERSION_V3 else VERSION_V2
    val providerBytes = offer.providerOrigin?.toByteArray(StandardCharsets.UTF_8)
    val submitBytes = scan.submitUrl?.toString()?.toByteArray(StandardCharsets.UTF_8)
    val hostBytes = offer.hostLabel.toByteArray(StandardCharsets.UTF_8)
    if (hostBytes.size !in 1..MAX_LABEL_BYTES) invalid()
    if (providerBytes != null && providerBytes.size !in 1..MAX_URL_BYTES) invalid()
    if (submitBytes != null && submitBytes.size !in 1..MAX_URL_BYTES) invalid()

    val vapidKey = b64Decoder.decode(offer.vapidPublicKey)
    val serverKey = b64Decoder.decode(offer.serverPublicKey)
    if (vapidKey.size != VAPID_KEY_BYTES || serverKey.size != SERVER_KEY_BYTES) invalid()

    val uuid = UUID.fromString(offer.sessionId)
    var flags = 0
    if (addReceiver) flags = flags or FLAG_ADD_RECEIVER
    if (providerBytes != null) flags = flags or FLAG_HAS_PROVIDER_ORIGIN
    if (submitBytes != null) flags = flags or FLAG_HAS_SUBMIT_URL

    val routeBytes: ByteArray
    if (addReceiver) {
      if (submitBytes != null) invalid()
      val deviceId = scan.bridgeDeviceId ?: invalid()
      if (deviceId < 2 || !scan.signalBridgeSubmit) invalid()
      routeBytes = ByteBuffer.allocate(4 + (tagBytes?.size ?: 0))
        .order(ByteOrder.BIG_ENDIAN)
        .putInt(deviceId)
        .apply { if (tagBytes != null) put(tagBytes) }
        .array()
    } else {
      val prov = scan.signalProvisioningAddress ?: invalid()
      if (!PairingTransport.isSignalProvisioningAddress(prov)) invalid()
      val provBytes = prov.toByteArray(StandardCharsets.US_ASCII)
      if (provBytes.size !in 1..MAX_PROV_BYTES) invalid()
      routeBytes = ByteArray(1 + provBytes.size)
      routeBytes[0] = provBytes.size.toByte()
      System.arraycopy(provBytes, 0, routeBytes, 1, provBytes.size)
    }

    val totalSize = FIXED_HEADER_BYTES +
      routeBytes.size +
      1 + hostBytes.size +
      (providerBytes?.let { 2 + it.size } ?: 0) +
      (submitBytes?.let { 2 + it.size } ?: 0)

    val out = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN)
    out.put(version)
    out.put(flags.toByte())
    out.putLong(uuid.mostSignificantBits)
    out.putLong(uuid.leastSignificantBits)
    out.putLong(offer.expiresAt)
    out.put(vapidKey)
    out.put(serverKey)
    out.put(routeBytes)
    out.put(hostBytes.size.toByte())
    out.put(hostBytes)
    if (providerBytes != null) {
      out.putShort(providerBytes.size.toShort())
      out.put(providerBytes)
    }
    if (submitBytes != null) {
      out.putShort(submitBytes.size.toShort())
      out.put(submitBytes)
    }
    return prefix + b64Encoder.encodeToString(out.array())
  }

  private fun readU8(buffer: ByteBuffer): Int {
    if (!buffer.hasRemaining()) invalid()
    return buffer.get().toInt() and 0xFF
  }

  private fun readU16(buffer: ByteBuffer): Int {
    if (buffer.remaining() < 2) invalid()
    return buffer.short.toInt() and 0xFFFF
  }

  private fun readFixed(buffer: ByteBuffer, count: Int): ByteArray {
    if (buffer.remaining() < count) invalid()
    val bytes = ByteArray(count)
    buffer.get(bytes)
    return bytes
  }

  private fun decodeStrictUtf8(bytes: ByteArray): String = try {
    StandardCharsets.UTF_8.newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
      .decode(ByteBuffer.wrap(bytes))
      .toString()
  } catch (_: CharacterCodingException) {
    invalid()
  }

  private fun invalid(): Nothing = throw EnrollmentFile.Invalid("invalid_offer")
}
