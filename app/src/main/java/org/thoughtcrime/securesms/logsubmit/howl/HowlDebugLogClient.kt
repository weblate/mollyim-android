/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.logsubmit.howl

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.thoughtcrime.securesms.net.Networking
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * HTTP client for `0cwa/collie-howl` `contracts/debug-log/v1` (`POST /v1/logs`).
 *
 * Routes exclusively through Collie's [Networking] SOCKS/proxy and DNS policy, disables redirects
 * and automatic retries, and enforces the 5 MiB ciphertext cap before transmitting any bytes.
 */
class HowlDebugLogClient(
  private val httpClient: OkHttpClient = newHttpClient(),
  private val maxUploadBytes: Int = HowlDebugLogContract.MAX_UPLOAD_BYTES,
  private val allowLoopbackHttp: Boolean = false
) {
  companion object {
    private val OCTET_STREAM = "application/octet-stream".toMediaType()
    private val AGE_HEADER_PREFIX = "age-encryption.org/v1\n".toByteArray(Charsets.US_ASCII)

    @JvmStatic
    fun newHttpClient(): OkHttpClient = OkHttpClient.Builder()
      .socketFactory(Networking.socketFactory)
      .proxySelector(Networking.proxySelectorForSocks)
      .dns(Networking.dns)
      .addInterceptor { chain ->
        if (!Networking.isEnabled) {
          throw IOException("Network is disabled")
        }
        if (Networking.proxy == Networking.DUMMY_PROXY) {
          throw IOException("Proxy socket address not available yet")
        }
        chain.proceed(chain.request())
      }
      .followRedirects(false)
      .followSslRedirects(false)
      .retryOnConnectionFailure(false)
      .connectTimeout(30, TimeUnit.SECONDS)
      .writeTimeout(60, TimeUnit.SECONDS)
      .readTimeout(30, TimeUnit.SECONDS)
      .callTimeout(90, TimeUnit.SECONDS)
      .build()
  }

  /**
   * Uploads pre-sealed age v1 [ciphertext] to [config].endpointUrl with `X-Howl-Key-Id`.
   */
  @Throws(HowlUploadException::class)
  fun upload(config: HowlDropBoxConfig, ciphertext: ByteArray): HowlUploadReceipt {
    // Re-validate endpoint URL, key ID, and ciphertext invariants defensively before touching network.
    val uploadUrl = HowlDebugLogContract.parseUploadEndpointUrl(
      raw = config.endpointUrl.toString(),
      allowLoopbackHttp = allowLoopbackHttp
    )
    val keyId = HowlDebugLogContract.validateKeyId(config.keyId)

    if (ciphertext.isEmpty() || !startsWithAgeHeader(ciphertext)) {
      throw HowlUploadException(
        error = HowlUploadError.INVALID_REQUEST,
        message = "Refusing to upload non-age ciphertext to Howl"
      )
    }
    if (ciphertext.size > maxUploadBytes) {
      throw HowlUploadException(
        error = HowlUploadError.PAYLOAD_TOO_LARGE,
        message = "Ciphertext size ${ciphertext.size} exceeds maximum upload limit $maxUploadBytes"
      )
    }

    val request = Request.Builder()
      .url(uploadUrl)
      .post(ciphertext.toRequestBody(OCTET_STREAM))
      .header(HowlDebugLogContract.HEADER_KEY_ID, keyId)
      .header("Accept", "application/json")
      .header("Accept-Encoding", "identity")
      .build()

    val response = try {
      httpClient.newCall(request).execute()
    } catch (e: HowlUploadException) {
      throw e
    } catch (e: IOException) {
      throw HowlUploadException(
        error = HowlUploadError.NETWORK_ERROR,
        message = "Failed to upload encrypted debug log to Howl",
        cause = e
      )
    }

    response.use { res ->
      when (res.code) {
        201 -> {
          val source = res.body?.source()
            ?: throw HowlUploadException(HowlUploadError.INVALID_RECEIPT, httpStatus = 201, message = "Missing Howl receipt body")
          val tooLarge = try {
            source.request(HowlDebugLogContract.MAX_RECEIPT_RESPONSE_BYTES + 1L)
          } catch (e: IOException) {
            throw HowlUploadException(HowlUploadError.NETWORK_ERROR, httpStatus = 201, message = "Failed reading Howl receipt", cause = e)
          }
          if (tooLarge) {
            throw HowlUploadException(HowlUploadError.INVALID_RECEIPT, httpStatus = 201, message = "Howl receipt exceeds size limit")
          }
          val bodyText = try {
            source.readUtf8()
          } catch (e: IOException) {
            throw HowlUploadException(HowlUploadError.NETWORK_ERROR, httpStatus = 201, message = "Failed reading Howl receipt", cause = e)
          }
          return HowlDebugLogContract.parseReceiptJson(
            rawJson = bodyText,
            ciphertextBytes = ciphertext.size.toLong(),
            endpointHost = uploadUrl.host
          )
        }
        in 300..399 -> throw HowlUploadException(
          error = HowlUploadError.REDIRECT_REJECTED,
          httpStatus = res.code,
          message = "Howl endpoint returned an HTTP redirect (${res.code}), which is disabled"
        )
        400, 415 -> throw HowlUploadException(
          error = HowlUploadError.INVALID_REQUEST,
          httpStatus = res.code,
          message = "Howl endpoint rejected the upload (${res.code})"
        )
        413 -> throw HowlUploadException(
          error = HowlUploadError.PAYLOAD_TOO_LARGE,
          httpStatus = res.code,
          message = "Howl endpoint rejected the payload as too large (413)"
        )
        429 -> throw HowlUploadException(
          error = HowlUploadError.RATE_LIMITED,
          httpStatus = res.code,
          message = "Howl endpoint rate-limited the upload (429)"
        )
        507 -> throw HowlUploadException(
          error = HowlUploadError.SERVER_QUOTA_EXCEEDED,
          httpStatus = res.code,
          message = "Howl endpoint storage quota exceeded (507)"
        )
        else -> throw HowlUploadException(
          error = HowlUploadError.HTTP_ERROR,
          httpStatus = res.code,
          message = "Howl upload failed with HTTP ${res.code}"
        )
      }
    }
  }

  private fun startsWithAgeHeader(bytes: ByteArray): Boolean {
    if (bytes.size < AGE_HEADER_PREFIX.size) return false
    for (i in AGE_HEADER_PREFIX.indices) {
      if (bytes[i] != AGE_HEADER_PREFIX[i]) return false
    }
    return true
  }
}
