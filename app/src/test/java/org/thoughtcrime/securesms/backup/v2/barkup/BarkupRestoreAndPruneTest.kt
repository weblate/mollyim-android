/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpContext
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpPrincipal
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okio.ByteString.Companion.toByteString
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.conscrypt.Conscrypt
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.archive.local.ArchivedFilesWriter
import org.signal.archive.local.proto.FilesFrame
import org.signal.archive.local.proto.Metadata
import org.signal.archive.proto.AccountData
import org.signal.archive.proto.BackupInfo
import org.signal.archive.proto.Frame
import org.signal.archive.stream.EncryptedBackupReader
import org.signal.archive.stream.EncryptedBackupWriter
import org.signal.core.models.ServiceId
import org.signal.core.models.backup.BackupId
import org.signal.core.models.backup.MediaName
import org.signal.core.models.backup.MessageBackupKey
import org.signal.core.util.CryptoUtil
import org.signal.core.util.Result
import org.signal.core.util.Util
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.thoughtcrime.securesms.backup.v2.BackupRepository
import org.thoughtcrime.securesms.backup.v2.ImportResult
import org.thoughtcrime.securesms.backup.v2.local.LocalArchiver
import org.thoughtcrime.securesms.backup.v2.local.RestoreResult
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.CollieBarkupValues
import org.thoughtcrime.securesms.net.Networking
import org.thoughtcrime.securesms.net.SocksProxy
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.whispersystems.signalservice.api.crypto.AttachmentCipherInputStream
import org.whispersystems.signalservice.api.crypto.AttachmentCipherInputStream.IntegrityCheck
import org.whispersystems.signalservice.api.crypto.AttachmentCipherOutputStream
import org.whispersystems.signalservice.internal.crypto.PaddingInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Collections
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class BarkupRestoreAndPruneTest {
  @get:Rule val temp = TemporaryFolder()
  @get:Rule val dependencies = MockAppDependenciesRule()

  private var originalNetworkEnabled = false
  private var originalSocksProxy: SocksProxy? = null
  private lateinit var tls: LoopbackTls

  @Before
  fun setUp() {
    originalNetworkEnabled = Networking.isEnabled
    originalSocksProxy = Networking.socksProxy
    BarkupNetworkPolicy.transition {
      Networking.isEnabled = true
      Networking.socksProxy = null
    }
    tls = LoopbackTls.create()
    every { AppDependencies.blobs.forNonAutoEncryptingInitializedSessionOnDisk(any()) } answers {
      File(temp.newFolder(), "snapshot")
    }
  }

  @After
  fun tearDown() {
    BarkupNetworkPolicy.transition {
      Networking.socksProxy = originalSocksProxy
      Networking.isEnabled = originalNetworkEnabled
    }
  }

  @Test
  fun `private pairing uses the scanned identity and falls back before sending any credentials`() {
    val first = "https://100.64.1.1:18083"
    val second = "https://192.168.1.2:18083"
    fun offer(cert: String, alternate: String = second, tunnel: String? = null) = BarkupOffer.parse(
      """{"collie_barkup_pairing":1,"url":"$first","token":"test","expires_at":"2099-01-01T00:00:00Z","routes":["$first","$alternate"],"certificate":"$cert"${tunnel?.let { ""","tunnel":"$it"""" }.orEmpty()}}"""
    )
    for (invalid in listOf(first, "https://8.8.8.8:18083", "https://localhost:18083", "https://100.128.0.1:18083", "http://192.168.0.1:18083")) {
      assertThrows(IOException::class.java) { offer(tls.certificate, invalid) }
    }
    assertThrows(IOException::class.java) { offer("bogus") }
    for (invalid in listOf("http://server.test", "https://server.test/", "https://user@server.test", "https://server.test:443", "https://server.test/a", "https://server.test?q", "https://server.test#f")) {
      assertThrows(IOException::class.java) { offer(tls.certificate, tunnel = invalid) }
    }
    val privateOffer = offer(tls.certificate, tunnel = "https://server.test:8443")
    val storage = org.signal.storage.keyvalue.MockKeyValuePersistentStorage.withDataSet(org.signal.storage.keyvalue.KeyValueDataSet())
    val values = org.thoughtcrime.securesms.keyvalue.CollieBarkupValues(
      org.signal.storage.keyvalue.KeyValueStore(storage, org.thoughtcrime.securesms.testutil.DirectExecutor())
    )
    val credential = BarkupCredentials("a1234567890b", "fixture", privateOffer.privateRoutes)
    assertTrue(values.enable(values.beginPairing("account-1"), privateOffer.api, credential) { "account-1" })
    assertNull(values.enrollment("account-2"))
    val restored = values.enrollment("account-1")!!.privateRoutes!!
    assertEquals(tls.certificate, restored.certificate)
    assertEquals("https://server.test:8443/", restored.tunnel.toString())
    assertEquals(listOf("192.168.1.2", "100.64.1.1", "server.test"), restored.ordered(null).map { it.host })
    assertEquals(restored.ordered(null), restored.ordered(restored.tunnel))
    assertEquals(privateOffer.privateRoutes!!.origins, restored.origins)
    values.disable()
    assertNull(values.enrollment("account-1"))

    MockBarkupServer(tls) { exchange ->
      MockResponse(200, """{"version":1,"token":"issued","label":"phone","device_id":"abcdefghijkl"}""".toByteArray()).writeTo(exchange)
    }.use { server ->
      val factory = object : javax.net.SocketFactory() {
        override fun createSocket() = object : Socket() {
          override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {
            if ((endpoint as InetSocketAddress).address.hostAddress == "192.168.1.2") throw java.net.ConnectException()
            super.connect(InetSocketAddress("127.0.0.1", server.api.port), timeout)
          }
        }
        override fun createSocket(host: String, port: Int): Socket = error("unexpected")
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = error("unexpected")
        override fun createSocket(host: InetAddress, port: Int): Socket = error("unexpected")
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = error("unexpected")
      }
      val base = tls.httpClient().newBuilder().socketFactory(factory).build()
      val wrong = offer(LoopbackTls.create().certificate)
      assertThrows(IOException::class.java) { BarkupClient(wrong.api, http = base, privateRoutes = wrong.privateRoutes).redeem(wrong) }
      assertEquals(0, server.requestCount)
      val code = offer(tls.certificate)
      val client = BarkupClient(code.api, http = base, privateRoutes = code.privateRoutes)
      val credentials = client.redeem(code)
      assertEquals("100.64.1.1", client.activeRoute?.host)
      assertEquals(code.privateRoutes, BarkupRestoreSession.fromCredentials(code.api, credentials).privateRoutes)
      assertEquals(1, server.requestCount)
    }
  }

  @Test
  fun `claimed stage rollover sends authorized DELETE and proceeds on 204, 404, 405, or transport failure`() {
    val cases = listOf(
      "204" to { exchange: HttpExchange -> MockResponse(204, ByteArray(0)).writeTo(exchange) },
      "404" to { exchange: HttpExchange -> MockResponse(404, ByteArray(0)).writeTo(exchange) },
      "405" to { exchange: HttpExchange -> MockResponse(405, ByteArray(0)).writeTo(exchange) },
      "network" to { exchange: HttpExchange -> exchange.close() }
    )
    for ((label, deleteHandler) in cases) {
      val oldTs = "2026-12-29-01-00-00"
      val newTs = "2026-12-29-01-00-05"
      val currentTime = AtomicReference(Instant.parse("2026-12-29T01:00:00Z"))
      val clock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = currentTime.get()
      }
      val events = CopyOnWriteArrayList<String>()
      val authOnDelete = AtomicReference<String?>(null)
      val timestampOnDelete = AtomicReference<String?>(null)
      val attemptExistsOnDelete = AtomicBoolean(false)
      val published = CopyOnWriteArrayList<String>()
      val archiveRoot = temp.newFolder()

      MockBarkupServer(tls) { exchange ->
        val method = exchange.requestMethod
        val path = exchange.requestURI.rawPath
        events.add("$method $path")
        when {
          method == "GET" && path == "/v1/snapshots" -> {
            val body = published.joinToString(",", "[", "]") { """"signal-backup-$it"""" }
            MockResponse(200, body.toByteArray()).writeTo(exchange)
          }
          method == "GET" && path == "/v1/files" -> MockResponse(200, """{"files":{}}""".toByteArray()).writeTo(exchange)
          method == "POST" && path == "/v1/snapshots/$oldTs" -> {
            // Advance the clock after claiming the stage so the later failure rolls over.
            currentTime.set(Instant.parse("2026-12-29T01:00:05Z"))
            MockResponse(201, ByteArray(0)).writeTo(exchange)
          }
          method == "PUT" && path == "/v1/snapshots/$oldTs/metadata" -> MockResponse(422, ByteArray(0)).writeTo(exchange)
          method == "DELETE" && path == "/v1/snapshots/$oldTs" -> {
            authOnDelete.set(exchange.requestHeaders.getFirst("Authorization"))
            timestampOnDelete.set(File(archiveRoot, "pending/timestamp").takeIf(File::isFile)?.readText(Charsets.US_ASCII))
            attemptExistsOnDelete.set(File(archiveRoot, "pending/remote-$oldTs").isDirectory)
            deleteHandler(exchange)
          }
          method == "POST" && path == "/v1/snapshots/$newTs" -> MockResponse(201, ByteArray(0)).writeTo(exchange)
          method == "PUT" && path.startsWith("/v1/snapshots/$newTs/") -> MockResponse(204, ByteArray(0)).writeTo(exchange)
          method == "POST" && path == "/v1/snapshots/$newTs/finalize" -> {
            published.add(newTs)
            MockResponse(201, ByteArray(0)).writeTo(exchange)
          }
          else -> MockResponse(404, ByteArray(0)).writeTo(exchange)
        }
      }.use { server ->
        val deleteAttempted = AtomicBoolean(false)
        val http = if (label == "network") {
          tls.httpClient().newBuilder().addInterceptor { chain ->
            if (chain.request().method == "DELETE") {
              authOnDelete.set(chain.request().header("Authorization"))
              timestampOnDelete.set(File(archiveRoot, "pending/timestamp").takeIf(File::isFile)?.readText(Charsets.US_ASCII))
              attemptExistsOnDelete.set(File(archiveRoot, "pending/remote-$oldTs").isDirectory)
              deleteAttempted.set(true)
              throw IOException("simulated DELETE transport failure")
            }
            chain.proceed(chain.request())
          }.build()
        } else {
          tls.httpClient()
        }
        val archive = BarkupArchive(archiveRoot, clock)
        archive.prepare("scope-$label", "enroll-$label", emptyMap(), {}, byteArrayOf(1)) { main, _ -> main.write(2) }
        val client = BarkupClient(server.api, "bearer-$label", http)

        assertEquals(422, assertThrows("case $label", BarkupHttpException::class.java) { archive.publish("scope-$label", client) {} }.status)
        assertEquals("case $label: expected DELETE before persisting new timestamp", oldTs, timestampOnDelete.get())
        assertTrue("case $label: expected DELETE before deleting old attempt dir", attemptExistsOnDelete.get())
        assertEquals("case $label: expected new timestamp after rollover", newTs, File(archiveRoot, "pending/timestamp").readText(Charsets.US_ASCII))
        assertFalse("case $label: expected old attempt dir deleted after rollover", File(archiveRoot, "pending/remote-$oldTs").exists())
        archive.publish("scope-$label", client) {}

        assertEquals("case $label", "Bearer bearer-$label", authOnDelete.get())
        if (label != "network") {
          val deleteIndex = events.indexOf("DELETE /v1/snapshots/$oldTs")
          val newBeginIndex = events.indexOf("POST /v1/snapshots/$newTs")
          assertTrue("case $label: expected DELETE before new POST: $events", deleteIndex >= 0 && newBeginIndex > deleteIndex)
        } else {
          assertTrue("case $label: expected DELETE attempt before proceeding", deleteAttempted.get())
          assertTrue("case $label: expected POST for new timestamp: $events", "POST /v1/snapshots/$newTs" in events)
        }
        assertEquals("case $label", listOf(newTs), published)
      }
    }
  }

  @Test
  fun `unclaimed beginSnapshot 409 conflict rolls over without sending DELETE`() {
    val oldTs = "2026-12-29-02-00-00"
    val newTs = "2026-12-29-02-00-10"
    val currentTime = AtomicReference(Instant.parse("2026-12-29T02:00:00Z"))
    val clock = object : Clock() {
      override fun getZone(): ZoneId = ZoneOffset.UTC
      override fun withZone(zone: ZoneId): Clock = this
      override fun instant(): Instant = currentTime.get()
    }
    val events = CopyOnWriteArrayList<String>()
    val published = CopyOnWriteArrayList<String>()

    MockBarkupServer(tls) { exchange ->
      val method = exchange.requestMethod
      val path = exchange.requestURI.rawPath
      events.add("$method $path")
      when {
        method == "GET" && path == "/v1/snapshots" -> {
          val body = published.joinToString(",", "[", "]") { """"signal-backup-$it"""" }
          MockResponse(200, body.toByteArray()).writeTo(exchange)
        }
        method == "GET" && path == "/v1/files" -> MockResponse(200, """{"files":{}}""".toByteArray()).writeTo(exchange)
        method == "POST" && path == "/v1/snapshots/$oldTs" -> {
          currentTime.set(Instant.parse("2026-12-29T02:00:10Z"))
          MockResponse(409, ByteArray(0)).writeTo(exchange)
        }
        method == "POST" && path == "/v1/snapshots/$newTs" -> MockResponse(201, ByteArray(0)).writeTo(exchange)
        method == "PUT" && path.startsWith("/v1/snapshots/$newTs/") -> MockResponse(204, ByteArray(0)).writeTo(exchange)
        method == "POST" && path == "/v1/snapshots/$newTs/finalize" -> {
          published.add(newTs)
          MockResponse(201, ByteArray(0)).writeTo(exchange)
        }
        else -> MockResponse(404, ByteArray(0)).writeTo(exchange)
      }
    }.use { server ->
      val archive = BarkupArchive(temp.newFolder(), clock)
      archive.prepare("scope-conflict", "enroll-conflict", emptyMap(), {}, byteArrayOf(1)) { main, _ -> main.write(2) }
      val client = BarkupClient(server.api, "bearer-conflict", tls.httpClient())

      assertEquals(409, assertThrows(BarkupHttpException::class.java) { archive.publish("scope-conflict", client) {} }.status)
      archive.publish("scope-conflict", client) {}

      assertFalse("Expected no DELETE for unclaimed 409 stage: $events", events.any { it.startsWith("DELETE ") })
      assertTrue("Expected rollover to new timestamp: $events", "POST /v1/snapshots/$newTs" in events)
      assertEquals(listOf(newTs), published)
    }
  }

  @Test
  fun `stale on-disk claimed marker from prior run rolls over without sending DELETE`() {
    val oldTs = "2026-12-29-02-30-00"
    val newTs = "2026-12-29-02-30-15"
    val currentTime = AtomicReference(Instant.parse("2026-12-29T02:30:00Z"))
    val clock = object : Clock() {
      override fun getZone(): ZoneId = ZoneOffset.UTC
      override fun withZone(zone: ZoneId): Clock = this
      override fun instant(): Instant = currentTime.get()
    }
    val events = CopyOnWriteArrayList<String>()
    val published = CopyOnWriteArrayList<String>()

    MockBarkupServer(tls) { exchange ->
      val method = exchange.requestMethod
      val path = exchange.requestURI.rawPath
      events.add("$method $path")
      when {
        method == "GET" && path == "/v1/snapshots" -> {
          val body = published.joinToString(",", "[", "]") { """"signal-backup-$it"""" }
          MockResponse(200, body.toByteArray()).writeTo(exchange)
        }
        method == "GET" && path == "/v1/files" -> MockResponse(200, """{"files":{}}""".toByteArray()).writeTo(exchange)
        method == "PUT" && path == "/v1/snapshots/$oldTs/metadata" -> {
          currentTime.set(Instant.parse("2026-12-29T02:30:15Z"))
          MockResponse(409, ByteArray(0)).writeTo(exchange)
        }
        method == "POST" && path == "/v1/snapshots/$newTs" -> MockResponse(201, ByteArray(0)).writeTo(exchange)
        method == "PUT" && path.startsWith("/v1/snapshots/$newTs/") -> MockResponse(204, ByteArray(0)).writeTo(exchange)
        method == "POST" && path == "/v1/snapshots/$newTs/finalize" -> {
          published.add(newTs)
          MockResponse(201, ByteArray(0)).writeTo(exchange)
        }
        else -> MockResponse(404, ByteArray(0)).writeTo(exchange)
      }
    }.use { server ->
      val archiveRoot = temp.newFolder()
      val archive = BarkupArchive(archiveRoot, clock)
      archive.prepare("scope-stale", "enroll-stale", emptyMap(), {}, byteArrayOf(1)) { main, _ -> main.write(2) }
      File(archiveRoot, "pending/timestamp").writeText(oldTs, Charsets.US_ASCII)
      File(archiveRoot, "pending/remote-$oldTs/claimed").apply {
        parentFile!!.mkdirs()
        writeText("1", Charsets.US_ASCII)
      }
      val client = BarkupClient(server.api, "bearer-stale", tls.httpClient())

      assertEquals(409, assertThrows(BarkupHttpException::class.java) { archive.publish("scope-stale", client) {} }.status)
      assertFalse("Expected no DELETE for stale on-disk claimed marker: $events", events.any { it.startsWith("DELETE ") })
      assertFalse("Expected no re-claim POST for stale marker: $events", "POST /v1/snapshots/$oldTs" in events)
      assertEquals(newTs, File(archiveRoot, "pending/timestamp").readText(Charsets.US_ASCII))
      assertFalse(File(archiveRoot, "pending/remote-$oldTs").exists())

      archive.publish("scope-stale", client) {}

      assertFalse("Expected no DELETE after rollover: $events", events.any { it.startsWith("DELETE ") })
      assertEquals(listOf(newTs), published)
    }
  }

  @Test
  fun `no DELETE is sent when claimed failure occurs within the same timestamp second`() {
    val ts = "2026-12-29-03-00-00"
    val clock = Clock.fixed(Instant.parse("2026-12-29T03:00:00Z"), ZoneOffset.UTC)
    val events = CopyOnWriteArrayList<String>()

    MockBarkupServer(tls) { exchange ->
      val method = exchange.requestMethod
      val path = exchange.requestURI.rawPath
      events.add("$method $path")
      when {
        method == "GET" && path == "/v1/snapshots" -> MockResponse(200, "[]".toByteArray()).writeTo(exchange)
        method == "GET" && path == "/v1/files" -> MockResponse(200, """{"files":{}}""".toByteArray()).writeTo(exchange)
        method == "POST" && path == "/v1/snapshots/$ts" -> MockResponse(201, ByteArray(0)).writeTo(exchange)
        method == "PUT" && path == "/v1/snapshots/$ts/metadata" -> MockResponse(422, ByteArray(0)).writeTo(exchange)
        else -> MockResponse(404, ByteArray(0)).writeTo(exchange)
      }
    }.use { server ->
      val archive = BarkupArchive(temp.newFolder(), clock)
      archive.prepare("scope-same-sec", "enroll-same-sec", emptyMap(), {}, byteArrayOf(1)) { main, _ -> main.write(2) }
      val client = BarkupClient(server.api, "bearer-same-sec", tls.httpClient())

      assertEquals(422, assertThrows(BarkupHttpException::class.java) { archive.publish("scope-same-sec", client) {} }.status)
      assertFalse("Expected no DELETE when timestamp did not roll over: $events", events.any { it.startsWith("DELETE ") })
    }
  }

  @Test
  fun `abortSnapshot enforces short deadline across DNS and route fallback and rejects 200`() {
    assertEquals(5_000L, BarkupClient.DEFAULT_ABORT_TIMEOUT_MS)
    val ts = "2026-12-29-04-00-00"

    MockBarkupServer(tls) { exchange ->
      MockResponse(200, ByteArray(0)).writeTo(exchange)
    }.use { server ->
      val client = BarkupClient(server.api, "abort-token", tls.httpClient())
      assertEquals(200, assertThrows(BarkupHttpException::class.java) { client.abortSnapshot(ts) }.status)
      val countBeforeInvalid = server.requestCount
      assertThrows(IllegalArgumentException::class.java) { client.abortSnapshot("../bad") }
      assertEquals(countBeforeInvalid, server.requestCount)
    }

    val dnsStarted = CountDownLatch(1)
    val releaseDns = CountDownLatch(1)
    val dnsFinished = CountDownLatch(1)
    try {
      val slowDns = object : okhttp3.Dns {
        override fun lookup(hostname: String): List<InetAddress> {
          dnsStarted.countDown()
          try {
            val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (true) {
              val remainingNanos = deadlineNanos - System.nanoTime()
              if (remainingNanos <= 0L) break
              try {
                if (releaseDns.await(remainingNanos, TimeUnit.NANOSECONDS)) break
              } catch (_: InterruptedException) {
                // Model a blocking DNS lookup that ignores thread interruption.
              }
            }
            return listOf(InetAddress.getByName("127.0.0.1"))
          } finally {
            dnsFinished.countDown()
          }
        }
      }
      val dnsHttp = tls.httpClient().newBuilder().dns(slowDns).build()
      val sawDnsStart = AtomicBoolean(false)
      val client = BarkupClient(
        barkupApi("https://barkup.invalid"),
        "abort-token",
        dnsHttp,
        abortTimeoutMillis = 30_000L,
        awaitAbortResult = { _, _ ->
          sawDnsStart.set(dnsStarted.await(10, TimeUnit.SECONDS))
          false
        }
      )
      assertThrows(java.net.SocketTimeoutException::class.java) { client.abortSnapshot(ts) }
      assertTrue("Expected DNS lookup to start before deadline", sawDnsStart.get())
      assertEquals("Expected caller to return while DNS is still blocked", 1L, dnsFinished.count)

      val abortThreadsBefore = Thread.getAllStackTraces().keys.count { it.name.startsWith("barkup-abort-") }
      val busyClient = BarkupClient(
        barkupApi("https://barkup.invalid"),
        "abort-token",
        dnsHttp,
        abortTimeoutMillis = 5_000L
      )
      val busyStartNanos = System.nanoTime()
      val busyError = assertThrows(IOException::class.java) { busyClient.abortSnapshot(ts) }
      val busyElapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - busyStartNanos)
      assertFalse("Expected busy skip instead of timeout: $busyError", busyError is java.net.SocketTimeoutException)
      assertTrue("Expected fast skip while worker is occupied, took ${busyElapsedMillis}ms", busyElapsedMillis < 1_000L)
      val abortThreadsAfter = Thread.getAllStackTraces().keys.count { it.name.startsWith("barkup-abort-") }
      assertEquals("Expected no additional abort worker thread to spawn", abortThreadsBefore, abortThreadsAfter)
      assertEquals("Expected DNS lookup to remain blocked during busy skip", 1L, dnsFinished.count)
    } finally {
      releaseDns.countDown()
      assertTrue("Expected blocked DNS lookup to exit", dnsFinished.await(5, TimeUnit.SECONDS))
      assertTrue("Expected abort worker to become idle", BarkupClient.awaitAbortWorkerIdle(5_000L))
    }

    val offer = BarkupOffer.parse(
      """{"collie_barkup_pairing":1,"url":"https://100.64.1.1:18083","token":"test","expires_at":"2099-01-01T00:00:00Z","routes":["https://100.64.1.1:18083","https://192.168.1.2:18083"],"certificate":"${tls.certificate}"}"""
    )
    val route1Started = CountDownLatch(1)
    val route1Release = CountDownLatch(1)
    val route1Finished = CountDownLatch(1)
    val attemptedHosts = CopyOnWriteArrayList<String>()
    try {
      val factory = object : javax.net.SocketFactory() {
        override fun createSocket() = object : Socket() {
          override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {
            val host = (endpoint as InetSocketAddress).address.hostAddress
            attemptedHosts.add(host)
            if (host == "192.168.1.2") {
              route1Started.countDown()
              try {
                val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (true) {
                  val remainingNanos = deadlineNanos - System.nanoTime()
                  if (remainingNanos <= 0L) break
                  try {
                    if (route1Release.await(remainingNanos, TimeUnit.NANOSECONDS)) break
                  } catch (_: InterruptedException) {
                    // Hold route 1 until released so fallback runs only after the deadline.
                  }
                }
              } finally {
                route1Finished.countDown()
              }
            }
            throw java.net.ConnectException("simulated slow route")
          }
        }
        override fun createSocket(host: String, port: Int): Socket = error("unexpected")
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = error("unexpected")
        override fun createSocket(host: InetAddress, port: Int): Socket = error("unexpected")
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = error("unexpected")
      }
      val base = tls.httpClient().newBuilder().socketFactory(factory).build()
      val sawRoute1Start = AtomicBoolean(false)
      val client = BarkupClient(
        offer.api,
        "abort-token",
        base,
        privateRoutes = offer.privateRoutes,
        abortTimeoutMillis = 30_000L,
        awaitAbortResult = { _, _ ->
          sawRoute1Start.set(route1Started.await(10, TimeUnit.SECONDS))
          false
        }
      )
      assertThrows(java.net.SocketTimeoutException::class.java) { client.abortSnapshot(ts) }
      assertTrue("Expected route 1 connect to start before deadline", sawRoute1Start.get())
    } finally {
      route1Release.countDown()
    }
    assertTrue("Expected route 1 connect to exit", route1Finished.await(5, TimeUnit.SECONDS))
    assertTrue("Expected abort worker to become idle", BarkupClient.awaitAbortWorkerIdle(5_000L))
    assertEquals(listOf("192.168.1.2"), attemptedHosts)
  }

  @Test
  fun `pruneFiles parses removed_bytes on 200 OK and returns Conflict on 409`() {
    val authHeaders = CopyOnWriteArrayList<String?>()
    val responses = ArrayDeque(
      listOf(
        MockResponse(200, """{"removed_bytes":4096}""".toByteArray()),
        MockResponse(200, """{"removed_bytes":0}""".toByteArray()),
        MockResponse(409, ByteArray(0))
      )
    )
    MockBarkupServer(tls) { exchange ->
      assertEquals("POST", exchange.requestMethod)
      assertEquals("/v1/files/prune", exchange.requestURI.rawPath)
      authHeaders.add(exchange.requestHeaders.getFirst("Authorization"))
      responses.removeFirst().writeTo(exchange)
    }.use { server ->
      val client = BarkupClient(server.api, "bearer-secret", tls.httpClient())
      assertEquals(BarkupPruneResult.Pruned(4096L), client.pruneFiles())
      assertEquals(BarkupPruneResult.Pruned(0L), client.pruneFiles())
      assertEquals(BarkupPruneResult.Conflict, client.pruneFiles())
      assertEquals(listOf("Bearer bearer-secret", "Bearer bearer-secret", "Bearer bearer-secret"), authHeaders)
      assertEquals(3, server.requestCount)
    }
  }

  @Test
  fun `pruneFiles rejects auth errors, server errors, redirects, malformed payloads, and disabled network`() {
    val trapHits = AtomicInteger(0)
    val responses = ArrayDeque(
      listOf(
        MockResponse(401, ByteArray(0)),
        MockResponse(403, ByteArray(0)),
        MockResponse(503, ByteArray(0)),
        MockResponse(302, ByteArray(0), mapOf("Location" to "/trap")),
        MockResponse(200, """{"removed_bytes":-1}""".toByteArray()),
        MockResponse(200, """{"removed_bytes":10,"extra":true}""".toByteArray()),
        MockResponse(200, """{}""".toByteArray())
      )
    )
    MockBarkupServer(tls) { exchange ->
      if (exchange.requestURI.rawPath == "/trap") {
        trapHits.incrementAndGet()
        MockResponse(200, """{"removed_bytes":99}""".toByteArray()).writeTo(exchange)
      } else {
        responses.removeFirst().writeTo(exchange)
      }
    }.use { server ->
      val client = BarkupClient(server.api, "bearer-secret", tls.httpClient())
      assertEquals(401, assertThrows(BarkupHttpException::class.java) { client.pruneFiles() }.status)
      assertEquals(403, assertThrows(BarkupHttpException::class.java) { client.pruneFiles() }.status)
      assertEquals(503, assertThrows(BarkupHttpException::class.java) { client.pruneFiles() }.status)
      assertEquals(302, assertThrows(BarkupHttpException::class.java) { client.pruneFiles() }.status)
      assertIoError("Invalid Barkup prune byte count") { client.pruneFiles() }
      assertIoError("Invalid Barkup prune response") { client.pruneFiles() }
      assertIoError("Invalid Barkup prune response") { client.pruneFiles() }
      assertEquals(0, trapHits.get())

      val requestsBeforeDisable = server.requestCount
      Networking.isEnabled = false
      assertIoError("Network is disabled") { client.pruneFiles() }
      assertEquals(requestsBeforeDisable, server.requestCount)
    }
  }

  @Test
  fun `Barkup allows only the portable settings member and enforces the download bound`() {
    val timestamp = "2026-11-27-12-34-56"
    val bytes = "CSET".toByteArray()
    MockBarkupServer(tls) { exchange ->
      assertEquals("/v1/snapshots/$timestamp/collie-settings", exchange.requestURI.rawPath)
      MockResponse(200, bytes).writeTo(exchange)
    }.use { server ->
      val client = BarkupClient(server.api, "tok-restore", tls.httpClient())
      val output = ByteArrayOutputStream()
      client.downloadSnapshotMember(timestamp, "collie-settings", output, maxBytes = 4)
      assertArrayEquals(bytes, output.toByteArray())
      assertThrows(IOException::class.java) { client.downloadSnapshotMember(timestamp, "collie-settings", output, maxBytes = 3) }
      assertThrows(IllegalArgumentException::class.java) { client.downloadSnapshotMember(timestamp, "device.collie-settings", output) }
    }
  }

  @Test
  fun `downloadSnapshotMember and downloadMedia support full 200 OK and 206 Partial Content ranges`() {
    val ts = "2026-11-27-12-34-56"
    val mediaName = "0123456789abcdef".repeat(4)
    val mainBytes = ByteArray(100_000) { ((it * 31) % 251).toByte() }
    val mediaBytes = ByteArray(150_000) { ((it * 17 + 7) % 251).toByte() }
    val emptyFiles = ByteArray(0)
    val seenRanges = CopyOnWriteArrayList<String?>()

    MockBarkupServer(tls) { exchange ->
      assertEquals("Bearer tok-restore", exchange.requestHeaders.getFirst("Authorization"))
      seenRanges.add(exchange.requestHeaders.getFirst("Range"))
      val payload = when (exchange.requestURI.rawPath) {
        "/v1/snapshots/$ts/main" -> mainBytes
        "/v1/snapshots/$ts/files" -> emptyFiles
        "/v1/files/${mediaName.take(2)}/$mediaName" -> mediaBytes
        else -> {
          MockResponse(404, ByteArray(0)).writeTo(exchange)
          return@MockBarkupServer
        }
      }
      serveRangePayload(exchange, payload)
    }.use { server ->
      val client = BarkupClient(server.api, "tok-restore", tls.httpClient())

      // Full 200 OK streaming downloads (including 0-byte manifest).
      val fullMain = ByteArrayOutputStream()
      val mainResult = client.downloadSnapshotMember(ts, "main", fullMain)
      assertEquals(mainBytes.size.toLong(), mainResult.bytesWritten)
      assertEquals(mainBytes.size.toLong(), mainResult.totalLength)
      assertFalse(mainResult.partial)
      assertArrayEquals(mainBytes, fullMain.toByteArray())

      val emptyOut = ByteArrayOutputStream()
      val emptyResult = client.downloadSnapshotMember(ts, "files", emptyOut)
      assertEquals(0L, emptyResult.bytesWritten)
      assertEquals(0L, emptyResult.totalLength)
      assertEquals(0, emptyOut.size())

      // 0-byte file downloadToFile handles 416 bytes */0 cleanly.
      val emptyDest = File(temp.newFolder(), "files")
      assertEquals(0L, client.downloadSnapshotMemberToFile(ts, "files", emptyDest))
      assertTrue(emptyDest.isFile)
      assertEquals(0L, emptyDest.length())

      // Explicit closed byte range (206 Partial Content).
      val sliceOut = ByteArrayOutputStream()
      val sliceResult = client.downloadMedia(mediaName, sliceOut, BarkupByteRange(1024L, 2047L))
      assertTrue(sliceResult.partial)
      assertEquals(1024L, sliceResult.rangeStart)
      assertEquals(1024L, sliceResult.bytesWritten)
      assertEquals(mediaBytes.size.toLong(), sliceResult.totalLength)
      assertArrayEquals(mediaBytes.copyOfRange(1024, 2048), sliceOut.toByteArray())

      // Open-ended byte range (206 Partial Content).
      val tailOut = ByteArrayOutputStream()
      val tailResult = client.downloadMedia(mediaName.take(2), mediaName, tailOut, BarkupByteRange(100_000L))
      assertTrue(tailResult.partial)
      assertEquals(100_000L, tailResult.rangeStart)
      assertEquals(50_000L, tailResult.bytesWritten)
      assertEquals(mediaBytes.size.toLong(), tailResult.totalLength)
      assertArrayEquals(mediaBytes.copyOfRange(100_000, mediaBytes.size), tailOut.toByteArray())

      // File resume via bounded Range chunk -> 206 Partial Content.
      val resumedFile = File(temp.newFolder(), mediaName)
      resumedFile.writeBytes(mediaBytes.copyOfRange(0, 70_000))
      val total = client.downloadMediaToFile(mediaName, resumedFile, resume = true)
      assertEquals(mediaBytes.size.toLong(), total)
      assertArrayEquals(mediaBytes, resumedFile.readBytes())

      // Resuming an already-complete file receives 416 with bytes */<length> and succeeds without re-download.
      val alreadyDone = client.downloadMediaToFile(mediaName, resumedFile, resume = true)
      assertEquals(mediaBytes.size.toLong(), alreadyDone)
      assertArrayEquals(mediaBytes, resumedFile.readBytes())

      assertTrue("bytes=1024-2047" in seenRanges)
      assertTrue("bytes=100000-" in seenRanges)
      assertTrue(seenRanges.any { it != null && it.startsWith("bytes=70000-") })
      assertTrue(seenRanges.any { it != null && it.startsWith("bytes=${mediaBytes.size}-") })
    }
  }

  @Test
  fun `range downloads reject malformed 206, wrong-end 206, chunked 206, duplicate Content-Range, non-identity encoding, and truncated streams`() {
    val ts = "2026-11-27-12-34-56"
    val mediaName = "abcdef0123456789".repeat(4)
    val step = AtomicInteger(0)

    MockBarkupServer(tls) { exchange ->
      when (step.getAndIncrement()) {
        // 0: Wrong Content-Range start on 206
        0 -> MockResponse(206, ByteArray(10), mapOf("Content-Range" to "bytes 0-9/100")).writeTo(exchange)
        // 1: Wrong Content-Range end on 206 (requested 0-15, server sends 0-9/100)
        1 -> MockResponse(206, ByteArray(10), mapOf("Content-Range" to "bytes 0-9/100")).writeTo(exchange)
        // 2: Malformed Content-Range on 206
        2 -> MockResponse(206, ByteArray(10), mapOf("Content-Range" to "bytes invalid")).writeTo(exchange)
        // 3: Duplicate Content-Range headers on 206
        3 -> {
          exchange.responseHeaders.add("Content-Range", "bytes 0-9/10")
          exchange.responseHeaders.add("Content-Range", "bytes 0-9/10")
          exchange.sendResponseHeaders(206, 10)
          exchange.responseBody.write(ByteArray(10))
          exchange.responseBody.close()
        }
        // 4: Chunked 206 (no Content-Length)
        4 -> {
          exchange.responseHeaders.add("Content-Range", "bytes 0-9/10")
          exchange.sendResponseHeaders(206, 0) // 0 => chunked Transfer-Encoding in JDK HttpServer
          exchange.responseBody.write(ByteArray(10))
          exchange.responseBody.close()
        }
        // 5: Non-identity Content-Encoding
        5 -> MockResponse(200, ByteArray(10), mapOf("Content-Encoding" to "gzip")).writeTo(exchange)
        // 6: Server returns 200 OK when caller requested non-zero range into an OutputStream
        6 -> MockResponse(200, ByteArray(100)).writeTo(exchange)
        // 7: Server returns 200 OK when downloadToFile requested resume -> client rewrites atomically from byte 0
        7 -> MockResponse(200, "full-rewritten-body".toByteArray()).writeTo(exchange)
        // 8: Truncated response body (Content-Length 50, only 10 bytes sent before close)
        else -> sendTruncated(exchange, 200, 50L, ByteArray(10))
      }
    }.use { server ->
      val client = BarkupClient(server.api, "tok-range", tls.httpClient())

      assertIoError("Unexpected Barkup Content-Range start") {
        client.downloadMedia(mediaName, ByteArrayOutputStream(), BarkupByteRange(50L))
      }
      assertIoError("Unexpected Barkup Content-Range end") {
        client.downloadMedia(mediaName, ByteArrayOutputStream(), BarkupByteRange(0L, 15L))
      }
      assertIoError("Invalid Barkup Content-Range") {
        client.downloadMedia(mediaName, ByteArrayOutputStream(), BarkupByteRange(0L, 9L))
      }
      assertIoError("Duplicate Barkup Content-Range") {
        client.downloadMedia(mediaName, ByteArrayOutputStream(), BarkupByteRange(0L, 9L))
      }
      assertIoError("Missing Barkup Content-Length") {
        client.downloadMedia(mediaName, ByteArrayOutputStream(), BarkupByteRange(0L, 9L))
      }
      assertIoError("Unsupported Barkup Content-Encoding") {
        client.downloadMedia(mediaName, ByteArrayOutputStream())
      }
      assertIoError("Barkup server ignored requested byte range") {
        client.downloadMedia(mediaName, ByteArrayOutputStream(), BarkupByteRange(50L))
      }

      val dest = File(temp.newFolder(), "main")
      dest.writeBytes("stale-partial".toByteArray())
      val rewritten = client.downloadSnapshotMemberToFile(ts, "main", dest, resume = true)
      assertEquals("full-rewritten-body".length.toLong(), rewritten)
      assertEquals("full-rewritten-body", dest.readText())

      assertThrows(ProtocolException::class.java) {
        client.downloadSnapshotMember(ts, "metadata", ByteArrayOutputStream())
      }
    }
  }

  @Test
  fun `416 mismatch deletes oversized partial file for clean retry and rejects in-bounds or malformed 416`() {
    val mediaName = "11".plus("22".repeat(31))
    val realPayload = "authoritative-remote-payload".toByteArray()
    val mode = AtomicInteger(0)

    MockBarkupServer(tls) { exchange ->
      when (mode.get()) {
        0 -> serveRangePayload(exchange, realPayload)
        // Server returns 416 with total > existingLength (invalid in-bounds 416)
        1 -> MockResponse(416, ByteArray(0), mapOf("Content-Range" to "bytes */9999")).writeTo(exchange)
        // Server returns 416 with malformed Content-Range
        else -> MockResponse(416, ByteArray(0), mapOf("Content-Range" to "bytes */not-a-number")).writeTo(exchange)
      }
    }.use { server ->
      val client = BarkupClient(server.api, "tok-416", tls.httpClient())
      val dest = File(temp.newFolder(), mediaName)

      // Oversized local partial file (> realPayload.size): 416 deletes dest, then retry fetches cleanly from byte 0.
      dest.writeBytes(ByteArray(realPayload.size + 25) { 0x55 })
      assertEquals(416, assertThrows(BarkupHttpException::class.java) {
        client.downloadMediaToFile(mediaName, dest, resume = true)
      }.status)
      assertFalse("Oversized partial file must be deleted on 416 mismatch", dest.exists())

      val downloaded = client.downloadMediaToFile(mediaName, dest, resume = true)
      assertEquals(realPayload.size.toLong(), downloaded)
      assertArrayEquals(realPayload, dest.readBytes())

      // In-bounds 416 (total > existingLength) fails as invalid response (not BarkupHttpException).
      mode.set(1)
      dest.writeBytes(ByteArray(10))
      assertIoError("Invalid Barkup 416 response for in-bounds range") {
        client.downloadMediaToFile(mediaName, dest, resume = true)
      }

      // Malformed 416 Content-Range fails as invalid response.
      mode.set(2)
      assertIoError("Invalid Barkup Content-Range") {
        client.downloadMediaToFile(mediaName, dest, resume = true)
      }
    }
  }

  @Test
  fun `maxBytes caps reject oversized 200, oversized 206 total, and oversized partial files`() {
    val ts = "2026-11-27-12-34-56"
    val mediaName = "33".plus("44".repeat(31))
    val payload = ByteArray(1024) { (it % 251).toByte() }
    val send200 = AtomicBoolean(false)

    MockBarkupServer(tls) { exchange ->
      if (send200.get()) {
        MockResponse(200, payload).writeTo(exchange)
      } else {
        serveRangePayload(exchange, payload)
      }
    }.use { server ->
      val client = BarkupClient(server.api, "tok-cap", tls.httpClient(), downloadChunkBytes = 256)

      // 200 OK exceeding maxBytes in download()
      send200.set(true)
      assertIoError("exceeds size limit") {
        client.downloadSnapshotMember(ts, "metadata", ByteArrayOutputStream(), maxBytes = 512L)
      }

      // 200 OK exceeding maxBytes in downloadToFile()
      val dest200 = File(temp.newFolder(), "meta-200")
      assertIoError("exceeds size limit") {
        client.downloadSnapshotMemberToFile(ts, "metadata", dest200, maxBytes = 512L)
      }
      assertFalse(dest200.exists())

      // 206 Partial Content total exceeding maxBytes in download() and downloadToFile()
      send200.set(false)
      assertIoError("exceeds size limit") {
        client.downloadMedia(mediaName, ByteArrayOutputStream(), BarkupByteRange(0L, 127L), maxBytes = 512L)
      }
      val dest206 = File(temp.newFolder(), "media-206")
      assertIoError("exceeds size limit") {
        client.downloadMediaToFile(mediaName, dest206, maxBytes = 512L)
      }
      assertFalse(dest206.exists())

      // Oversized existing partial file (> maxBytes) is deleted before any HTTP call
      val requestsBefore = server.requestCount
      val oversizedPartial = File(temp.newFolder(), "partial")
      oversizedPartial.writeBytes(ByteArray(600))
      assertIoError("exceeds size limit") {
        client.downloadMediaToFile(mediaName, oversizedPartial, resume = true, maxBytes = 512L)
      }
      assertFalse(oversizedPartial.exists())
      assertEquals(requestsBefore, server.requestCount)
    }
  }

  @Test
  fun `multi-chunk ranged downloadToFile and streamSnapshotMedia enforce constant total and support 200 fallback`() {
    val mediaName = "55".plus("66".repeat(31))
    val payload = ByteArray(55_000) { ((it * 19 + 5) % 251).toByte() }
    val seenRanges = CopyOnWriteArrayList<String?>()
    val mode = AtomicInteger(0) // 0 = normal 206, 1 = mutate total on chunk 2, 2 = return 200 on chunk 2, 3 = initial 200 fallback

    MockBarkupServer(tls) { exchange ->
      val rangeHeader = exchange.requestHeaders.getFirst("Range")
      seenRanges.add(rangeHeader)
      when (mode.get()) {
        0 -> serveRangePayload(exchange, payload)
        1 -> {
          if (rangeHeader == "bytes=0-16383") {
            serveRangePayload(exchange, payload)
          } else {
            MockResponse(206, ByteArray(16_384), mapOf("Content-Range" to "bytes 16384-32767/${payload.size + 100}")).writeTo(exchange)
          }
        }
        2 -> {
          if (rangeHeader == "bytes=0-16383") {
            serveRangePayload(exchange, payload)
          } else {
            MockResponse(200, payload).writeTo(exchange)
          }
        }
        else -> MockResponse(200, payload).writeTo(exchange)
      }
    }.use { server ->
      val client = BarkupClient(server.api, "tok-chunk", tls.httpClient(), downloadChunkBytes = 16_384L)

      // 4 bounded chunks in downloadToFile
      val dest = File(temp.newFolder(), mediaName)
      val written = client.downloadMediaToFile(mediaName, dest, resume = true)
      assertEquals(payload.size.toLong(), written)
      assertArrayEquals(payload, dest.readBytes())
      assertEquals(
        listOf("bytes=0-16383", "bytes=16384-32767", "bytes=32768-49151", "bytes=49152-54999"),
        seenRanges.toList()
      )

      // 4 bounded chunks in streamSnapshotMedia
      seenRanges.clear()
      val manifest = temp.newFile("chunked-manifest")
      ArchivedFilesWriter(manifest.outputStream()).use { it.write(FilesFrame(mediaName = mediaName)) }
      val repo = BarkupRestoreRepository(
        stagingRoot = File(temp.newFolder(), "restore"),
        httpFactory = tls::httpClient,
        isEnabled = { true },
        downloadChunkBytes = 16_384L
      )
      val session = BarkupRestoreSession(server.api, "tok-chunk")
      val streamed = ByteArrayOutputStream()
      assertEquals(listOf(mediaName), repo.streamSnapshotMedia(session, manifest) { streamed })
      assertArrayEquals(payload, streamed.toByteArray())
      assertEquals(
        listOf("bytes=0-16383", "bytes=16384-32767", "bytes=32768-49151", "bytes=49152-54999"),
        seenRanges.toList()
      )

      // Changing Content-Range total mid-download is rejected
      mode.set(1)
      assertIoError("total changed during download") {
        client.downloadMediaToFile(mediaName, File(temp.newFolder(), "changed-total"), resume = false)
      }
      assertIoError("total changed during download") {
        client.downloadMediaChunked(mediaName, ByteArrayOutputStream())
      }

      // Switching from 206 to 200 mid-download is rejected
      mode.set(2)
      assertIoError("ignored byte range during chunked download") {
        client.downloadMediaToFile(mediaName, File(temp.newFolder(), "mid-200"), resume = false)
      }

      // Initial 200 OK fallback works cleanly for servers that do not support ranges
      mode.set(3)
      val fallbackDest = File(temp.newFolder(), "fallback-200")
      assertEquals(payload.size.toLong(), client.downloadMediaToFile(mediaName, fallbackDest, resume = true))
      assertArrayEquals(payload, fallbackDest.readBytes())
      val fallbackOut = ByteArrayOutputStream()
      assertEquals(payload.size.toLong(), client.downloadMediaChunked(mediaName, fallbackOut))
      assertArrayEquals(payload, fallbackOut.toByteArray())
    }
  }

  @Test
  fun `resume false starts from byte 0, atomically replaces on success, and preserves destination on failure`() {
    val mediaName = "77".plus("88".repeat(31))
    val payload = ByteArray(20_000) { ((it * 7 + 3) % 251).toByte() }
    val seenRanges = CopyOnWriteArrayList<String?>()
    val dropMidway = AtomicBoolean(true)

    MockBarkupServer(tls) { exchange ->
      seenRanges.add(exchange.requestHeaders.getFirst("Range"))
      if (dropMidway.get()) {
        exchange.responseHeaders.add("Content-Range", "bytes 0-${payload.size - 1}/${payload.size}")
        sendTruncated(exchange, 206, payload.size.toLong(), payload.copyOfRange(0, 5_000))
      } else {
        serveRangePayload(exchange, payload)
      }
    }.use { server ->
      val client = BarkupClient(server.api, "tok-noresume", tls.httpClient())
      val dir = temp.newFolder()
      val dest = File(dir, mediaName)
      val original = "keep-original-on-failure".toByteArray()
      dest.writeBytes(original)

      // Mid-stream failure with resume = false preserves original destination and cleans up temp file
      assertThrows(ProtocolException::class.java) {
        client.downloadMediaToFile(mediaName, dest, resume = false)
      }
      assertTrue(seenRanges.single()!!.startsWith("bytes=0-"))
      assertArrayEquals(original, dest.readBytes())
      assertEquals(listOf(mediaName), dir.list()?.toList())

      // Success with resume = false starts at byte 0 and atomically replaces destination
      dropMidway.set(false)
      seenRanges.clear()
      val total = client.downloadMediaToFile(mediaName, dest, resume = false)
      assertEquals(payload.size.toLong(), total)
      assertTrue(seenRanges.single()!!.startsWith("bytes=0-"))
      assertArrayEquals(payload, dest.readBytes())
      assertEquals(listOf(mediaName), dir.list()?.toList())
    }
  }

  @Test
  fun `BarkupNetworkPolicy transition mid-download aborts transfer cleanly`() {
    val mediaName = "99".plus("aa".repeat(31))
    val payload = ByteArray(40_000) { (it % 251).toByte() }
    val chunkCount = AtomicInteger(0)

    MockBarkupServer(tls) { exchange ->
      val index = chunkCount.getAndIncrement()
      if (index == 1) {
        BarkupNetworkPolicy.transition { /* rotate network generation mid-download */ }
        runCatching { serveRangePayload(exchange, payload) }
      } else {
        serveRangePayload(exchange, payload)
      }
    }.use { server ->
      val client = BarkupClient(server.api, "tok-policy", tls.httpClient(), downloadChunkBytes = 10_000L)
      val dest = File(temp.newFolder(), mediaName)
      val error = assertThrows(IOException::class.java) {
        client.downloadMediaToFile(mediaName, dest, resume = false)
      }
      // The abort surfaces either as the policy error or as whatever the TLS stack reports for the socket the
      // transition closed, so check the outcome rather than the wording.
      assertFalse("Expected policy/abort IOException, got HTTP ${(error as? BarkupHttpException)?.status}", error is BarkupHttpException)
      assertFalse(dest.exists())

      // Any subsequent call on the stale client fails immediately with generation mismatch before hitting the network.
      val requestsAfterTransition = server.requestCount
      assertIoError("Barkup network policy changed") {
        client.downloadMediaToFile(mediaName, dest, resume = false)
      }
      assertEquals(requestsAfterTransition, server.requestCount)
    }
  }

  @Test
  fun `path traversal and invalid path segments are rejected before any HTTP call`() {
    MockBarkupServer(tls) { exchange ->
      MockResponse(200, ByteArray(0)).writeTo(exchange)
    }.use { server ->
      val client = BarkupClient(server.api, "tok-sec", tls.httpClient())
      val validTs = "2026-11-27-12-34-56"
      val validName = "a1".plus("b".repeat(62))
      val dest = File(temp.newFolder(), "out")

      val badTimestamps = listOf("../2026-11-27-12-34-56", "..", "2026-11-27-12-34-56/../../etc", "2026-11-27-12-34-56%2f..", "signal-backup-$validTs", "")
      for (ts in badTimestamps) {
        assertThrows(IllegalArgumentException::class.java) { client.downloadSnapshotMember(ts, "main", ByteArrayOutputStream()) }
        assertThrows(IllegalArgumentException::class.java) { client.downloadSnapshotMemberToFile(ts, "main", dest) }
      }

      val badMembers = listOf("../metadata", "..", "main/extra", "secret", "")
      for (member in badMembers) {
        assertThrows(IllegalArgumentException::class.java) { client.downloadSnapshotMember(validTs, member, ByteArrayOutputStream()) }
        assertThrows(IllegalArgumentException::class.java) { client.downloadSnapshotMemberToFile(validTs, member, dest) }
      }

      val badMediaPairs = listOf(
        ".." to validName,
        "a/" to validName,
        "A1" to validName,
        "ff" to validName, // shard mismatch
        "a1" to "../$validName",
        "a1" to validName.uppercase(),
        "a1" to "a1".plus("b".repeat(61)),
        "a1" to "a1".plus("g".repeat(62))
      )
      for ((shard, name) in badMediaPairs) {
        assertThrows(IllegalArgumentException::class.java) { client.downloadMedia(shard, name, ByteArrayOutputStream()) }
        assertThrows(IllegalArgumentException::class.java) { client.downloadMediaToFile(shard, name, dest) }
        assertThrows(IllegalArgumentException::class.java) { client.downloadMediaChunked(shard, name, ByteArrayOutputStream()) }
      }

      assertEquals(0, server.requestCount)
    }
  }

  @Test
  fun `redirects are rejected on snapshot list, snapshot member downloads, and media downloads`() {
    val trapHits = AtomicInteger(0)
    val ts = "2026-11-27-12-34-56"
    val mediaName = "de".plus("f0".repeat(31))

    MockBarkupServer(tls) { exchange ->
      if (exchange.requestURI.rawPath == "/trap") {
        trapHits.incrementAndGet()
        MockResponse(200, "leaked".toByteArray()).writeTo(exchange)
      } else {
        MockResponse(307, ByteArray(0), mapOf("Location" to "/trap")).writeTo(exchange)
      }
    }.use { server ->
      val client = BarkupClient(server.api, "tok-redir", tls.httpClient())
      val dest = File(temp.newFolder(), "out")

      assertEquals(307, assertThrows(BarkupHttpException::class.java) { client.snapshots() }.status)
      assertEquals(307, assertThrows(BarkupHttpException::class.java) { client.downloadSnapshotMember(ts, "main", ByteArrayOutputStream()) }.status)
      assertEquals(307, assertThrows(BarkupHttpException::class.java) { client.downloadSnapshotMemberToFile(ts, "main", dest) }.status)
      assertEquals(307, assertThrows(BarkupHttpException::class.java) { client.downloadMedia(mediaName, ByteArrayOutputStream()) }.status)
      assertEquals(307, assertThrows(BarkupHttpException::class.java) { client.downloadMediaToFile(mediaName, dest) }.status)
      assertEquals(0, trapHits.get())
    }
  }

  @Test
  fun `BarkupRestoreRepository fails closed when CollieFlags barkupRemoteBackup is disabled`() {
    assertFalse("Unit tests run on Stable debug build where barkupRemoteBackup is false", CollieFlags.barkupRemoteBackup)
    MockBarkupServer(tls) { exchange ->
      MockResponse(200, "[]".toByteArray()).writeTo(exchange)
    }.use { server ->
      val staging = File(temp.newFolder(), "restore")
      val repo = BarkupRestoreRepository(stagingRoot = staging, httpFactory = tls::httpClient)
      val session = BarkupRestoreSession(server.api, "tok-disabled")
      val offerJson = """{"collie_barkup_pairing":1,"url":"${server.api}","token":"restore-offer","expires_at":"2099-01-01T00:00:00Z"}"""

      assertNull(repo.activeSession())
      assertThrows(BarkupRestoreDisabledException::class.java) { repo.redeemOffer(offerJson) }
      assertThrows(BarkupRestoreDisabledException::class.java) { runBlocking { repo.redeemOfferCancellable(offerJson) } }
      assertThrows(BarkupRestoreDisabledException::class.java) { runBlocking { repo.listSnapshots(session) } }
      assertThrows(BarkupRestoreDisabledException::class.java) { repo.discoverLatestSnapshot(session) }
      assertThrows(BarkupRestoreDisabledException::class.java) { repo.fetchSnapshot(session) }
      assertThrows(BarkupRestoreDisabledException::class.java) {
        repo.streamSnapshotMedia(session, File(staging, "files")) { ByteArrayOutputStream() }
      }
      assertEquals(0, server.requestCount)
      assertFalse(staging.exists())
    }
  }

  @Test
  fun `parseFilesManifest enforces canonical Barkup v1 wire format, varint hygiene, and size or entry caps`() {
    val canonicalHex = "420a4030313233343536373839616263646566303132333435363738396162636465663031323334353637383961626364656630313233343536373839616263646566"
    val canonicalBytes = canonicalHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val canonicalFile = temp.newFile("canonical-files")
    canonicalFile.writeBytes(canonicalBytes)
    assertEquals(
      listOf("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"),
      BarkupRestoreRepository.parseFilesManifest(canonicalFile)
    )

    val emptyManifest = temp.newFile("empty-files")
    assertEquals(emptyList<String>(), BarkupRestoreRepository.parseFilesManifest(emptyManifest))

    val traversalManifest = temp.newFile("traversal-files")
    ArchivedFilesWriter(traversalManifest.outputStream()).use { writer ->
      writer.write(FilesFrame(mediaName = "../" + "0".repeat(61)))
    }
    assertIoError("Invalid Barkup manifest media name") { BarkupRestoreRepository.parseFilesManifest(traversalManifest) }

    val unknownFieldManifest = temp.newFile("unknown-field-files")
    val validFrame = FilesFrame(mediaName = "0123456789abcdef".repeat(4)).encode()
    val withUnknown = validFrame + byteArrayOf(0x10, 0x01)
    unknownFieldManifest.writeBytes(byteArrayOf(withUnknown.size.toByte()) + withUnknown)
    assertIoError("Invalid Barkup manifest frame") { BarkupRestoreRepository.parseFilesManifest(unknownFieldManifest) }

    // Duplicate field 1 inside one frame (<= 128 bytes: short field 1 + valid 64-hex field 1 = 69 bytes)
    val dupField1 = byteArrayOf(0x0a, 0x01, 'a'.code.toByte()) + validFrame
    val dupFieldManifest = temp.newFile("dup-field1-files")
    dupFieldManifest.writeBytes(byteArrayOf(dupField1.size.toByte()) + dupField1)
    assertIoError("Invalid Barkup manifest frame") { BarkupRestoreRepository.parseFilesManifest(dupFieldManifest) }

    // Frame length > MAX_MANIFEST_FRAME_BYTES (128): varint 129 = 0x81 0x01
    val tooLongFrame = temp.newFile("too-long-frame")
    tooLongFrame.writeBytes(byteArrayOf(0x81.toByte(), 0x01) + ByteArray(129))
    assertIoError("Invalid Barkup manifest frame length") { BarkupRestoreRepository.parseFilesManifest(tooLongFrame) }

    // 5th-byte varint overflow (shift == 28 && next > 0x07)
    val overflowVarint = temp.newFile("overflow-varint")
    overflowVarint.writeBytes(byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x08))
    assertIoError("Overflowing Barkup manifest varint") { BarkupRestoreRepository.parseFilesManifest(overflowVarint) }

    // Non-canonical overlong varint (66 encoded as 0xc2 0x00 instead of 0x42)
    val overlongVarint = temp.newFile("overlong-varint")
    overlongVarint.writeBytes(byteArrayOf(0xc2.toByte(), 0x00) + validFrame)
    assertIoError("Non-canonical overlong Barkup manifest varint") { BarkupRestoreRepository.parseFilesManifest(overlongVarint) }

    // Truncated frame
    val truncatedManifest = temp.newFile("truncated-files")
    truncatedManifest.writeBytes(canonicalBytes.copyOfRange(0, 12))
    assertThrows(EOFException::class.java) { BarkupRestoreRepository.parseFilesManifest(truncatedManifest) }

    // Byte cap & entry cap
    val twoEntries = temp.newFile("two-entries")
    twoEntries.writeBytes(canonicalBytes + canonicalBytes)
    assertIoError("exceeds size limit") { BarkupRestoreRepository.parseFilesManifest(twoEntries, maxBytes = canonicalBytes.size.toLong()) }
    assertIoError("exceeds entry limit") { BarkupRestoreRepository.parseFilesManifest(twoEntries, maxEntries = 1) }
  }

  @Test
  fun `authenticate metadata and main before downloading files manifest and enforce metadata version`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val fixture = createSnapshotFixture(metadataVersion = 1)
    val futureFixture = createSnapshotFixture(metadataVersion = LocalArchiver.VERSION + 1)
    val ts = "2026-11-27-12-34-56"
    val filesHits = AtomicInteger(0)
    val mainHits = AtomicInteger(0)
    val mediaHits = AtomicInteger(0)
    val serveFuture = AtomicBoolean(false)

    MockBarkupServer(tls) { exchange ->
      val active = if (serveFuture.get()) futureFixture else fixture
      when (exchange.requestURI.rawPath) {
        "/v1/snapshots" -> MockResponse(200, """["signal-backup-$ts"]""".toByteArray()).writeTo(exchange)
        "/v1/snapshots/$ts/metadata" -> serveRangePayload(exchange, active.metadataBytes)
        "/v1/snapshots/$ts/main" -> {
          mainHits.incrementAndGet()
          serveRangePayload(exchange, active.mainBytes)
        }
        "/v1/snapshots/$ts/files" -> {
          filesHits.incrementAndGet()
          serveRangePayload(exchange, active.filesManifestBytes)
        }
        else -> {
          mediaHits.incrementAndGet()
          MockResponse(404, ByteArray(0)).writeTo(exchange)
        }
      }
    }.use { server ->
      val staging = File(temp.newFolder(), "restore-auth")
      val repo = BarkupRestoreRepository(stagingRoot = staging, httpFactory = tls::httpClient, isEnabled = { true })
      val session = BarkupRestoreSession(server.api, "tok-auth")
      val wrongKey = MessageBackupKey(Util.getSecretBytes(32))

      // Wrong key in importSnapshot fails BEFORE requesting files or media and clears active staging
      val wrongResult = runBlocking {
        repo.importSnapshot(
          context = context,
          session = session,
          selfData = dummySelfData(),
          messageBackupKey = wrongKey,
          runImport = { error("runImport must not be called on wrong key") }
        )
      }
      assertEquals(RestoreResult.failure(LocalArchiver.RestoreFailure.ImportFailed), wrongResult)
      assertEquals(1, mainHits.get())
      assertEquals(0, filesHits.get())
      assertEquals(0, mediaHits.get())
      assertFalse(File(staging, "active").exists())

      // Wrong key in fetchSnapshot also fails BEFORE requesting files or media and clears active staging
      assertThrows(BarkupInvalidKeyException::class.java) {
        repo.fetchSnapshot(session, context = context, messageBackupKey = wrongKey)
      }
      assertEquals(0, filesHits.get())
      assertEquals(0, mediaHits.get())
      assertFalse(File(staging, "active").exists())

      // Future metadata.version fails BEFORE requesting main or files
      serveFuture.set(true)
      val mainBeforeFuture = mainHits.get()
      val versionResult = runBlocking {
        repo.importSnapshot(
          context = context,
          session = session,
          selfData = dummySelfData(),
          messageBackupKey = futureFixture.key,
          runImport = { error("runImport must not be called on unsupported version") }
        )
      }
      assertEquals(
        RestoreResult.failure(LocalArchiver.RestoreFailure.VersionMismatch(LocalArchiver.VERSION + 1, LocalArchiver.VERSION)),
        versionResult
      )
      assertEquals(mainBeforeFuture, mainHits.get())
      assertEquals(0, filesHits.get())
      assertFalse(File(staging, "active").exists())
    }
  }

  @Test
  fun `files done marker is written only after parseFilesManifest succeeds and invalid manifest is deleted`() {
    val fixture = createSnapshotFixture()
    val ts = "2026-11-27-12-34-56"
    val serveCorruptFiles = AtomicBoolean(true)

    MockBarkupServer(tls) { exchange ->
      when (exchange.requestURI.rawPath) {
        "/v1/snapshots/$ts/metadata" -> serveRangePayload(exchange, fixture.metadataBytes)
        "/v1/snapshots/$ts/main" -> serveRangePayload(exchange, fixture.mainBytes)
        "/v1/snapshots/$ts/files" -> {
          val bytes = if (serveCorruptFiles.get()) byteArrayOf(0x05, 0x0a, 0x03, 0x41, 0x42, 0x43) else fixture.filesManifestBytes
          serveRangePayload(exchange, bytes)
        }
        "/v1/files/${fixture.photoName.take(2)}/${fixture.photoName}" -> serveRangePayload(exchange, fixture.photoCipher)
        "/v1/files/${fixture.stickerName.take(2)}/${fixture.stickerName}" -> serveRangePayload(exchange, fixture.stickerCipher)
        else -> MockResponse(404, ByteArray(0)).writeTo(exchange)
      }
    }.use { server ->
      val staging = File(temp.newFolder(), "restore-files-order")
      val repo = BarkupRestoreRepository(stagingRoot = staging, httpFactory = tls::httpClient, isEnabled = { true })
      val session = BarkupRestoreSession(server.api, "tok-files")

      assertIoError("Invalid Barkup manifest frame") {
        repo.fetchSnapshot(session, timestamp = ts, downloadMedia = false)
      }
      val filesDone = File(staging, "active/state/members/files.done")
      val filesPath = File(staging, "active/SignalBackups/signal-backup-$ts/files")
      assertFalse("files.done must not exist after parse failure", filesDone.exists())
      assertFalse("invalid files manifest must be deleted", filesPath.exists())

      // Next attempt with valid files manifest succeeds and writes files.done
      serveCorruptFiles.set(false)
      val staged = repo.fetchSnapshot(session, timestamp = ts, downloadMedia = false)
      assertTrue(filesDone.isFile)
      assertTrue(filesPath.isFile)
      assertEquals(listOf(fixture.photoName, fixture.stickerName), staged.referencedMedia)
    }
  }

  @Test
  fun `cross-session staging identity hashes api token timestamp without persisting secrets and wipes on change`() {
    val fixture = createSnapshotFixture()
    val ts = "2026-11-27-12-34-56"
    val metadataRequests = AtomicInteger(0)

    MockBarkupServer(tls) { exchange ->
      when (exchange.requestURI.rawPath) {
        "/v1/snapshots/$ts/metadata" -> {
          metadataRequests.incrementAndGet()
          serveRangePayload(exchange, fixture.metadataBytes)
        }
        "/v1/snapshots/$ts/main" -> serveRangePayload(exchange, fixture.mainBytes)
        "/v1/snapshots/$ts/files" -> serveRangePayload(exchange, fixture.filesManifestBytes)
        "/v1/files/${fixture.photoName.take(2)}/${fixture.photoName}" -> serveRangePayload(exchange, fixture.photoCipher)
        "/v1/files/${fixture.stickerName.take(2)}/${fixture.stickerName}" -> serveRangePayload(exchange, fixture.stickerCipher)
        else -> MockResponse(404, ByteArray(0)).writeTo(exchange)
      }
    }.use { server ->
      val staging = File(temp.newFolder(), "restore-session")
      val repo = BarkupRestoreRepository(stagingRoot = staging, httpFactory = tls::httpClient, isEnabled = { true })
      val tokenA = "secret-session-token-AAA"
      val tokenB = "secret-session-token-BBB"
      val sessionA = BarkupRestoreSession(server.api, tokenA)
      val sessionB = BarkupRestoreSession(server.api, tokenB)

      val stagedA = repo.fetchSnapshot(sessionA, timestamp = ts, downloadMedia = false)
      assertEquals(1, metadataRequests.get())

      // Verify state/identity holds only a 64-hex SHA-256 digest and NEVER raw token or URL anywhere in state/
      val identityFile = File(staging, "active/state/identity")
      assertTrue(identityFile.isFile)
      val digestA = identityFile.readText(Charsets.US_ASCII)
      assertTrue(BARKUP_MEDIA_NAME.matches(digestA))
      assertEquals(BarkupRestoreRepository.stagingIdentity(sessionA, ts), digestA)
      File(staging, "active/state").walkTopDown().filter(File::isFile).forEach { file ->
        val content = file.readText(Charsets.UTF_8)
        assertFalse("Raw token must never be written to staging state", content.contains(tokenA))
        assertFalse("Raw URL must never be written to staging state", content.contains("127.0.0.1"))
      }

      // Calling fetchSnapshotMedia with sessionB against sessionA's staged snapshot is rejected
      assertIoError("staging identity does not match session") {
        repo.fetchSnapshotMedia(sessionB, stagedA)
      }

      // Fetching same timestamp with sessionB wipes active staging and re-downloads metadata
      repo.fetchSnapshot(sessionB, timestamp = ts, downloadMedia = false)
      assertEquals(2, metadataRequests.get())
      val digestB = identityFile.readText(Charsets.US_ASCII)
      assertNotEquals(digestA, digestB)
      assertEquals(BarkupRestoreRepository.stagingIdentity(sessionB, ts), digestB)
    }
  }

  @Test
  fun `symlink rejection, fetchSnapshotMedia validation, and dangling-symlink clearStaging`() {
    val fixture = createSnapshotFixture()
    val ts = "2026-11-27-12-34-56"
    MockBarkupServer(tls) { exchange ->
      when (exchange.requestURI.rawPath) {
        "/v1/snapshots/$ts/metadata" -> serveRangePayload(exchange, fixture.metadataBytes)
        "/v1/snapshots/$ts/main" -> serveRangePayload(exchange, fixture.mainBytes)
        "/v1/snapshots/$ts/files" -> serveRangePayload(exchange, fixture.filesManifestBytes)
        "/v1/files/${fixture.photoName.take(2)}/${fixture.photoName}" -> serveRangePayload(exchange, fixture.photoCipher)
        "/v1/files/${fixture.stickerName.take(2)}/${fixture.stickerName}" -> serveRangePayload(exchange, fixture.stickerCipher)
        else -> MockResponse(404, ByteArray(0)).writeTo(exchange)
      }
    }.use { server ->
      val outsideDir = temp.newFolder("outside")
      val outsideSentinel = File(outsideDir, "precious.txt").apply { writeText("do-not-delete") }

      val staging = File(temp.newFolder(), "restore-symlink")
      val repo = BarkupRestoreRepository(stagingRoot = staging, httpFactory = tls::httpClient, isEnabled = { true })
      val session = BarkupRestoreSession(server.api, "tok-sym")

      val staged = repo.fetchSnapshot(session, timestamp = ts, downloadMedia = false)
      val requestsBeforeValidation = server.requestCount

      // Invalid mediaName, invalid timestamp, and escaped archiveRoot are rejected BEFORE any HTTP call
      assertThrows(IllegalArgumentException::class.java) {
        repo.fetchSnapshotMedia(session, staged.copy(referencedMedia = listOf("../" + "0".repeat(61))))
      }
      assertThrows(IllegalArgumentException::class.java) {
        repo.fetchSnapshotMedia(session, staged.copy(timestamp = "../$ts"))
      }
      assertIoError("escapes staging root") {
        repo.fetchSnapshotMedia(session, staged.copy(archiveRoot = outsideDir))
      }
      assertEquals(requestsBeforeValidation, server.requestCount)

      // Symlinked shard directory inside staging is rejected before writing
      val shardDir = File(staged.signalBackupsDir, "files/${fixture.photoName.take(2)}")
      Files.createSymbolicLink(shardDir.toPath(), outsideDir.toPath())
      assertIoError("symbolic link") {
        repo.fetchSnapshotMedia(session, staged)
      }
      assertFalse(File(outsideDir, fixture.photoName).exists())

      // Symlinked downloadToFile destination is rejected before HTTP
      val symlinkDest = File(temp.newFolder(), "sym-dest")
      Files.createSymbolicLink(symlinkDest.toPath(), File(outsideDir, "target").toPath())
      val client = BarkupClient(server.api, "tok-sym", tls.httpClient())
      val requestsBeforeClientSym = server.requestCount
      assertIoError("symbolic link") {
        client.downloadMediaToFile(fixture.photoName, symlinkDest)
      }
      assertEquals(requestsBeforeClientSym, server.requestCount)

      // Dangling symlink and symlinked dir inside stagingRoot are removed by clearStaging without touching outsideDir
      val danglingLink = File(staging, "dangling-link")
      Files.createSymbolicLink(danglingLink.toPath(), File(outsideDir, "nonexistent-target").toPath())
      assertTrue(Files.isSymbolicLink(danglingLink.toPath()))

      repo.clearStaging()
      assertFalse(Files.exists(staging.toPath(), LinkOption.NOFOLLOW_LINKS))
      assertTrue("clearStaging must never traverse symlinked directory", outsideSentinel.isFile)
      assertEquals("do-not-delete", outsideSentinel.readText())
    }
  }

  @Test
  fun `importSnapshot runs on IO, hands off media after runImport in isolated subdir, and cleans up on failure or cancel`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val fixture = createSnapshotFixture()
    val ts = "2026-11-27-12-34-56"
    val blockDownload = CountDownLatch(1)
    val releaseDownload = CountDownLatch(1)
    val pauseOnMain = AtomicBoolean(false)

    MockBarkupServer(tls) { exchange ->
      when (exchange.requestURI.rawPath) {
        "/v1/snapshots" -> MockResponse(200, """["signal-backup-$ts"]""".toByteArray()).writeTo(exchange)
        "/v1/snapshots/$ts/metadata" -> serveRangePayload(exchange, fixture.metadataBytes)
        "/v1/snapshots/$ts/main" -> {
          if (pauseOnMain.get()) {
            blockDownload.countDown()
            releaseDownload.await(5, TimeUnit.SECONDS)
            runCatching { serveRangePayload(exchange, fixture.mainBytes) }
          } else {
            serveRangePayload(exchange, fixture.mainBytes)
          }
        }
        "/v1/snapshots/$ts/files" -> serveRangePayload(exchange, fixture.filesManifestBytes)
        "/v1/files/${fixture.photoName.take(2)}/${fixture.photoName}" -> serveRangePayload(exchange, fixture.photoCipher)
        "/v1/files/${fixture.stickerName.take(2)}/${fixture.stickerName}" -> serveRangePayload(exchange, fixture.stickerCipher)
        else -> MockResponse(404, ByteArray(0)).writeTo(exchange)
      }
    }.use { server ->
      val staging = File(temp.newFolder(), "restore-import")
      val repo = BarkupRestoreRepository(stagingRoot = staging, httpFactory = tls::httpClient, isEnabled = { true })
      val session = BarkupRestoreSession(server.api, "tok-import")

      mockkObject(LocalArchiver)
      try {
        val events = CopyOnWriteArrayList<String>()
        val handedOffRoot = AtomicReference<File?>()
        val runImportThread = AtomicReference<String?>()

        coEvery { LocalArchiver.import(any(), any(), any(), any()) } coAnswers {
          val runImport = arg<suspend (() -> ImportResult) -> ImportResult>(3)
          val importRes = runImport {
            events.add("importBackup")
            ImportResult.Success(backupTime = 1_764_246_896_000L, selfRecipientId = RecipientId.from(1))
          }
          events.add("afterRunImport")
          if (importRes is ImportResult.Success) {
            RestoreResult.success(LocalArchiver.RestoreSuccess.FullSuccess)
          } else {
            RestoreResult.failure(LocalArchiver.RestoreFailure.ImportFailed)
          }
        }

        val callerThreadName = Thread.currentThread().name
        val result = runBlocking {
          repo.importSnapshot(
            context = context,
            session = session,
            selfData = dummySelfData(),
            messageBackupKey = fixture.key,
            onMediaStaged = { root ->
              events.add("onMediaStaged")
              handedOffRoot.set(root)
            },
            runImport = { importBackup ->
              runImportThread.set(Thread.currentThread().name)
              events.add("enterRunImport")
              val res = importBackup()
              events.add("exitRunImport")
              res
            }
          )
        }

        assertEquals(RestoreResult.success(LocalArchiver.RestoreSuccess.FullSuccess), result)
        assertNotEquals("importSnapshot must run on Dispatchers.IO", callerThreadName, runImportThread.get())
        assertEquals(
          listOf("enterRunImport", "importBackup", "exitRunImport", "afterRunImport", "onMediaStaged"),
          events.toList()
        )
        val firstHandoff = requireNotNull(handedOffRoot.get())
        assertTrue(firstHandoff.isDirectory)
        val firstPhoto = File(firstHandoff, "SignalBackups/files/${fixture.photoName.take(2)}/${fixture.photoName}")
        assertTrue(firstPhoto.isFile)

        // Starting a new restore (even with a different session) MUST NOT wipe the handed-off directory!
        val otherSession = BarkupRestoreSession(server.api, "tok-other-restore")
        repo.fetchSnapshot(otherSession, timestamp = ts, downloadMedia = false)
        assertTrue("Handed-off media must remain intact for async media job", firstPhoto.isFile)
        assertArrayEquals(fixture.photoCipher, firstPhoto.readBytes())

        // The database can succeed before registration fails to apply the recovery key.
        val beforeKeyFailure = File(staging, "handoffs").list()?.toSet().orEmpty()
        assertThrows(IllegalStateException::class.java) {
          runBlocking {
            repo.importSnapshot(
              context = context,
              session = session,
              selfData = dummySelfData(),
              messageBackupKey = fixture.key,
              onMediaStaged = { throw AssertionError("Media queued before key adoption") },
              runImport = { importBackup ->
                importBackup()
                error("Key adoption failed")
              }
            )
          }
        }
        assertEquals(beforeKeyFailure, File(staging, "handoffs").list()?.toSet().orEmpty())

        // Terminal failure in LocalArchiver.import cleans up its own handoff directory without touching firstHandoff
        val handoffsBeforeFailure = File(staging, "handoffs").list()?.toSet().orEmpty()
        var stagedOnFailure = false
        coEvery { LocalArchiver.import(any(), any(), any(), any()) } coAnswers {
          val runImport = arg<suspend (() -> ImportResult) -> ImportResult>(3)
          runImport { ImportResult.Failure }
          RestoreResult.failure(LocalArchiver.RestoreFailure.ImportFailed)
        }
        val failedResult = runBlocking {
          repo.importSnapshot(
            context = context,
            session = session,
            selfData = dummySelfData(),
            messageBackupKey = fixture.key,
            onMediaStaged = { stagedOnFailure = true },
            runImport = { it() }
          )
        }
        assertEquals(RestoreResult.failure(LocalArchiver.RestoreFailure.ImportFailed), failedResult)
        assertFalse(stagedOnFailure)
        assertEquals(handoffsBeforeFailure, File(staging, "handoffs").list()?.toSet().orEmpty())
        assertTrue(firstPhoto.isFile)

        // Exception in LocalArchiver.import cleans up its own handoff directory
        coEvery { LocalArchiver.import(any(), any(), any(), any()) } throws IllegalStateException("boom")
        assertThrows(IllegalStateException::class.java) {
          runBlocking {
            repo.importSnapshot(
              context = context,
              session = session,
              selfData = dummySelfData(),
              messageBackupKey = fixture.key,
              onMediaStaged = { stagedOnFailure = true },
              runImport = { it() }
            )
          }
        }
        assertFalse(stagedOnFailure)
        assertEquals(handoffsBeforeFailure, File(staging, "handoffs").list()?.toSet().orEmpty())

        // Coroutine cancellation cancels in-flight BarkupClient download cleanly
        pauseOnMain.set(true)
        try {
          runBlocking {
            val job = launch(Dispatchers.Default) {
              repo.importSnapshot(
                context = context,
                session = BarkupRestoreSession(server.api, "tok-cancel"),
                selfData = dummySelfData(),
                messageBackupKey = fixture.key,
                runImport = { it() }
              )
            }
            assertTrue(blockDownload.await(5, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
          }
        } finally {
          releaseDownload.countDown()
        }
      } finally {
        unmockkObject(LocalArchiver)
      }
    }
  }

  @Test
  fun `available space check rejects downloads when free space is below required plus headroom`() {
    val fixture = createSnapshotFixture()
    val ts = "2026-11-27-12-34-56"
    MockBarkupServer(tls) { exchange ->
      when (exchange.requestURI.rawPath) {
        "/v1/snapshots/$ts/metadata" -> serveRangePayload(exchange, fixture.metadataBytes)
        "/v1/snapshots/$ts/main" -> serveRangePayload(exchange, fixture.mainBytes)
        else -> MockResponse(404, ByteArray(0)).writeTo(exchange)
      }
    }.use { server ->
      val staging = File(temp.newFolder(), "restore-space")
      val repo = BarkupRestoreRepository(
        stagingRoot = staging,
        httpFactory = tls::httpClient,
        isEnabled = { true },
        minFreeSpaceBytes = 10_000L,
        usableSpaceProvider = { 5_000L }
      )
      val session = BarkupRestoreSession(server.api, "tok-space")
      assertIoError("Insufficient storage space") {
        repo.fetchSnapshot(session, timestamp = ts, downloadMedia = false)
      }
    }
  }

  @Test
  fun `canceling restore stops the snapshot listing before the server replies`() {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    MockBarkupServer(tls) { exchange ->
      started.countDown()
      release.await(15, TimeUnit.SECONDS)
      runCatching { MockResponse(200, "[]".toByteArray()).writeTo(exchange) }
    }.use { server ->
      val repo = BarkupRestoreRepository(stagingRoot = temp.newFolder(), httpFactory = tls::httpClient, isEnabled = { true })
      val session = BarkupRestoreSession(server.api, "tok-probe")
      try {
        runBlocking {
          val probe = async(Dispatchers.Default) { repo.listSnapshots(session) }
          assertTrue(started.await(5, TimeUnit.SECONDS))
          withTimeout(5_000) { probe.cancelAndJoin() }
          assertTrue(probe.isCancelled)
        }
      } finally {
        release.countDown()
      }
    }
  }

  @Test
  fun `redeemOfferCancellable supports success and coroutine cancellation`() {
    val blockRedeem = CountDownLatch(1)
    val releaseRedeem = CountDownLatch(1)
    val shouldPause = AtomicBoolean(false)

    MockBarkupServer(tls) { exchange ->
      if (shouldPause.get()) {
        blockRedeem.countDown()
        releaseRedeem.await(5, TimeUnit.SECONDS)
        runCatching {
          MockResponse(
            200,
            """{"version":1,"device_id":"RestoreDev02","token":"cancellable-tok","label":"Android"}""".toByteArray()
          ).writeTo(exchange)
        }
      } else {
        MockResponse(
          200,
          """{"version":1,"device_id":"RestoreDev02","token":"cancellable-tok","label":"Android"}""".toByteArray()
        ).writeTo(exchange)
      }
    }.use { server ->
      val repo = BarkupRestoreRepository(
        stagingRoot = File(temp.newFolder(), "restore-redeem"),
        httpFactory = tls::httpClient,
        isEnabled = { true }
      )
      val offerText = """{"collie_barkup_pairing":1,"url":"${server.api}","token":"offer-tok","expires_at":"2099-01-01T00:00:00Z"}"""

      val session = runBlocking { repo.redeemOfferCancellable(offerText) }
      assertEquals("RestoreDev02", session.deviceId)
      assertEquals("cancellable-tok", session.token)

      shouldPause.set(true)
      try {
        runBlocking {
          val deferred = async(Dispatchers.Default) {
            repo.redeemOfferCancellable(offerText)
          }
          assertTrue(blockRedeem.await(5, TimeUnit.SECONDS))
          deferred.cancelAndJoin()
          assertTrue(deferred.isCancelled)
        }
      } finally {
        releaseRedeem.countDown()
      }
    }
  }

  @Test
  fun `staging lock serializes concurrent fetchSnapshot and clearStaging calls`() {
    val fixture = createSnapshotFixture()
    val ts = "2026-11-27-12-34-56"
    val enteredFetch = CountDownLatch(1)
    val releaseFetch = CountDownLatch(1)
    val clearFinished = CountDownLatch(1)

    MockBarkupServer(tls) { exchange ->
      when (exchange.requestURI.rawPath) {
        "/v1/snapshots/$ts/metadata" -> {
          enteredFetch.countDown()
          assertTrue(releaseFetch.await(5, TimeUnit.SECONDS))
          serveRangePayload(exchange, fixture.metadataBytes)
        }
        "/v1/snapshots/$ts/main" -> serveRangePayload(exchange, fixture.mainBytes)
        "/v1/snapshots/$ts/files" -> serveRangePayload(exchange, fixture.filesManifestBytes)
        else -> MockResponse(404, ByteArray(0)).writeTo(exchange)
      }
    }.use { server ->
      val staging = File(temp.newFolder(), "restore-lock")
      val repo1 = BarkupRestoreRepository(stagingRoot = staging, httpFactory = tls::httpClient, isEnabled = { true })
      val repo2 = BarkupRestoreRepository(stagingRoot = staging, httpFactory = tls::httpClient, isEnabled = { true })
      val session = BarkupRestoreSession(server.api, "tok-lock")
      val executor = Executors.newFixedThreadPool(2)
      try {
        val fetchFuture = executor.submit<BarkupStagedSnapshot> {
          repo1.fetchSnapshot(session, timestamp = ts, downloadMedia = false)
        }
        assertTrue(enteredFetch.await(5, TimeUnit.SECONDS))

        val clearFuture = executor.submit {
          repo2.clearStaging()
          clearFinished.countDown()
        }
        // clearStaging must wait for fetchSnapshot holding the canonical stagingRoot lock
        assertFalse(clearFinished.await(150, TimeUnit.MILLISECONDS))

        releaseFetch.countDown()
        val staged = fetchFuture.get(5, TimeUnit.SECONDS)
        assertEquals(ts, staged.timestamp)
        clearFuture.get(5, TimeUnit.SECONDS)
        assertFalse(staging.exists())
      } finally {
        releaseFetch.countDown()
        executor.shutdownNow()
      }
    }
  }

  @Test
  fun `end-to-end remote restore redeems restore offer, lists and discovers newest snapshot, resumes via Range 206, and decrypts V2 archive and media`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val fixture = createSnapshotFixture()

    val olderTs = "2026-11-26-09-08-07"
    val newestTs = "2026-11-27-12-34-56"
    var offerRedeemed = false
    var droppedMainOnce = false
    var droppedPhotoOnce = false
    val observedRanges = CopyOnWriteArrayList<Pair<String, String?>>()

    MockBarkupServer(tls) { exchange ->
      val path = exchange.requestURI.rawPath
      if (exchange.requestMethod == "POST" && path == "/v1/pair/redeem") {
        val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
        assertTrue(body.contains("restore-device-token"))
        if (offerRedeemed) {
          MockResponse(403, ByteArray(0)).writeTo(exchange)
        } else {
          offerRedeemed = true
          MockResponse(
            200,
            """{"version":1,"device_id":"RestoreDev01","token":"restored-bearer","label":"Android restore"}""".toByteArray()
          ).writeTo(exchange)
        }
        return@MockBarkupServer
      }

      assertEquals("Bearer restored-bearer", exchange.requestHeaders.getFirst("Authorization"))
      val rangeHeader = exchange.requestHeaders.getFirst("Range")
      observedRanges.add(path to rangeHeader)

      when (path) {
        "/v1/snapshots" -> {
          // Intentionally list older first to confirm newest timestamp discovery does not assume server order.
          MockResponse(200, """["signal-backup-$olderTs","signal-backup-$newestTs"]""".toByteArray()).writeTo(exchange)
        }
        "/v1/snapshots/$newestTs/metadata" -> serveRangePayload(exchange, fixture.metadataBytes)
        "/v1/snapshots/$newestTs/main" -> {
          if (!droppedMainOnce && rangeHeader != null && rangeHeader.startsWith("bytes=0-")) {
            droppedMainOnce = true
            val partial = fixture.mainBytes.size / 2
            exchange.responseHeaders.add("Content-Range", "bytes 0-${fixture.mainBytes.size - 1}/${fixture.mainBytes.size}")
            sendTruncated(exchange, 206, fixture.mainBytes.size.toLong(), fixture.mainBytes.copyOfRange(0, partial))
          } else {
            serveRangePayload(exchange, fixture.mainBytes)
          }
        }
        "/v1/snapshots/$newestTs/files" -> serveRangePayload(exchange, fixture.filesManifestBytes)
        "/v1/files/${fixture.photoName.take(2)}/${fixture.photoName}" -> {
          if (!droppedPhotoOnce && rangeHeader != null && rangeHeader.startsWith("bytes=0-")) {
            droppedPhotoOnce = true
            val partial = 32_768
            exchange.responseHeaders.add("Content-Range", "bytes 0-${fixture.photoCipher.size - 1}/${fixture.photoCipher.size}")
            sendTruncated(exchange, 206, fixture.photoCipher.size.toLong(), fixture.photoCipher.copyOfRange(0, partial))
          } else {
            serveRangePayload(exchange, fixture.photoCipher)
          }
        }
        "/v1/files/${fixture.stickerName.take(2)}/${fixture.stickerName}" -> serveRangePayload(exchange, fixture.stickerCipher)
        else -> MockResponse(404, ByteArray(0)).writeTo(exchange)
      }
    }.use { server ->
      val staging = File(temp.newFolder(), "restore")
      val repo = BarkupRestoreRepository(
        stagingRoot = staging,
        httpFactory = tls::httpClient,
        isEnabled = { true },
        activeEnrollmentProvider = {
          CollieBarkupValues.Enrollment("enroll-1", "aci:1", server.api, "restored-bearer")
        }
      )

      // 1. Redeem one-use restore-device pairing offer (replay fails with 403).
      val offerText = """{"collie_barkup_pairing":1,"url":"${server.api}","token":"restore-device-token","expires_at":"2099-01-01T00:00:00Z"}"""
      val session = repo.redeemOffer(offerText)
      assertEquals("RestoreDev01", session.deviceId)
      assertEquals("restored-bearer", session.token)
      assertEquals(403, assertThrows(BarkupHttpException::class.java) { repo.redeemOffer(offerText) }.status)

      // Active pairing session also resolves when enabled.
      val active = requireNotNull(repo.activeSession())
      assertEquals("restored-bearer", active.token)

      // 2. List snapshots newest-first and discover newest finalized snapshot.
      assertEquals(listOf(newestTs, olderTs), runBlocking { repo.listSnapshots(session) })
      assertEquals(newestTs, repo.discoverLatestSnapshot(session))

      // 3. First fetch drops mid-main; second stages header without media; fetchSnapshotMedia drops mid-photo then resumes via Range 206.
      assertThrows(ProtocolException::class.java) {
        repo.fetchSnapshot(session, downloadMedia = false, context = context, messageBackupKey = fixture.key)
      }
      val stagedWithoutMedia = repo.fetchSnapshot(session, downloadMedia = false, context = context, messageBackupKey = fixture.key)
      assertTrue(stagedWithoutMedia.mediaFiles.isEmpty())

      assertThrows(ProtocolException::class.java) {
        repo.fetchSnapshotMedia(session, stagedWithoutMedia)
      }
      val staged = repo.fetchSnapshotMedia(session, stagedWithoutMedia)

      assertTrue(droppedMainOnce)
      assertTrue(droppedPhotoOnce)
      assertTrue(observedRanges.any { (p, r) -> p == "/v1/snapshots/$newestTs/main" && r != null && r.startsWith("bytes=${fixture.mainBytes.size / 2}-") })
      assertTrue(observedRanges.any { (p, r) -> p == "/v1/files/${fixture.photoName.take(2)}/${fixture.photoName}" && r != null && r.startsWith("bytes=32768-") })
      assertEquals(newestTs, staged.timestamp)
      assertEquals(listOf(fixture.photoName, fixture.stickerName), staged.referencedMedia)

      // 4. Staged directory opens cleanly in Collie's V2 ArchiveFileSystem & LocalArchiver pipeline.
      val archiveFs = staged.openArchiveFileSystem(context)
      val listed = archiveFs.listSnapshots()
      assertEquals(1, listed.size)
      assertEquals("signal-backup-$newestTs", listed.single().name)

      assertTrue(repo.canDecryptSnapshot(context, staged, fixture.key))
      assertFalse(repo.canDecryptSnapshot(context, staged, MessageBackupKey(Util.getSecretBytes(32))))

      // Decrypt main archive via EncryptedBackupReader and verify BackupInfo + AccountData frame.
      val decryptedFrames = EncryptedBackupReader.createForLocalOrLinking(
        key = fixture.key,
        backupId = fixture.backupId,
        length = staged.mainFile.length(),
        dataStream = staged.mainFile::inputStream
      ).use { reader ->
        val header = reader.getHeader()
        assertNotNull(header)
        assertEquals(1_764_246_896_000L, header!!.backupTimeMs)
        reader.asSequence().toList()
      }
      assertEquals("restore-user", decryptedFrames.single().account?.username)

      // Decrypt both restored media files through AttachmentCipherInputStream with plaintext hash verification.
      decryptAndVerify(staged.mediaFiles.getValue(fixture.photoName), fixture.plainPhoto, fixture.photoHash, fixture.photoKey)
      decryptAndVerify(staged.mediaFiles.getValue(fixture.stickerName), fixture.plainSticker, fixture.stickerHash, fixture.stickerKey)

      // 5. Direct streaming media helper streams exact ciphertext for all manifest entries.
      val streamed = LinkedHashMap<String, ByteArrayOutputStream>()
      val streamedNames = repo.streamSnapshotMedia(session, staged.filesManifest) { name ->
        ByteArrayOutputStream().also { streamed[name] = it }
      }
      assertEquals(listOf(fixture.photoName, fixture.stickerName), streamedNames)
      assertArrayEquals(fixture.photoCipher, streamed.getValue(fixture.photoName).toByteArray())
      assertArrayEquals(fixture.stickerCipher, streamed.getValue(fixture.stickerName).toByteArray())

      // 6. Staging cleanup removes all staged files.
      repo.clearStaging()
      assertFalse(staging.exists())
    }
  }

  @Test
  fun `downloadToFile on 206 refuses to zero-fill when partial file shrinks before write`() {
    val mediaName = "bb".plus("cc".repeat(31))
    val payload = ByteArray(1000) { ((it * 11) % 251).toByte() }
    val dest = File(temp.newFolder(), mediaName)
    dest.writeBytes(payload.copyOfRange(0, 500))

    MockBarkupServer(tls) { exchange ->
      // Simulate external truncation of partial file while HTTP request is in flight.
      dest.writeBytes(payload.copyOfRange(0, 100))
      serveRangePayload(exchange, payload)
    }.use { server ->
      val client = BarkupClient(server.api, "tok-shrink", tls.httpClient())
      assertIoError("partial download length mismatch") {
        client.downloadMediaToFile(mediaName, dest, resume = true)
      }
      assertEquals(100L, dest.length())
    }
  }

  @Test
  fun `BarkupRestoreSession normalizes api via barkupApi and rejects invalid URLs or tokens`() {
    val normalized = BarkupRestoreSession(barkupApi("https://backup.example/sub/"), "valid-tok")
    assertEquals("https://backup.example/sub/v1", normalized.api.toString())

    val rawWithoutV1 = okhttp3.HttpUrl.Builder().scheme("https").host("backup.example").build()
    assertEquals("https://backup.example/v1", BarkupRestoreSession(rawWithoutV1, "valid-tok").api.toString())

    val httpUrl = okhttp3.HttpUrl.Builder().scheme("http").host("backup.example").build()
    assertIoError("HTTPS URL") { BarkupRestoreSession(httpUrl, "valid-tok") }
    assertThrows(IllegalArgumentException::class.java) { BarkupRestoreSession(rawWithoutV1, "bad token with spaces") }
  }

  @Test
  fun `discoverLatestSnapshot returns null and fetchSnapshot throws BarkupNoSnapshotsException when server has no snapshots`() {
    MockBarkupServer(tls) { exchange ->
      MockResponse(200, "[]".toByteArray()).writeTo(exchange)
    }.use { server ->
      val repo = BarkupRestoreRepository(
        stagingRoot = File(temp.newFolder(), "restore"),
        httpFactory = tls::httpClient,
        isEnabled = { true }
      )
      val session = BarkupRestoreSession(server.api, "tok-empty")
      assertNull(repo.discoverLatestSnapshot(session))
      assertThrows(BarkupNoSnapshotsException::class.java) { repo.fetchSnapshot(session) }
    }
  }

  private fun assertIoError(expectedMessageFragment: String, block: () -> Unit) {
    val error = assertThrows(IOException::class.java) { block() }
    assertFalse("Expected non-HTTP IOException but got HTTP ${(error as? BarkupHttpException)?.status}", error is BarkupHttpException)
    assertTrue(
      "Expected IOException containing '$expectedMessageFragment', got '${error.message}'",
      error.message?.contains(expectedMessageFragment, ignoreCase = true) == true
    )
  }

  private fun dummySelfData(): BackupRepository.SelfData {
    return BackupRepository.SelfData(
      aci = ServiceId.ACI.from(UUID.randomUUID()),
      pni = null,
      e164 = null,
      profileKey = ProfileKey(Util.getSecretBytes(32))
    )
  }

  private data class SnapshotFixture(
    val key: MessageBackupKey,
    val backupId: BackupId,
    val plainPhoto: ByteArray,
    val photoHash: ByteArray,
    val photoKey: ByteArray,
    val photoName: String,
    val photoCipher: ByteArray,
    val plainSticker: ByteArray,
    val stickerHash: ByteArray,
    val stickerKey: ByteArray,
    val stickerName: String,
    val stickerCipher: ByteArray,
    val metadataBytes: ByteArray,
    val mainBytes: ByteArray,
    val filesManifestBytes: ByteArray
  )

  private fun createSnapshotFixture(metadataVersion: Int = 1): SnapshotFixture {
    val key = MessageBackupKey(Util.getSecretBytes(32))
    val backupId = BackupId(Util.getSecretBytes(16))

    val plainPhoto = ByteArray(90_000) { ((it * 13 + 3) % 251).toByte() }
    val photoHash = CryptoUtil.sha256(plainPhoto)
    val photoKey = Util.getSecretBytes(64)
    val photoName = MediaName.forLocalBackupFilename(photoHash, photoKey).name
    val photoCipher = encryptAttachment(plainPhoto, photoKey)

    val plainSticker = ByteArray(12_345) { ((it * 7 + 11) % 251).toByte() }
    val stickerHash = CryptoUtil.sha256(plainSticker)
    val stickerKey = Util.getSecretBytes(64)
    val stickerName = MediaName.forLocalBackupFilename(stickerHash, stickerKey).name
    val stickerCipher = encryptAttachment(plainSticker, stickerKey)

    val metadataBytes = encodeMetadata(key, backupId, metadataVersion)
    val mainBytes = ByteArrayOutputStream().also { out ->
      EncryptedBackupWriter.createForLocalOrLinking(
        key = key,
        backupId = backupId,
        outputStream = out,
        append = { out.write(it) }
      ).use { writer ->
        writer.write(BackupInfo(version = 1, backupTimeMs = 1_764_246_896_000L))
        writer.write(Frame(account = AccountData(username = "restore-user")))
      }
    }.toByteArray()

    val filesManifestBytes = ByteArrayOutputStream().also { out ->
      ArchivedFilesWriter(out).use { writer ->
        writer.write(FilesFrame(mediaName = photoName))
        writer.write(FilesFrame(mediaName = stickerName))
      }
    }.toByteArray()

    return SnapshotFixture(
      key = key,
      backupId = backupId,
      plainPhoto = plainPhoto,
      photoHash = photoHash,
      photoKey = photoKey,
      photoName = photoName,
      photoCipher = photoCipher,
      plainSticker = plainSticker,
      stickerHash = stickerHash,
      stickerKey = stickerKey,
      stickerName = stickerName,
      stickerCipher = stickerCipher,
      metadataBytes = metadataBytes,
      mainBytes = mainBytes,
      filesManifestBytes = filesManifestBytes
    )
  }

  private fun encryptAttachment(plaintext: ByteArray, key: ByteArray): ByteArray {
    return ByteArrayOutputStream().also { out ->
      PaddingInputStream(plaintext.inputStream(), plaintext.size.toLong()).use { padded ->
        AttachmentCipherOutputStream(key, null, out).use { padded.copyTo(it) }
      }
    }.toByteArray()
  }

  private fun decryptAndVerify(file: File, expectedPlaintext: ByteArray, hash: ByteArray, key: ByteArray) {
    AttachmentCipherInputStream.createForAttachment(
      file = file,
      plaintextLength = expectedPlaintext.size.toLong(),
      combinedKeyMaterial = key,
      integrityCheck = IntegrityCheck.forPlaintextHash(hash),
      incrementalDigest = null,
      incrementalMacChunkSize = 0
    ).use { input ->
      assertArrayEquals(expectedPlaintext, input.readBytes())
    }
  }

  private fun encodeMetadata(key: MessageBackupKey, backupId: BackupId, version: Int = 1): ByteArray {
    val iv = Util.getSecretBytes(12)
    val encryptedId = Cipher.getInstance("AES/CTR/NoPadding").run {
      init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.deriveLocalBackupMetadataKey(), "AES"), IvParameterSpec(iv + ByteArray(4)))
      doFinal(backupId.value)
    }
    return Metadata(
      version = version,
      backupId = Metadata.EncryptedBackupId(iv = iv.toByteString(), encryptedId = encryptedId.toByteString())
    ).encode()
  }

  private class SimulatedServerDropException : RuntimeException()

  private fun sendTruncated(exchange: HttpExchange, status: Int, advertisedLength: Long, partialBytes: ByteArray) {
    exchange.sendResponseHeaders(status, advertisedLength)
    exchange.responseBody.write(partialBytes)
    exchange.responseBody.flush()
    runCatching { exchange.responseBody.close() }
    throw SimulatedServerDropException()
  }

  private fun serveRangePayload(exchange: HttpExchange, payload: ByteArray) {
    val rangeHeader = exchange.requestHeaders.getFirst("Range")
    exchange.responseHeaders.add("Accept-Ranges", "bytes")
    if (rangeHeader == null) {
      MockResponse(200, payload).writeTo(exchange)
      return
    }
    val match = Regex("^bytes=([0-9]+)-([0-9]*)$").matchEntire(rangeHeader)
    val start = match?.groupValues?.get(1)?.toLongOrNull()
    val endRaw = match?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.toLongOrNull()
    if (start == null || payload.isEmpty() || start >= payload.size) {
      MockResponse(416, ByteArray(0), mapOf("Content-Range" to "bytes */${payload.size}")).writeTo(exchange)
      return
    }
    val end = if (endRaw != null) minOf(endRaw, payload.size - 1L) else payload.size - 1L
    if (end < start) {
      MockResponse(416, ByteArray(0), mapOf("Content-Range" to "bytes */${payload.size}")).writeTo(exchange)
      return
    }
    val slice = payload.copyOfRange(start.toInt(), end.toInt() + 1)
    MockResponse(
      206,
      slice,
      mapOf("Content-Range" to "bytes $start-$end/${payload.size}")
    ).writeTo(exchange)
  }

  private data class MockResponse(
    val status: Int,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap()
  ) {
    fun writeTo(exchange: HttpExchange) {
      headers.forEach { (k, v) -> exchange.responseHeaders.add(k, v) }
      if (body.isEmpty()) {
        exchange.sendResponseHeaders(status, -1)
      } else {
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.write(body)
        exchange.responseBody.close()
      }
    }
  }

  private class MockBarkupServer(
    tls: LoopbackTls,
    handler: (HttpExchange) -> Unit
  ) : Closeable {
    private val failure = AtomicReference<Throwable?>()
    private val requests = AtomicInteger(0)
    private val closed = AtomicBoolean(false)
    private val openSockets = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val workerIds = AtomicInteger(0)
    private val workers = Executors.newCachedThreadPool(
      ThreadFactory { runnable ->
        Thread(runnable, "MockBarkupServer-worker-${workerIds.incrementAndGet()}").apply {
          isDaemon = true
        }
      }
    )
    private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val acceptThread = thread(isDaemon = true, name = "MockBarkupServer-accept") {
      while (!closed.get()) {
        val rawSocket = try {
          serverSocket.accept()
        } catch (_: IOException) {
          break
        }
        if (closed.get()) {
          runCatching { rawSocket.close() }
          break
        }
        val socket = try {
          (tls.serverContext.socketFactory.createSocket(rawSocket, "127.0.0.1", rawSocket.port, true) as SSLSocket).apply {
            useClientMode = false
          }
        } catch (t: Throwable) {
          runCatching { rawSocket.close() }
          if (!closed.get()) failure.compareAndSet(null, t)
          continue
        }
        openSockets.add(socket)
        try {
          workers.execute {
            try {
              handleConnection(socket, handler)
            } finally {
              openSockets.remove(socket)
              runCatching { socket.close() }
            }
          }
        } catch (t: Throwable) {
          openSockets.remove(socket)
          runCatching { socket.close() }
          if (!closed.get()) failure.compareAndSet(null, t)
        }
      }
    }

    val api = barkupApi("https://127.0.0.1:${serverSocket.localPort}")
    val requestCount: Int
      get() = requests.get()

    private fun handleConnection(socket: SSLSocket, handler: (HttpExchange) -> Unit) {
      val input = BufferedInputStream(socket.inputStream)
      val output = BufferedOutputStream(socket.outputStream)
      while (!closed.get() && !socket.isClosed) {
        val requestLine = readHttpLine(input) ?: return
        if (requestLine.isEmpty()) continue
        val parts = requestLine.split(' ')
        if (parts.size != 3) return
        val method = parts[0]
        val uri = URI(parts[1])
        val protocol = parts[2]
        val reqHeaders = Headers()
        while (true) {
          val headerLine = readHttpLine(input) ?: return
          if (headerLine.isEmpty()) break
          val colon = headerLine.indexOf(':')
          if (colon > 0) {
            reqHeaders.add(headerLine.substring(0, colon).trim(), headerLine.substring(colon + 1).trim())
          }
        }
        val contentLength = reqHeaders.getFirst("Content-Length")?.toLongOrNull() ?: 0L
        val reqBody = BoundedInputStream(input, contentLength)
        val exchange = LoopbackHttpExchange(socket, method, uri, protocol, reqHeaders, reqBody, output)
        requests.incrementAndGet()
        try {
          handler(exchange)
        } catch (_: SimulatedServerDropException) {
          return
        } catch (t: Throwable) {
          if (!closed.get()) {
            failure.compareAndSet(null, t)
          }
          runCatching {
            if (!exchange.headersSent) {
              exchange.sendResponseHeaders(500, -1)
            }
            exchange.close()
          }
          return
        }
        val cleanupFailure = runCatching {
          if (!exchange.headersSent) {
            exchange.sendResponseHeaders(500, -1)
          }
          exchange.finishResponse()
          reqBody.drain()
        }.exceptionOrNull()
        if (cleanupFailure != null) {
          if (cleanupFailure !is IOException && !closed.get()) {
            failure.compareAndSet(null, cleanupFailure)
          }
          return
        }
        val reqConn = reqHeaders.getFirst("Connection")
        val respConn = exchange.responseHeaders.getFirst("Connection")
        if (reqConn.equals("close", ignoreCase = true) || respConn.equals("close", ignoreCase = true) || exchange.closedByHandler) {
          return
        }
      }
    }

    override fun close() {
      closed.set(true)
      runCatching { serverSocket.close() }
      try {
        acceptThread.join(2000)
      } finally {
        for (socket in openSockets) {
          runCatching { socket.close() }
        }
        workers.shutdownNow()
        workers.awaitTermination(2, TimeUnit.SECONDS)
      }
      failure.get()?.let { throw AssertionError("MockBarkupServer handler failed", it) }
    }

    private class LoopbackHttpExchange(
      private val socket: SSLSocket,
      private val method: String,
      private val uri: URI,
      private val protocol: String,
      private val reqHeaders: Headers,
      private val reqBody: InputStream,
      private val rawOutput: BufferedOutputStream
    ) : HttpExchange() {
      private val respHeaders = Headers()
      private val attributes = HashMap<String, Any>()
      private var bodyStream: OutputStream? = null
      private var code = -1
      var headersSent = false
        private set
      var closedByHandler = false
        private set

      override fun getRequestHeaders(): Headers = reqHeaders
      override fun getResponseHeaders(): Headers = respHeaders
      override fun getRequestURI(): URI = uri
      override fun getRequestMethod(): String = method
      override fun getHttpContext(): HttpContext? = null
      override fun getRequestBody(): InputStream = reqBody
      override fun getResponseBody(): OutputStream = bodyStream ?: NoOpOutputStream
      override fun getRemoteAddress(): InetSocketAddress = socket.remoteSocketAddress as InetSocketAddress
      override fun getLocalAddress(): InetSocketAddress = socket.localSocketAddress as InetSocketAddress
      override fun getResponseCode(): Int = code
      override fun getProtocol(): String = protocol
      override fun getAttribute(name: String): Any? = attributes[name]
      override fun setAttribute(name: String, value: Any?) {
        if (value == null) attributes.remove(name) else attributes[name] = value
      }
      override fun setStreams(i: InputStream?, o: OutputStream?) = Unit
      override fun getPrincipal(): HttpPrincipal? = null

      override fun sendResponseHeaders(rCode: Int, responseLength: Long) {
        if (headersSent) throw IOException("headers already sent")
        headersSent = true
        code = rCode
        val noBody = rCode in 100..199 || rCode == 204 || rCode == 304 || method == "HEAD" || responseLength == -1L
        val chunked = !noBody && responseLength == 0L
        if (responseLength == -1L && rCode !in 100..199 && rCode != 204 && rCode != 304 && method != "HEAD" && !respHeaders.containsKey("Content-Length")) {
          respHeaders.set("Content-Length", "0")
        } else if (chunked) {
          respHeaders.remove("Content-Length")
          respHeaders.set("Transfer-Encoding", "chunked")
        } else if (responseLength > 0L) {
          respHeaders.set("Content-Length", responseLength.toString())
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(rCode).append(' ').append(reasonPhrase(rCode)).append("\r\n")
        for ((key, values) in respHeaders.entries) {
          for (value in values) {
            sb.append(key).append(": ").append(value).append("\r\n")
          }
        }
        sb.append("\r\n")
        rawOutput.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        rawOutput.flush()
        bodyStream = when {
          noBody -> NoOpOutputStream
          chunked -> ChunkedOutputStream(rawOutput)
          else -> FixedOutputStream(rawOutput)
        }
      }

      fun finishResponse() {
        bodyStream?.close()
      }

      override fun close() {
        closedByHandler = true
        runCatching { finishResponse() }
      }
    }

    private class BoundedInputStream(
      private val delegate: InputStream,
      private var remaining: Long
    ) : InputStream() {
      override fun read(): Int {
        if (remaining <= 0L) return -1
        val b = delegate.read()
        if (b != -1) remaining--
        return b
      }

      override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0L) return -1
        val toRead = minOf(len.toLong(), remaining).toInt()
        val n = delegate.read(b, off, toRead)
        if (n > 0) remaining -= n
        return n
      }

      fun drain() {
        val buf = ByteArray(1024)
        while (remaining > 0L) {
          if (read(buf, 0, buf.size) == -1) break
        }
      }
    }

    private class FixedOutputStream(private val out: OutputStream) : OutputStream() {
      private var closed = false
      override fun write(b: Int) = out.write(b)
      override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
      override fun flush() = out.flush()
      override fun close() {
        if (!closed) {
          closed = true
          out.flush()
        }
      }
    }

    private class ChunkedOutputStream(private val out: OutputStream) : OutputStream() {
      private var closed = false
      override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
      override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        out.write("${len.toString(16)}\r\n".toByteArray(Charsets.ISO_8859_1))
        out.write(b, off, len)
        out.write("\r\n".toByteArray(Charsets.ISO_8859_1))
      }

      override fun flush() = out.flush()
      override fun close() {
        if (!closed) {
          closed = true
          out.write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
          out.flush()
        }
      }
    }

    private object NoOpOutputStream : OutputStream() {
      override fun write(b: Int) = Unit
      override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    companion object {
      private fun readHttpLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
          val b = try {
            input.read()
          } catch (_: IOException) {
            return null
          }
          if (b == -1) {
            return null
          }
          if (b == '\n'.code) {
            val raw = out.toByteArray()
            val len = if (raw.isNotEmpty() && raw[raw.size - 1] == '\r'.code.toByte()) raw.size - 1 else raw.size
            return String(raw, 0, len, Charsets.ISO_8859_1)
          }
          out.write(b)
        }
      }

      private fun reasonPhrase(code: Int): String = when (code) {
        200 -> "OK"
        201 -> "Created"
        204 -> "No Content"
        206 -> "Partial Content"
        302 -> "Found"
        307 -> "Temporary Redirect"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        409 -> "Conflict"
        416 -> "Range Not Satisfiable"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Status"
      }
    }
  }

  private class LoopbackTls(
    val certificate: String,
    val serverContext: SSLContext,
    private val clientContext: SSLContext,
    private val trustManager: X509TrustManager
  ) {
    fun httpClient(): OkHttpClient {
      return BarkupClient.newHttpClient().newBuilder()
        .sslSocketFactory(clientContext.socketFactory, trustManager)
        .build()
    }

    companion object {
      private val TLS_PROVIDER = Conscrypt.newProvider()

      fun create(): LoopbackTls {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val now = Instant.now()
        val subject = X500Name("CN=127.0.0.1")
        val builder = JcaX509v3CertificateBuilder(
          subject,
          BigInteger.ONE,
          Date.from(now.minusSeconds(60)),
          Date.from(now.plusSeconds(3600)),
          subject,
          keyPair.public
        )
        builder.addExtension(
          Extension.subjectAlternativeName,
          false,
          GeneralNames(arrayOf(GeneralName(GeneralName.iPAddress, "127.0.0.1"), GeneralName(GeneralName.dNSName, "barkup.invalid")))
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val cert = JcaX509CertificateConverter().getCertificate(builder.build(signer))

        val password = "test".toCharArray()
        val serverStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
          load(null, null)
          setKeyEntry("server", keyPair.private, password, arrayOf(cert))
        }
        // Use a private Conscrypt instance, as the app does. Robolectric tests that start the app install Conscrypt
        // process-wide, after which the JDK's own TLS fails to initialise, so the default provider would depend on
        // which tests ran first in this fork.
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
          init(serverStore, password)
        }
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
          load(null, null)
          setCertificateEntry("server", cert)
        }
        val tmf = TrustManagerFactory.getInstance("PKIX", TLS_PROVIDER).apply {
          init(trustStore)
        }
        val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().single()
        val serverContext = SSLContext.getInstance("TLS", TLS_PROVIDER).apply { init(kmf.keyManagers, null, null) }
        val clientContext = SSLContext.getInstance("TLS", TLS_PROVIDER).apply { init(null, arrayOf(trustManager), null) }
        return LoopbackTls(cert.encoded.toByteString().base64(), serverContext, clientContext, trustManager)
      }
    }
  }
}
