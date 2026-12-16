/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.logsubmit.howl

import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.ConnectionSpec
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupDns
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupNetworkPolicy
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupSocketFactory
import org.thoughtcrime.securesms.net.Networking
import org.thoughtcrime.securesms.net.SocksProxy
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class HowlDebugLogClientTest {

  private val mapper = ObjectMapper()
  private val sampleRecipient = AgeBech32.encodeRecipient(ByteArray(32) { (it + 5).toByte() })

  private var previousNetworkEnabled = false
  private var previousSocksProxy: SocksProxy? = null

  @Before
  fun setUpNetwork() {
    previousNetworkEnabled = Networking.isEnabled
    previousSocksProxy = Networking.socksProxy
    Networking.isEnabled = true
    Networking.socksProxy = null
  }

  @After
  fun restoreNetwork() {
    Networking.isEnabled = previousNetworkEnabled
    Networking.socksProxy = previousSocksProxy
  }

  @Test
  fun `pinned collie-howl debug-log v1 contract manifest and hashes match exactly`() {
    val resourceDir = "/collie-howl-debug-log-v1"
    val dir = File(javaClass.getResource(resourceDir)!!.toURI())
    val manifestFile = File(dir, "copy-manifest.json")
    val manifestBytes = manifestFile.readBytes()
    assertEquals(
      "Pinned copy-manifest.json SHA-256 mismatch",
      "d7ab0d154d464da65b6e6668889e3eebd14a6307e5333d60f395e4d9a843064e",
      sha256Hex(manifestBytes)
    )

    val manifest = mapper.readTree(manifestBytes)
    assertEquals(1, manifest["manifest_version"].asInt())
    assertEquals(HowlDebugLogContract.CONTRACT_VERSION, manifest["contract_version"].asText())
    assertEquals("0cwa/collie-howl", manifest["source_repository"].asText())
    assertEquals(HowlDebugLogContract.CONTRACT_COMMIT, manifest["source_revision"].asText())

    val pinText = File(dir, "PIN.txt").readText()
    assertTrue("PIN.txt must record the pinned source commit", pinText.contains(HowlDebugLogContract.CONTRACT_COMMIT))

    val entries = manifest["files"].associate { it["path"].asText() to it["sha256"].asText() }
    assertEquals(3, entries.size)
    val actualPaths = dir.walkTopDown()
      .filter { it.isFile && it.name != "PIN.txt" && it.name != "copy-manifest.json" }
      .map { it.relativeTo(dir).path.replace(File.separatorChar, '/') }
      .toSet()
    assertEquals(entries.keys, actualPaths)

    for ((path, expectedSha) in entries) {
      val file = File(dir, path)
      assertTrue("Missing pinned contract file: $path", file.isFile)
      assertEquals("SHA-256 mismatch for $path", expectedSha, sha256Hex(file.readBytes()))
    }
  }

  @Test
  fun `endpoint URL enforces HTTPS-only by default and optional loopback in debug`() {
    assertEquals("https://howl.example/v1/logs", HowlDebugLogContract.parseUploadEndpointUrl("https://howl.example").toString())
    assertEquals("https://howl.example/v1/logs", HowlDebugLogContract.parseUploadEndpointUrl("https://howl.example/").toString())
    assertEquals("https://howl.example/v1/logs", HowlDebugLogContract.parseUploadEndpointUrl("https://howl.example/v1").toString())
    assertEquals("https://howl.example/v1/logs", HowlDebugLogContract.parseUploadEndpointUrl("https://howl.example/v1/logs").toString())
    assertEquals("https://howl.example/drop/v1/logs", HowlDebugLogContract.parseUploadEndpointUrl("https://howl.example/drop/").toString())

    val rejected = listOf(
      "",
      "   ",
      "http://howl.example",
      "http://127.0.0.1:8080",
      "http://localhost:8080",
      "https://user:pass@howl.example",
      "https://user@howl.example",
      "https://howl.example/v1/logs?foo=bar",
      "https://howl.example/v1/logs#frag",
      "https://howl.example/v1/logs\n",
      "https://howl.example\\evil"
    )
    for (bad in rejected) {
      val err = assertThrows("Expected rejection for $bad", HowlUploadException::class.java) {
        HowlDebugLogContract.parseUploadEndpointUrl(bad, allowLoopbackHttp = false)
      }
      assertEquals(HowlUploadError.INVALID_CONFIG, err.error)
    }

    // Optional debug loopback allows only localhost/127.0.0.1/::1 over HTTP, never remote hosts.
    assertEquals(
      "http://127.0.0.1:8080/v1/logs",
      HowlDebugLogContract.parseUploadEndpointUrl("http://127.0.0.1:8080", allowLoopbackHttp = true).toString()
    )
    assertEquals(
      "http://localhost:8080/v1/logs",
      HowlDebugLogContract.parseUploadEndpointUrl("http://localhost:8080", allowLoopbackHttp = true).toString()
    )
    assertThrows(HowlUploadException::class.java) {
      HowlDebugLogContract.parseUploadEndpointUrl("http://howl.example", allowLoopbackHttp = true)
    }
  }

  @Test
  fun `key ID validation enforces contract ASCII character class and defaults to recipient`() {
    assertEquals("prod-2026_01", HowlDebugLogContract.validateKeyId("prod-2026_01"))
    assertEquals("a".repeat(64), HowlDebugLogContract.validateKeyId("a".repeat(64)))

    val configDefaultKeyId = HowlDebugLogContract.validateConfig(
      endpointUrl = "https://howl.example",
      recipient = sampleRecipient,
      keyId = null
    )
    assertEquals(sampleRecipient, configDefaultKeyId.keyId)

    // Uppercase age1 recipient must be rejected.
    val uppercaseErr = assertThrows(HowlUploadException::class.java) {
      HowlDebugLogContract.validateConfig(
        endpointUrl = "https://howl.example",
        recipient = sampleRecipient.uppercase(Locale.US),
        keyId = null
      )
    }
    assertEquals(HowlUploadError.INVALID_CONFIG, uppercaseErr.error)

    for (bad in listOf("", " ", "bad key", "bad/key", "a".repeat(65), "key\nnext", "key:1")) {
      val err = assertThrows("Expected key ID rejection for $bad", HowlUploadException::class.java) {
        HowlDebugLogContract.validateKeyId(bad)
      }
      assertEquals(HowlUploadError.INVALID_CONFIG, err.error)
    }
  }

  @Test
  fun `production transport uses BarkupNetworkPolicy proxy policy, enforces MODERN_TLS, and disables redirects and retries`() {
    val http = HowlDebugLogClient.newHttpClient(allowLoopbackHttp = false)
    try {
      assertFalse(http.followRedirects)
      assertFalse(http.followSslRedirects)
      assertFalse(http.retryOnConnectionFailure)
      assertTrue(http.socketFactory is BarkupSocketFactory)
      assertSame(Networking.proxySelectorForSocks, http.proxySelector)
      assertTrue(http.dns is BarkupDns)
      assertEquals(listOf(ConnectionSpec.MODERN_TLS), http.connectionSpecs)
    } finally {
      (http.dns as? BarkupDns)?.cancel()
      http.connectionPool.evictAll()
      http.dispatcher.executorService.shutdown()
    }
  }

  @Test
  fun `client rejects http loopback config when allowLoopbackHttp is false without touching network`() {
    val calls = AtomicInteger(0)
    val countingHttp = OkHttpClient.Builder()
      .addInterceptor {
        calls.incrementAndGet()
        throw AssertionError("HTTP transport must not be invoked for http://127.0.0.1 when allowLoopbackHttp=false")
      }
      .build()

    val loopbackConfig = HowlDebugLogContract.validateConfig(
      endpointUrl = "http://127.0.0.1:8080",
      recipient = sampleRecipient,
      keyId = "k1",
      allowLoopbackHttp = true
    )
    val dummyAge = "age-encryption.org/v1\n-> X25519 stub\n".toByteArray()

    val err = assertThrows(HowlUploadException::class.java) {
      HowlDebugLogClient(countingHttp, allowLoopbackHttp = false).upload(loopbackConfig, dummyAge)
    }
    assertEquals(HowlUploadError.INVALID_CONFIG, err.error)
    assertEquals(0, calls.get())
  }

  @Test
  fun `policy transition cancels buffered response and in-flight upload`() {
    val transitioned = AtomicBoolean(false)
    val bodyText = """{"id":"collie-log-1234567890abcdefghij","expires_at":1798765432}"""
    val mockHttp = OkHttpClient.Builder().addInterceptor { chain ->
      val buffered = Buffer().writeUtf8(bodyText)
      val body = object : ResponseBody() {
        override fun contentType() = "application/json".toMediaType()
        override fun contentLength(): Long = buffered.size
        override fun source(): BufferedSource {
          if (transitioned.compareAndSet(false, true)) {
            BarkupNetworkPolicy.transition(Runnable {})
          }
          return buffered
        }
      }
      Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(201)
        .message("Created")
        .body(body)
        .build()
    }.build()

    val config = HowlDebugLogContract.validateConfig("https://howl.example", sampleRecipient, "k1")
    val body = "age-encryption.org/v1\n-> X25519 stub\n".toByteArray()
    val err = assertThrows(HowlUploadException::class.java) {
      HowlDebugLogClient(mockHttp).upload(config, body)
    }
    assertTrue(transitioned.get())
    assertEquals(HowlUploadError.NETWORK_ERROR, err.error)
  }

  @Test
  fun `cancel aborts an active OkHttp upload call with CANCELLED`() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val callCanceled = CountDownLatch(1)
    val activeCall = AtomicReference<okhttp3.Call>()
    val mockHttp = OkHttpClient.Builder()
      .eventListener(object : EventListener() {
        override fun canceled(call: okhttp3.Call) {
          callCanceled.countDown()
        }
      })
      .addInterceptor { chain ->
        activeCall.set(chain.call())
        entered.countDown()
        release.await(10, TimeUnit.SECONDS)
        throw IOException("canceled")
      }
      .build()

    val client = HowlDebugLogClient(mockHttp)
    val config = HowlDebugLogContract.validateConfig("https://howl.example", sampleRecipient, "k1")
    val body = "age-encryption.org/v1\n-> X25519 stub\n".toByteArray()
    val failure = AtomicReference<HowlUploadException>()
    val worker = thread {
      try {
        client.upload(config, body)
      } catch (e: HowlUploadException) {
        failure.set(e)
      }
    }

    try {
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      client.cancel()
      assertTrue(callCanceled.await(10, TimeUnit.SECONDS))
      assertTrue(activeCall.get().isCanceled())
      release.countDown()
      worker.join(10_000)
      assertEquals(HowlUploadError.CANCELLED, failure.get()?.error)
    } finally {
      release.countDown()
      worker.join(10_000)
    }
  }

  @Test
  fun `production transport fails closed when network is disabled or SOCKS proxy is invalid`() {
    val previousEnabled = Networking.isEnabled
    val previousProxy = Networking.socksProxy
    try {
      val config = HowlDebugLogContract.validateConfig("https://howl.example", sampleRecipient, "k1")
      val dummyAge = "age-encryption.org/v1\n-> X25519 stub\n".toByteArray()

      Networking.isEnabled = false
      val disabledErr = assertThrows(HowlUploadException::class.java) {
        HowlDebugLogClient().upload(config, dummyAge)
      }
      assertEquals(HowlUploadError.NETWORK_ERROR, disabledErr.error)

      Networking.isEnabled = true
      Networking.socksProxy = SocksProxy("127.0.0.1", SocksProxy.INVALID_PORT)
      val invalidProxyErr = assertThrows(HowlUploadException::class.java) {
        HowlDebugLogClient().upload(config, dummyAge)
      }
      assertEquals(HowlUploadError.NETWORK_ERROR, invalidProxyErr.error)
    } finally {
      Networking.isEnabled = previousEnabled
      Networking.socksProxy = previousProxy
    }
  }

  @Test
  fun `upload sends POST v1 logs with octet-stream and X-Howl-Key-Id and parses 201 receipt`() {
    val capturedRequests = mutableListOf<Request>()
    val capturedBodies = mutableListOf<ByteArray>()
    val mockHttp = OkHttpClient.Builder()
      .followRedirects(false)
      .followSslRedirects(false)
      .addInterceptor { chain ->
        val req = chain.request()
        capturedRequests.add(req)
        val buf = Buffer()
        req.body!!.writeTo(buf)
        capturedBodies.add(buf.readByteArray())
        Response.Builder()
          .request(req)
          .protocol(Protocol.HTTP_1_1)
          .code(201)
          .message("Created")
          .body("""{"id":"collie-log-1234567890abcdefghij","expires_at":1798765432}""".toResponseBody("application/json".toMediaType()))
          .build()
      }
      .build()

    val config = HowlDebugLogContract.validateConfig("https://howl.example", sampleRecipient, "support-key-1")
    val body = "age-encryption.org/v1\n-> X25519 abcdef\nbody\n--- mac\npayloadbytes123456".toByteArray()

    val receipt = HowlDebugLogClient(mockHttp).upload(config, body)

    assertEquals("collie-log-1234567890abcdefghij", receipt.id)
    assertEquals(1798765432L, receipt.expiresAtSeconds)
    assertEquals(body.size.toLong(), receipt.ciphertextBytes)
    assertEquals("howl.example", receipt.endpointHost)

    val sent = capturedRequests.single()
    assertEquals("POST", sent.method)
    assertEquals("https://howl.example/v1/logs", sent.url.toString())
    assertEquals("support-key-1", sent.header(HowlDebugLogContract.HEADER_KEY_ID))
    assertEquals("application/octet-stream", sent.body?.contentType()?.toString())
    assertEquals(body.toList(), capturedBodies.single().toList())
  }

  @Test
  fun `5 MiB cap and age header check fail locally BEFORE any HTTP call is issued`() {
    val calls = AtomicInteger(0)
    val countingHttp = OkHttpClient.Builder()
      .addInterceptor { chain ->
        calls.incrementAndGet()
        throw AssertionError("HTTP transport must not be invoked for invalid/oversized payloads")
      }
      .build()

    val client = HowlDebugLogClient(countingHttp)
    val config = HowlDebugLogContract.validateConfig("https://howl.example", sampleRecipient, "k1")

    // Exceeds 5 MiB by 1 byte.
    val prefix = "age-encryption.org/v1\n".toByteArray()
    val oversized = ByteArray(HowlDebugLogContract.MAX_UPLOAD_BYTES + 1).also {
      System.arraycopy(prefix, 0, it, 0, prefix.size)
    }
    val tooLarge = assertThrows(HowlUploadException::class.java) { client.upload(config, oversized) }
    assertEquals(HowlUploadError.PAYLOAD_TOO_LARGE, tooLarge.error)
    assertEquals(0, calls.get())

    // Plaintext / non-age payload rejected locally.
    val plaintextErr = assertThrows(HowlUploadException::class.java) {
      client.upload(config, "unencrypted debug log".toByteArray())
    }
    assertEquals(HowlUploadError.INVALID_REQUEST, plaintextErr.error)
    assertEquals(0, calls.get())
  }

  @Test
  fun `HTTP redirects and server error statuses are classified strictly without following redirects`() {
    val config = HowlDebugLogContract.validateConfig("https://howl.example", sampleRecipient, "k1")
    val body = "age-encryption.org/v1\n-> X25519 stub\n".toByteArray()

    val cases = listOf(
      301 to HowlUploadError.REDIRECT_REJECTED,
      302 to HowlUploadError.REDIRECT_REJECTED,
      307 to HowlUploadError.REDIRECT_REJECTED,
      308 to HowlUploadError.REDIRECT_REJECTED,
      400 to HowlUploadError.INVALID_REQUEST,
      415 to HowlUploadError.INVALID_REQUEST,
      413 to HowlUploadError.PAYLOAD_TOO_LARGE,
      429 to HowlUploadError.RATE_LIMITED,
      507 to HowlUploadError.SERVER_QUOTA_EXCEEDED,
      500 to HowlUploadError.HTTP_ERROR,
      200 to HowlUploadError.HTTP_ERROR
    )

    for ((status, expectedError) in cases) {
      val calls = AtomicInteger(0)
      val mockHttp = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor { chain ->
          calls.incrementAndGet()
          Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("Status $status")
            .header("Location", "https://attacker.invalid/v1/logs")
            .body("error".toResponseBody("text/plain".toMediaType()))
            .build()
        }
        .build()

      val err = assertThrows("Expected failure for HTTP $status", HowlUploadException::class.java) {
        HowlDebugLogClient(mockHttp).upload(config, body)
      }
      assertEquals("HTTP $status error mapping", expectedError, err.error)
      assertEquals(status, err.httpStatus)
      assertEquals("Must not follow redirects or retry", 1, calls.get())
    }
  }

  @Test
  fun `receipt JSON parser rejects malformed, duplicate-key, unsafe-id, and out-of-range-expiry payloads`() {
    val valid = HowlDebugLogContract.parseReceiptJson(
      """{"id":"collie-log-0123456789abcdefghij","expires_at":1800000000}""",
      ciphertextBytes = 1024L,
      endpointHost = "howl.example"
    )
    assertEquals("collie-log-0123456789abcdefghij", valid.id)
    assertEquals(1800000000L, valid.expiresAtSeconds)

    // Upper bound 9999-12-31T23:59:59Z is accepted and formats safely without throwing.
    val maxValid = HowlDebugLogContract.parseReceiptJson(
      """{"id":"collie-log-0123456789abcdefghij","expires_at":${HowlDebugLogContract.MAX_RECEIPT_EXPIRES_AT_SECONDS}}""",
      ciphertextBytes = 1024L,
      endpointHost = "howl.example"
    )
    assertEquals(253_402_300_799L, maxValid.expiresAtSeconds)
    assertEquals("9999-12-31 23:59", HowlUploadUi.formatExpiryLocal(maxValid.expiresAtSeconds, ZoneOffset.UTC))
    assertEquals(
      "ID: collie-log-0123456789abcdefghij\nExpires: 9999-12-31T23:59:59Z",
      HowlUploadUi.formatReceiptForClipboard(maxValid)
    )

    val invalidReceipts = listOf(
      "",
      "not json",
      "[]",
      """{"id":"collie-log-0123456789abcdefghij"}""",
      """{"expires_at":1800000000}""",
      """{"id":"../etc/passwd","expires_at":1800000000}""",
      """{"id":"other-prefix-1234567890","expires_at":1800000000}""",
      """{"id":"collie-log-UPPERCASE","expires_at":1800000000}""",
      """{"id":"collie-log-0123456789abcdefghij","expires_at":0}""",
      """{"id":"collie-log-0123456789abcdefghij","expires_at":-5}""",
      """{"id":"collie-log-0123456789abcdefghij","expires_at":${HowlDebugLogContract.MAX_RECEIPT_EXPIRES_AT_SECONDS + 1L}}""",
      """{"id":"collie-log-0123456789abcdefghij","expires_at":${Instant.MAX.epochSecond}}""",
      """{"id":"collie-log-0123456789abcdefghij","expires_at":${Long.MAX_VALUE}}""",
      """{"id":"collie-log-0123456789abcdefghij","expires_at":"1800000000"}""",
      """{"id":"collie-log-0123456789abcdefghij","id":"collie-log-bbbbbbbbbbbbbbbbbbbb","expires_at":1800000000}""",
      """{"id":"collie-log-0123456789abcdefghij","expires_at":1800000000} trailing"""
    )

    for (raw in invalidReceipts) {
      val err = assertThrows("Expected invalid receipt for $raw", HowlUploadException::class.java) {
        HowlDebugLogContract.parseReceiptJson(raw, 512L, "howl.example")
      }
      assertEquals(HowlUploadError.INVALID_RECEIPT, err.error)
      assertNull("parseReceiptJson must not attach raw parser exception as cause", err.cause)
    }
  }

  private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
