/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.PKCS8EncodedKeySpec

/**
 * This phone's pairing with the owner's computer. Kept only in the encrypted database.
 *
 * [generation] rises with every change of permissions and [sequence] with every change at all, so the computer can
 * tell a newer offer from an older one.
 */
data class RemoteErasePairing(
  val accountId: String,
  val product: String,
  val installationId: String,
  val label: String,
  val controllerPublicKey: String,
  val devicePublicKey: String,
  val devicePrivateKey: String,
  val pairingSecret: String,
  val generation: Long = 1,
  val sequence: Long = 1,
  val lockAllowed: Boolean = false,
  val eraseAllowed: Boolean = false,
  val endpoint: String? = null,
  val p256dh: String? = null,
  val auth: String? = null,
  val sentSequence: Long = 0,
  val sentAt: Long = 0,
  val confirmedSequence: Long = 0,
  /** The user removed the pairing, but the computer has not been told yet. */
  val removed: Boolean = false,
) {
  @get:JsonIgnore
  val isConfirmed: Boolean get() = confirmedSequence == sequence

  @get:JsonIgnore
  val hasAddress: Boolean get() = endpoint != null && p256dh != null && auth != null

  /** Nothing was ever allowed, so the computer has nothing to know about. */
  @get:JsonIgnore
  val isWorthSending: Boolean get() = hasAddress && (lockAllowed || eraseAllowed || sentSequence > 0)

  fun allows(action: RemoteRecoveryProtocol.Action): Boolean =
    if (action == RemoteRecoveryProtocol.Action.LOCK) lockAllowed else eraseAllowed

  /** New permissions always come with a new secret, so nothing sent for the old ones is recognized. */
  fun withPermissions(lock: Boolean, erase: Boolean): RemoteErasePairing = copy(
    lockAllowed = lock,
    eraseAllowed = erase,
    pairingSecret = newSecret(),
    generation = Math.addExact(generation, 1),
    sequence = Math.addExact(sequence, 1),
  )

  fun withAddress(endpoint: String, p256dh: String, auth: String): RemoteErasePairing =
    if (endpoint == this.endpoint && p256dh == this.p256dh && auth == this.auth) {
      this
    } else {
      copy(endpoint = endpoint, p256dh = p256dh, auth = auth, sequence = Math.addExact(sequence, 1))
    }

  /** Null for an action that is not allowed. */
  fun digest(action: RemoteRecoveryProtocol.Action): ByteArray? = if (allows(action)) {
    RemoteEraseProtocol.commitment(decode(pairingSecret), action, product, installationId, generation, decode(controllerPublicKey))
  } else {
    null
  }

  fun signedOffer(): String? {
    val offer = RemoteEraseProtocol.Offer(
      accountId, product, installationId, generation, sequence, label, controllerPublicKey, devicePublicKey, pairingSecret,
      lockAllowed, eraseAllowed, endpoint ?: return null, p256dh ?: return null, auth ?: return null,
    )
    val factory = RemoteRecoveryProtocol.conscryptEd25519Provider?.let { KeyFactory.getInstance("Ed25519", it) } ?: KeyFactory.getInstance("Ed25519")
    val key = factory.generatePrivate(PKCS8EncodedKeySpec(decode(devicePrivateKey)))
    return offer.toJson(RemoteRecoveryProtocol.signEd25519(key, offer.transcript()))
  }

  @JsonIgnore
  fun deviceFingerprint(): String = RemoteRecoveryProtocol.publicKeyFingerprint(decode(devicePublicKey))

  @JsonIgnore
  fun controllerFingerprint(): String = RemoteRecoveryProtocol.publicKeyFingerprint(decode(controllerPublicKey))

  fun serialize(): String = mapper.writeValueAsString(this)

  override fun toString(): String = "RemoteErasePairing(generation=$generation, sequence=$sequence)"

  internal sealed interface ParseResult {
    data object Absent : ParseResult
    data object Malformed : ParseResult
    data class Loaded(val pairing: RemoteErasePairing) : ParseResult
  }

  companion object {
    private val mapper = jacksonObjectMapper()

    internal fun parseResult(text: String?): ParseResult {
      if (text == null) return ParseResult.Absent
      if (text.isBlank()) return ParseResult.Malformed
      val parsed = runCatching { mapper.readValue<RemoteErasePairing>(text) }.getOrNull() ?: return ParseResult.Malformed
      val valid = parsed.accountId.isNotBlank() &&
        parsed.product.isNotBlank() &&
        RemoteRecoveryProtocol.isValidUuidV4(parsed.installationId) &&
        parsed.generation >= 1L &&
        parsed.sequence >= 1L &&
        RemoteRecoveryProtocol.parseCanonicalPublicKey(parsed.controllerPublicKey) != null &&
        RemoteRecoveryProtocol.parseCanonicalPublicKey(parsed.devicePublicKey) != null &&
        RemoteRecoveryProtocol.decodeCanonicalBase64Url(parsed.pairingSecret)?.size == RemoteEraseProtocol.SECRET_BYTES
      return if (valid) ParseResult.Loaded(parsed) else ParseResult.Malformed
    }

    fun parse(text: String?): RemoteErasePairing? = (parseResult(text) as? ParseResult.Loaded)?.pairing

    fun create(accountId: String, label: String, controllerPublicKey: String, product: String = RemoteRecoveryProtocol.expectedProduct()): RemoteErasePairing? {
      val controller = RemoteRecoveryProtocol.parseCanonicalPublicKey(controllerPublicKey.trim()) ?: return null
      val generator = RemoteRecoveryProtocol.conscryptEd25519Provider?.let { KeyPairGenerator.getInstance("Ed25519", it) }
        ?: KeyPairGenerator.getInstance("Ed25519")
      val pair = generator.generateKeyPair()
      return RemoteErasePairing(
        accountId = accountId,
        product = product,
        installationId = RemoteRecoveryProtocol.newUuidV4(),
        label = label.filter { it in ' '..'~' }.take(64).trim(),
        controllerPublicKey = RemoteRecoveryProtocol.encodeCanonicalBase64Url(controller),
        devicePublicKey = RemoteRecoveryProtocol.encodeCanonicalBase64Url(pair.public.encoded.takeLast(32).toByteArray()),
        devicePrivateKey = RemoteRecoveryProtocol.encodeCanonicalBase64Url(pair.private.encoded),
        pairingSecret = newSecret(),
      )
    }

    private fun newSecret(): String =
      RemoteRecoveryProtocol.encodeCanonicalBase64Url(ByteArray(RemoteEraseProtocol.SECRET_BYTES).also(SecureRandom()::nextBytes))

    private fun decode(value: String): ByteArray = checkNotNull(RemoteRecoveryProtocol.decodeCanonicalBase64Url(value))
  }
}
