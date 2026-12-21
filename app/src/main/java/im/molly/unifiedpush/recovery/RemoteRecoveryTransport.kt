/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/** Blocking device-only HTTPS calls. Construct from sealed enrollment, never from a push. */
internal class RemoteRecoveryTransport(
  origin: String,
  private val accountId: String,
  private val receiverId: String,
  private val installationId: String,
  private val generation: Long,
  private val sign: (ByteArray) -> ByteArray,
) {
  private val base = recoveryOrigin(origin)

  /** Null means armed with nothing pending. The caller must verify the envelope and local consent. */
  fun checkPending(): ByteArray? {
    val nonce = ByteArray(16).also(random::nextBytes)
    val transcript = RemoteRecoveryProtocol.encodeCheckTranscript(accountId, receiverId, installationId, generation, nonce)
    val fields = mapOf(
      "account_id" to accountId,
      "receiver_id" to receiverId,
      "nonce" to RemoteRecoveryProtocol.encodeCanonicalBase64Url(nonce),
    )
    val reply = post("check-pending", transcript, fields)
    val pending = reply.path("pending")
    if (reply.path("reachability").textValue() != "armed" || !pending.isBoolean ||
      reply.path("messaging_access_restored") != mapper.nodeFactory.booleanNode(false)) {
      throw IOException("Recovery check unavailable")
    }
    if (!pending.booleanValue()) return null
    val envelope = reply.path("envelope")
    if (!envelope.isObject || reply.path("action").textValue() != "erase" ||
      reply.path("delivery_mode").textValue() != "until_reconnect") {
      throw IOException("Unexpected recovery response")
    }
    return mapper.writeValueAsBytes(envelope)
  }

  /** Acknowledges a decision, never proof of completed erasure. */
  fun acknowledge(commandId: String, outcome: String) {
    require(outcome in setOf("accepted", "rejected", "failed"))
    val transcript = RemoteRecoveryProtocol.encodeAckTranscript(commandId, installationId, generation, outcome)
    val reply = post("ack", transcript, mapOf("command_id" to commandId, "outcome" to outcome))
    if (reply.path("state").textValue() != "acked" || reply.path("command_id").textValue() != commandId ||
      reply.path("outcome").textValue() != outcome) {
      throw IOException("Recovery acknowledgment mismatch")
    }
  }

  private fun post(endpoint: String, transcript: ByteArray, fields: Map<String, Any>): JsonNode {
    val body = fields + mapOf(
      "installation_id" to installationId,
      "generation" to generation,
      "device_signature" to RemoteRecoveryProtocol.encodeCanonicalBase64Url(sign(transcript)),
    )
    val request = Request.Builder()
      .url(base.newBuilder().addPathSegments("v1/recovery/$endpoint").build())
      .post(mapper.writeValueAsBytes(body).toRequestBody("application/json".toMediaType()))
      .build()
    client.newCall(request).execute().use { response ->
      if (response.code != 200) throw IOException("Recovery request failed (${response.code})")
      val bytes = response.peekBody(8193L).bytes()
      if (bytes.size > 8192) throw IOException("Oversized recovery response")
      return mapper.readTree(bytes)
    }
  }

  companion object {
    fun recoveryOrigin(origin: String) = origin.toHttpUrl().also {
      val uri = URI(origin)
      require(it.isHttps && uri.host != null && uri.rawUserInfo == null)
      require(uri.rawPath in setOf("", "/") && uri.rawQuery == null && uri.rawFragment == null)
    }

    private val random = SecureRandom()
    private val mapper = ObjectMapper(JsonFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION))
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private val client = OkHttpClient.Builder()
      .followRedirects(false)
      .followSslRedirects(false)
      .retryOnConnectionFailure(false)
      .callTimeout(10, TimeUnit.SECONDS)
      .build()
  }
}
