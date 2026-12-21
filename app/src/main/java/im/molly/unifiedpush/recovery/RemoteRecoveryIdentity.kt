/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.spec.PKCS8EncodedKeySpec

/** Installation-local signing identity. Never include it in backups or messaging enrollment. */
class RemoteRecoveryIdentity private constructor(
  val accountId: String,
  val receiverId: String,
  val origin: String,
  private val publicKey: ByteArray,
  private val privateKey: PrivateKey,
) {
  init {
    require(RemoteRecoveryProtocol.isValidUuidV4(accountId) && RemoteRecoveryProtocol.isValidUuidV4(receiverId))
    RemoteRecoveryTransport.recoveryOrigin(origin)
    require(publicKey.size == 32)
  }

  val fingerprint: String get() = RemoteRecoveryProtocol.publicKeyFingerprint(publicKey)

  internal fun transport(installationId: String, generation: Long) =
    RemoteRecoveryTransport(origin, accountId, receiverId, installationId, generation) {
      RemoteRecoveryProtocol.signEd25519(privateKey, it)
    }

  /** The exported document contains public information only. Reachability comes from a later phone check. */
  internal fun receipt(
    product: String,
    installationId: String,
    generation: Long,
    controllerPublicKey: String,
    eraseAllowed: Boolean,
    eraseAfterUnlinkConsented: Boolean,
  ): String {
    require(!eraseAfterUnlinkConsented || eraseAllowed)
    val controller = requireNotNull(RemoteRecoveryProtocol.parseCanonicalPublicKey(controllerPublicKey))
    val transcript = RemoteRecoveryProtocol.encodeReceiptTranscript(
      accountId, receiverId, product, installationId, generation, controller,
      eraseAllowed, eraseAfterUnlinkConsented, "unreachable",
    )
    val signature = RemoteRecoveryProtocol.signEd25519(privateKey, transcript)
    require(RemoteRecoveryProtocol.verifyEd25519(publicKey, transcript, signature))
    return JsonNodeFactory.instance.objectNode().apply {
      put("protocol", RemoteRecoveryProtocol.PROTOCOL_DISCRIMINANT)
      put("account_id", accountId)
      put("receiver_id", receiverId)
      put("product", product)
      put("installation_id", installationId)
      put("enrollment_generation", generation)
      put("controller_public_key", controllerPublicKey)
      put("device_public_key", RemoteRecoveryProtocol.encodeCanonicalBase64Url(publicKey))
      put("device_signature", RemoteRecoveryProtocol.encodeCanonicalBase64Url(signature))
      put("erase_allowed", eraseAllowed)
      put("erase_after_unlink_consented", eraseAfterUnlinkConsented)
      put("reachability", "unreachable")
      putArray("capabilities").add(RemoteRecoveryProtocol.PROTOCOL_DISCRIMINANT)
    }.toString()
  }

  /** Private input to the existing Keystore-sealed state serializer only. */
  internal fun toSealedState(): JsonNode = JsonNodeFactory.instance.objectNode().apply {
    put("account_id", accountId)
    put("receiver_id", receiverId)
    put("origin", origin)
    put("public_key", publicKey)
    put("private_key", privateKey.encoded)
  }

  companion object {
    internal fun generate(accountId: String, receiverId: String, origin: String): RemoteRecoveryIdentity {
      val generator = RemoteRecoveryProtocol.conscryptEd25519Provider?.let { KeyPairGenerator.getInstance("Ed25519", it) }
        ?: KeyPairGenerator.getInstance("Ed25519")
      val pair = generator.generateKeyPair()
      val encoded = pair.public.encoded
      val prefix = RemoteRecoveryProtocol.ED25519_SPKI_PREFIX
      require(encoded.size == prefix.size + 32 && encoded.copyOf(prefix.size).contentEquals(prefix))
      return RemoteRecoveryIdentity(accountId, receiverId, origin, encoded.copyOfRange(prefix.size, encoded.size), pair.private)
    }

    internal fun restore(node: JsonNode): RemoteRecoveryIdentity {
      val factory = RemoteRecoveryProtocol.conscryptEd25519Provider?.let { KeyFactory.getInstance("Ed25519", it) }
        ?: KeyFactory.getInstance("Ed25519")
      return RemoteRecoveryIdentity(
        requireNotNull(node.path("account_id").textValue()),
        requireNotNull(node.path("receiver_id").textValue()),
        requireNotNull(node.path("origin").textValue()),
        requireNotNull(node.path("public_key").binaryValue()),
        factory.generatePrivate(PKCS8EncodedKeySpec(requireNotNull(node.path("private_key").binaryValue()))),
      )
    }
  }
}
