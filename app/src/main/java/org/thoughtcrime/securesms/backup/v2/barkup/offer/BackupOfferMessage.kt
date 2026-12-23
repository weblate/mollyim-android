/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup.offer

import com.fasterxml.jackson.databind.JsonNode
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupOffer
import org.thoughtcrime.securesms.backup.v2.barkup.barkupJson
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.DateTimeException
import java.time.Instant

/**
 * One `backup-offer/v1` message, as `contracts/backup-offer/v1` in https://github.com/0cwa/colliesocket defines it.
 * These are pure functions. Nothing here logs or repeats its input, because [offer] holds a one-time token.
 */
internal class BackupOfferMessage private constructor(
  val offerId: String,
  val receiverId: String,
  val instance: String,
  val epoch: Long,
  val importId: String,
  val issuedAt: Long,
  val expiresAt: Long,
  val offer: String
) {
  /** Why a message was dropped. The names are for tests; the phone neither shows nor sends them. */
  enum class Reason {
    LOCKED, REQUESTS_OFF, WRONG_PROTOCOL, INVALID_MESSAGE, RECEIVER_MISMATCH, INVALID_TIME, EXPIRED, CLOCK_ROLLBACK, DUPLICATE,
    TOO_MANY_OFFERS, INVALID_OFFER, BUSY, NOT_SAVED
  }

  class Rejected(val reason: Reason) : IOException("Backup offer rejected: $reason")

  companion object {
    private const val PROTOCOL = "backup-offer/v1"
    private const val MAX_INPUT_BYTES = 3993
    private const val MAX_JSON_BYTES = 3072
    private const val MAX_JSON_INT = 9007199254740991L
    private const val CODE_PREFIX = "collie-backup-offer/v1:confirm\u0000"
    private const val CODES = 1_000_000L

    private val FIELDS = setOf("protocol", "offer_id", "receiver_id", "instance", "subscription_epoch", "import_id", "issued_at", "expires_at", "offer")
    private val PHONE_OFFER_FIELDS = setOf("collie_barkup_pairing", "url", "token", "expires_at", "certificate", "routes")
    private val UUID4 = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    private val INSTANCE = Regex("[A-Za-z0-9._:-]{1,128}")
    private val OFFER_LINE = Regex("\\{[ -~]*\\}")
    private val TUNNEL = Regex("https://((?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?)(?::([1-9][0-9]{0,4}))?")

    /** Whether [bytes] claims to be this protocol, valid or not. Such a message never reaches ordinary push handling. */
    fun isBackupOffer(bytes: ByteArray): Boolean {
      if (bytes.size > MAX_INPUT_BYTES) return false
      return try {
        barkupJson(String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")).path("protocol").textValue() == PROTOCOL
      } catch (_: IOException) {
        // A repeated field stops the strict reader, so fall back to the text. This only ever leads to a drop.
        String(bytes, Charsets.UTF_8).contains("\"$PROTOCOL\"")
      }
    }

    /** Checks everything about the message that does not depend on this phone's state or on what is inside [offer]. */
    fun parse(bytes: ByteArray): BackupOfferMessage {
      val root = try {
        barkupJson(strictText(bytes))
      } catch (_: IOException) {
        throw Rejected(Reason.INVALID_MESSAGE)
      }
      if (!root.isObject) throw Rejected(Reason.INVALID_MESSAGE)
      if (root.path("protocol").textValue() != PROTOCOL) throw Rejected(Reason.WRONG_PROTOCOL)
      if (root.fieldNames().asSequence().toSet() != FIELDS) throw Rejected(Reason.INVALID_MESSAGE)

      return BackupOfferMessage(
        offerId = root.text("offer_id", UUID4),
        receiverId = root.text("receiver_id", UUID4),
        instance = root.text("instance", INSTANCE),
        epoch = root.integer("subscription_epoch", 1),
        importId = root.text("import_id", UUID4),
        issuedAt = root.integer("issued_at", 0),
        expiresAt = root.integer("expires_at", 1),
        offer = root.text("offer", OFFER_LINE)
      )
    }

    /**
     * Checks [line] by the contract's rules, which are narrower than those for a scanned code, and returns what the
     * ordinary pairing code reads from it. Time is checked by the caller.
     */
    fun checkOffer(line: String): Pair<BarkupOffer, Long> {
      try {
        if (!OFFER_LINE.matches(line)) throw Rejected(Reason.INVALID_OFFER)
        val root = barkupJson(line)
        val fields = root.fieldNames().asSequence().toSet()
        if (!fields.containsAll(PHONE_OFFER_FIELDS) || root.path("routes").path(0).textValue() != root.path("url").textValue()) {
          throw Rejected(Reason.INVALID_OFFER)
        }
        if ("tunnel" in fields) {
          val (host, port) = TUNNEL.matchEntire(root.path("tunnel").textValue().orEmpty())?.destructured ?: throw Rejected(Reason.INVALID_OFFER)
          if (host.length > 253 || port.isNotEmpty() && (port == "443" || port.toInt() > 65535)) throw Rejected(Reason.INVALID_OFFER)
        }
        val offer = BarkupOffer.parse(line, Instant.EPOCH)
        val text = root.path("expires_at").textValue()
        val expires = Instant.parse(text)
        // Instant also reads 23:59:60 and 24:00:00, which are not real UTC times here.
        if (expires.toString() != text) throw Rejected(Reason.INVALID_OFFER)
        return offer to expires.epochSecond
      } catch (_: IOException) {
        throw Rejected(Reason.INVALID_OFFER)
      } catch (_: DateTimeException) {
        throw Rejected(Reason.INVALID_OFFER)
      }
    }

    /** The six digits that the computer shows for exactly this [line]. The phone must never show them. */
    fun confirmationCode(line: String): String {
      val digest = MessageDigest.getInstance("SHA-256").digest((CODE_PREFIX + line).toByteArray(Charsets.US_ASCII))
      return java.lang.Long.remainderUnsigned(ByteBuffer.wrap(digest).long, CODES).toString().padStart(6, '0')
    }

    private fun strictText(bytes: ByteArray): String {
      var end = bytes.size
      while (end > 0 && bytes[end - 1] == ' '.code.toByte()) end--
      if (bytes.size > MAX_INPUT_BYTES || end > MAX_JSON_BYTES) throw Rejected(Reason.INVALID_MESSAGE)
      val text = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes, 0, end))
        .toString()
      if (text.startsWith("\uFEFF")) throw Rejected(Reason.INVALID_MESSAGE)
      return text
    }

    private fun JsonNode.text(name: String, pattern: Regex): String {
      return path(name).textValue()?.takeIf(pattern::matches) ?: throw Rejected(Reason.INVALID_MESSAGE)
    }

    private fun JsonNode.integer(name: String, min: Long): Long {
      return path(name).takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()?.takeIf { it in min..MAX_JSON_INT }
        ?: throw Rejected(Reason.INVALID_MESSAGE)
    }
  }
}
