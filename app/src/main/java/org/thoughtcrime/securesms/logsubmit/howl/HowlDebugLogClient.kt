/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.logsubmit.howl

import okhttp3.Call
import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupDns
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupNetworkPolicy
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupSocketFactory
import org.thoughtcrime.securesms.net.Networking
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * HTTP client for `0cwa/collie-howl` `contracts/debug-log/v1` (`POST /v1/logs`).
 *
 * Routes exclusively through Collie's [Networking] SOCKS/proxy and DNS policy via
 * [BarkupNetworkPolicy], disables redirects and automatic retries, enforces modern TLS when
 * loopback HTTP is disabled, and enforces the 5 MiB ciphertext cap before transmitting any bytes.
 */
class HowlDebugLogClient private constructor(
  private val httpClient: OkHttpClient,
  val maxUploadBytes: Int,
  val allowLoopbackHttp: Boolean,
  private val ownsHttpClient: Boolean
) : AutoCloseable {

  @JvmOverloads
  constructor(
    httpClient: OkHttpClient,
    maxUploadBytes: Int = HowlDebugLogContract.MAX_UPLOAD_BYTES,
    allowLoopbackHttp: Boolean = false
  ) : this(
    httpClient = httpClient,
    maxUploadBytes = maxUploadBytes,
    allowLoopbackHttp = allowLoopbackHttp,
    ownsHttpClient = false
  )

  @JvmOverloads
  constructor(
    maxUploadBytes: Int = HowlDebugLogContract.MAX_UPLOAD_BYTES,
    allowLoopbackHttp: Boolean = false
  ) : this(
    httpClient = newHttpClient(allowLoopbackHttp = allowLoopbackHttp),
    maxUploadBytes = maxUploadBytes,
    allowLoopbackHttp = allowLoopbackHttp,
    ownsHttpClient = true
  )

  private val networkGeneration = BarkupNetworkPolicy.register(httpClient).let { registered ->
    (httpClient.dns as? BarkupDns)?.generation ?: registered
  }
  private val activeCalls = mutableSetOf<Call>()
  private var canceled = false

  companion object {
    private val OCTET_STREAM = "application/octet-stream".toMediaType()
    private val AGE_HEADER_PREFIX = "age-encryption.org/v1\n".toByteArray(Charsets.US_ASCII)

    @JvmStatic
    @JvmOverloads
    fun newHttpClient(allowLoopbackHttp: Boolean = false): OkHttpClient {
      val dns = BarkupDns.create()
      val connectionSpecs = if (allowLoopbackHttp) {
        listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT)
      } else {
        listOf(ConnectionSpec.MODERN_TLS)
      }
      return OkHttpClient.Builder()
        .socketFactory(BarkupSocketFactory(dns.socketOwner))
        .proxySelector(Networking.proxySelectorForSocks)
        .dns(dns)
        .connectionSpecs(connectionSpecs)
        .addInterceptor { chain ->
          BarkupNetworkPolicy.checkGeneration(dns.generation)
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
  }

  /**
   * Cancels any in-flight upload call and dedicated DNS lookups immediately.
   */
  @Synchronized
  fun cancel() {
    canceled = true
    (httpClient.dns as? BarkupDns)?.cancel()
    activeCalls.toList().forEach { it.cancel() }
  }

  /**
   * Releases per-upload OkHttp connection pool and dispatcher resources when this client owns
   * its [OkHttpClient].
   */
  override fun close() {
    if (ownsHttpClient) {
      (httpClient.dns as? BarkupDns)?.cancel()
      httpClient.dispatcher.cancelAll()
      httpClient.connectionPool.evictAll()
      httpClient.dispatcher.executorService.shutdown()
    }
  }

  @Synchronized
  private fun isCanceled(): Boolean = canceled

  /**
   * Uploads pre-sealed age v1 [ciphertext] to [config].endpointUrl with `X-Howl-Key-Id`.
   */
  @Throws(HowlUploadException::class)
  fun upload(config: HowlDropBoxConfig, ciphertext: ByteArray): HowlUploadReceipt {
    var registeredCall: Call? = null
    try {
      if (isCanceled()) {
        throw HowlUploadException(
          error = HowlUploadError.CANCELLED,
          message = "Howl debug log upload was cancelled"
        )
      }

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

      val call = try {
        synchronized(this) {
          if (canceled) {
            throw HowlUploadException(
              error = HowlUploadError.CANCELLED,
              message = "Howl debug log upload was cancelled"
            )
          }
          if (Networking.proxy == Networking.DUMMY_PROXY) {
            throw IOException("Proxy socket address not available yet")
          }
          BarkupNetworkPolicy.newCall(httpClient, networkGeneration, request).also {
            activeCalls.add(it)
            registeredCall = it
          }
        }
      } catch (e: HowlUploadException) {
        throw e
      } catch (e: IOException) {
        throw HowlUploadException(
          error = HowlUploadError.NETWORK_ERROR,
          message = "Failed to upload encrypted debug log to Howl",
          cause = e
        )
      }

      val response = try {
        call.execute()
      } catch (e: HowlUploadException) {
        throw e
      } catch (e: IOException) {
        if (isCanceled()) {
          throw HowlUploadException(
            error = HowlUploadError.CANCELLED,
            message = "Howl debug log upload was cancelled",
            cause = e
          )
        }
        throw HowlUploadException(
          error = HowlUploadError.NETWORK_ERROR,
          message = "Failed to upload encrypted debug log to Howl",
          cause = e
        )
      }

      val receipt = response.use { res ->
        when (res.code) {
          201 -> {
            val source = res.body?.source()
              ?: throw HowlUploadException(HowlUploadError.INVALID_RECEIPT, httpStatus = 201, message = "Missing Howl receipt body")
            val tooLarge = try {
              source.request(HowlDebugLogContract.MAX_RECEIPT_RESPONSE_BYTES + 1L)
            } catch (e: IOException) {
              if (isCanceled()) {
                throw HowlUploadException(HowlUploadError.CANCELLED, httpStatus = 201, message = "Howl debug log upload was cancelled", cause = e)
              }
              throw HowlUploadException(HowlUploadError.NETWORK_ERROR, httpStatus = 201, message = "Failed reading Howl receipt", cause = e)
            }
            if (tooLarge) {
              throw HowlUploadException(HowlUploadError.INVALID_RECEIPT, httpStatus = 201, message = "Howl receipt exceeds size limit")
            }
            val bodyText = try {
              source.readUtf8()
            } catch (e: IOException) {
              if (isCanceled()) {
                throw HowlUploadException(HowlUploadError.CANCELLED, httpStatus = 201, message = "Howl debug log upload was cancelled", cause = e)
              }
              throw HowlUploadException(HowlUploadError.NETWORK_ERROR, httpStatus = 201, message = "Failed reading Howl receipt", cause = e)
            }
            HowlDebugLogContract.parseReceiptJson(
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

      try {
        synchronized(this) {
          if (canceled) {
            throw HowlUploadException(
              error = HowlUploadError.CANCELLED,
              message = "Howl debug log upload was cancelled"
            )
          }
          BarkupNetworkPolicy.complete(call, networkGeneration)
        }
      } catch (e: HowlUploadException) {
        throw e
      } catch (e: IOException) {
        throw HowlUploadException(
          error = HowlUploadError.NETWORK_ERROR,
          message = "Network policy changed during Howl debug log upload",
          cause = e
        )
      }

      return receipt
    } finally {
      registeredCall?.let { call ->
        BarkupNetworkPolicy.finish(call)
        synchronized(this) { activeCalls.remove(call) }
      }
      if (ownsHttpClient) {
        close()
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
