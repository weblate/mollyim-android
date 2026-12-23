/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup.offer

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import im.molly.unifiedpush.receiver.EncryptedPush.ReplayState

/** The contract's made-up offer and message, copied from CollieSocket. */
internal object BackupOfferFixtures {
  const val DIRECTORY = "/colliesocket-backup-offer-v1"
  val mapper = ObjectMapper()

  val line: String = text("fixtures/offer.json").removeSuffix("\n")
  val message = json("fixtures/message.json") as ObjectNode
  val now: Long = json("fixtures/message-cases.json")["now"].asLong()
  val expiresAt: Long = message["expires_at"].asLong()
  val number: String = json("fixtures/confirmation-codes.json")["vectors"].first { it["offer"].asText() == line }["confirmation_code"].asText()
  val wrongNumber: String = ((number.toInt() + 1) % 1_000_000).toString().padStart(6, '0')

  fun text(path: String): String = checkNotNull(javaClass.getResourceAsStream("$DIRECTORY/$path")).use { it.readBytes().toString(Charsets.UTF_8) }

  fun json(path: String): JsonNode = mapper.readTree(text(path))

  /** Applies one case of a case file to [base], whose original text is [original]. */
  fun change(base: ObjectNode, original: String, placeholder: String, case: JsonNode): String {
    case["raw"]?.takeIf { it.isTextual }?.let { return it.asText().replace(placeholder, original) }
    val changed = base.deepCopy()
    case["set"]?.fields()?.forEach { (name, value) -> changed.set<JsonNode>(name, value) }
    case["remove"]?.takeIf { it.isTextual }?.let { changed.remove(it.asText()) }
    return mapper.writeValueAsString(changed)
  }

  fun offerId(index: Int): String = "00000000-0000-4000-8000-${index.toString(16).padStart(12, '0')}"

  fun message(index: Int, changes: ObjectNode.() -> Unit = {}): ByteArray {
    return mapper.writeValueAsBytes(message.deepCopy().put("offer_id", offerId(index)).apply(changes))
  }

  fun owner(account: String = "account:1"): BackupOfferGate.Owner {
    return BackupOfferGate.Owner(
      account = account,
      receiverId = message["receiver_id"].asText(),
      instance = message["instance"].asText(),
      epoch = message["subscription_epoch"].asLong(),
      importId = message["import_id"].asText()
    )
  }

  /** A phone whose state the test can see and change. */
  class FakePhone : BackupOfferGate.Phone {
    var locked = false
    var allowed = true
    var currentOwner: BackupOfferGate.Owner? = BackupOfferFixtures.owner()
    var time = now
    var highWater: Long? = 0L
    var seen: List<ReplayState.Seen>? = emptyList()
    var canSave = true
    val notified = mutableListOf<String>()
    var notificationVisible = false

    override fun isLocked() = locked
    override fun acceptsOffers() = allowed
    override fun owner() = currentOwner
    override fun now() = time
    override fun clockHighWater() = highWater
    override fun seenOffers() = seen
    override fun commit(clockHighWater: Long, seenOffers: List<ReplayState.Seen>): Boolean {
      if (!canSave) return false
      highWater = clockHighWater
      seen = seenOffers
      return true
    }

    override fun offerArrived(offerId: String, expiresAt: Long) {
      notified += offerId
      notificationVisible = true
    }

    override fun offerGone() {
      notificationVisible = false
    }
  }
}
