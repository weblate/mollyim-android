/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.logsubmit.howl

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.Locale

/**
 * Validated configuration for an opt-in Collie Howl encrypted debug-log upload.
 */
data class HowlDropBoxConfig(
  @JvmField val endpointUrl: HttpUrl,
  @JvmField val recipient: String,
  @JvmField val keyId: String
)

/**
 * Receipt returned by `POST /v1/logs` on a Collie Howl drop box.
 */
data class HowlUploadReceipt(
  @JvmField val id: String,
  @JvmField val expiresAtSeconds: Long,
  @JvmField val ciphertextBytes: Long,
  @JvmField val endpointHost: String
)

/**
 * Categorized client-side and wire-protocol errors for Howl debug-log uploads.
 */
enum class HowlUploadError {
  FEATURE_DISABLED,
  INVALID_CONFIG,
  PAYLOAD_TOO_LARGE,
  REDIRECT_REJECTED,
  RATE_LIMITED,
  SERVER_QUOTA_EXCEEDED,
  INVALID_REQUEST,
  NETWORK_ERROR,
  HTTP_ERROR,
  INVALID_RECEIPT,
  SEALING_ERROR,
  CANCELLED
}

/**
 * Typed IOException carrying a [HowlUploadError] classification and optional HTTP status code.
 */
class HowlUploadException(
  val error: HowlUploadError,
  val httpStatus: Int? = null,
  message: String,
  cause: Throwable? = null
) : IOException(message, cause)

/**
 * Java-friendly result wrapper returned by [org.thoughtcrime.securesms.logsubmit.SubmitDebugLogRepository].
 */
data class HowlUploadResult(
  @JvmField val receipt: HowlUploadReceipt?,
  @JvmField val error: HowlUploadError?,
  @JvmField val httpStatus: Int?
) {
  val isSuccess: Boolean
    get() = receipt != null && error == null

  companion object {
    @JvmStatic
    fun success(receipt: HowlUploadReceipt): HowlUploadResult =
      HowlUploadResult(receipt = receipt, error = null, httpStatus = 201)

    @JvmStatic
    @JvmOverloads
    fun failure(error: HowlUploadError, httpStatus: Int? = null): HowlUploadResult =
      HowlUploadResult(receipt = null, error = error, httpStatus = httpStatus)
  }
}

/**
 * Wire contract constants and strict validators pinned to `0cwa/collie-howl`
 * `contracts/debug-log/v1`.
 */
object HowlDebugLogContract {
  const val CONTRACT_VERSION = "debug-log/v1"
  const val CONTRACT_COMMIT = "f9572b40eb0cfa9ff02825ca07858baa4b900f52"
  const val MAX_UPLOAD_BYTES = 5 * 1024 * 1024
  const val HEADER_KEY_ID = "X-Howl-Key-Id"
  const val LOGS_PATH_SUFFIX = "/v1/logs"
  const val MAX_RECEIPT_RESPONSE_BYTES = 16 * 1024L
  const val MIN_RECEIPT_EXPIRES_AT_SECONDS = 1L
  const val MAX_RECEIPT_EXPIRES_AT_SECONDS = 253_402_300_799L // 9999-12-31T23:59:59Z

  private val KEY_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
  private val RECEIPT_ID_REGEX = Regex("^collie-log-[a-z0-9-]{1,117}$")
  private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1")

  private val JSON_MAPPER: ObjectMapper = ObjectMapper()
    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

  /**
   * Validates and normalizes a Howl drop-box upload URL to `.../v1/logs`.
   *
   * Enforces HTTPS only unless [allowLoopbackHttp] is explicitly enabled for local debug loopback
   * hosts (`127.0.0.1`, `::1`, `localhost`). Rejects embedded credentials, queries, fragments,
   * whitespace, control characters, and backslashes.
   */
  @JvmStatic
  @JvmOverloads
  @Throws(HowlUploadException::class)
  fun parseUploadEndpointUrl(raw: String, allowLoopbackHttp: Boolean = false): HttpUrl {
    if (raw.isEmpty() ||
      raw.contains('@') ||
      raw.contains('\\') ||
      raw.any { it.isWhitespace() || it.isISOControl() }
    ) {
      throw HowlUploadException(HowlUploadError.INVALID_CONFIG, message = "Invalid Howl endpoint URL")
    }

    val url = raw.toHttpUrlOrNull()
      ?: throw HowlUploadException(HowlUploadError.INVALID_CONFIG, message = "Invalid Howl endpoint URL")

    val hostLower = url.host.lowercase(Locale.US)
    val allowedScheme = url.isHttps || (allowLoopbackHttp && url.scheme == "http" && hostLower in LOOPBACK_HOSTS)
    if (!allowedScheme ||
      url.query != null ||
      url.fragment != null ||
      url.encodedUsername.isNotEmpty() ||
      url.encodedPassword.isNotEmpty()
    ) {
      throw HowlUploadException(
        HowlUploadError.INVALID_CONFIG,
        message = "Howl requires an HTTPS URL without credentials, query parameters, or fragments"
      )
    }

    val trimmedPath = url.encodedPath.trimEnd('/')
    val normalizedPath = when {
      trimmedPath.endsWith(LOGS_PATH_SUFFIX) -> trimmedPath
      trimmedPath.endsWith("/v1") -> "$trimmedPath/logs"
      trimmedPath.isEmpty() -> LOGS_PATH_SUFFIX
      else -> "$trimmedPath$LOGS_PATH_SUFFIX"
    }
    return url.newBuilder().encodedPath(normalizedPath).build()
  }

  /**
   * Validates the `X-Howl-Key-Id` header value against the contract syntax:
   * 1–64 ASCII letters, digits, underscores, or hyphens.
   */
  @JvmStatic
  @Throws(HowlUploadException::class)
  fun validateKeyId(raw: String): String {
    val trimmed = raw.trim()
    if (!KEY_ID_REGEX.matches(trimmed)) {
      throw HowlUploadException(
        HowlUploadError.INVALID_CONFIG,
        message = "X-Howl-Key-Id must be 1 to 64 ASCII letters, digits, underscores, or hyphens"
      )
    }
    return trimmed
  }

  /**
   * Validates a full Howl drop-box configuration (endpoint URL, age v1 X25519 recipient, and
   * `X-Howl-Key-Id`). If [keyId] is null or blank, defaults to the validated [recipient] string
   * to match `collie-howl keygen`.
   */
  @JvmStatic
  @JvmOverloads
  @Throws(HowlUploadException::class)
  fun validateConfig(
    endpointUrl: String,
    recipient: String,
    keyId: String? = null,
    allowLoopbackHttp: Boolean = false
  ): HowlDropBoxConfig {
    val parsedUrl = parseUploadEndpointUrl(endpointUrl, allowLoopbackHttp = allowLoopbackHttp)
    val trimmedRecipient = recipient.trim()
    try {
      AgeX25519.validateRecipient(trimmedRecipient)
    } catch (e: IllegalArgumentException) {
      throw HowlUploadException(
        HowlUploadError.INVALID_CONFIG,
        message = "Invalid age v1 X25519 recipient public key",
        cause = e
      )
    }
    val effectiveKeyId = validateKeyId(if (keyId.isNullOrBlank()) trimmedRecipient else keyId)
    return HowlDropBoxConfig(
      endpointUrl = parsedUrl,
      recipient = trimmedRecipient,
      keyId = effectiveKeyId
    )
  }

  /**
   * Strictly parses the `201 Created` JSON receipt `{ "id": "collie-log-...", "expires_at": <unix_seconds> }`.
   */
  @JvmStatic
  @Throws(HowlUploadException::class)
  fun parseReceiptJson(
    rawJson: String,
    ciphertextBytes: Long,
    endpointHost: String
  ): HowlUploadReceipt {
    val node = try {
      JSON_MAPPER.readTree(rawJson)
    } catch (_: IOException) {
      throw HowlUploadException(HowlUploadError.INVALID_RECEIPT, message = "Malformed Howl receipt JSON")
    }

    if (node == null || !node.isObject) {
      throw HowlUploadException(HowlUploadError.INVALID_RECEIPT, message = "Howl receipt must be a JSON object")
    }

    val idNode = node.get("id")
    val expiresNode = node.get("expires_at")
    val id = idNode?.takeIf { it.isTextual }?.asText()
      ?: throw HowlUploadException(HowlUploadError.INVALID_RECEIPT, message = "Missing Howl receipt id")
    if (!RECEIPT_ID_REGEX.matches(id)) {
      throw HowlUploadException(HowlUploadError.INVALID_RECEIPT, message = "Invalid Howl receipt id")
    }
    if (expiresNode == null || !expiresNode.isIntegralNumber || !expiresNode.canConvertToLong()) {
      throw HowlUploadException(HowlUploadError.INVALID_RECEIPT, message = "Missing or invalid Howl receipt expires_at")
    }
    val expiresAt = expiresNode.asLong()
    if (expiresAt !in MIN_RECEIPT_EXPIRES_AT_SECONDS..MAX_RECEIPT_EXPIRES_AT_SECONDS) {
      throw HowlUploadException(HowlUploadError.INVALID_RECEIPT, message = "Out-of-range Howl receipt expires_at")
    }

    return HowlUploadReceipt(
      id = id,
      expiresAtSeconds = expiresAt,
      ciphertextBytes = ciphertextBytes,
      endpointHost = endpointHost
    )
  }
}
