/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.mockk.every
import okhttp3.OkHttpClient
import okio.ByteString.Companion.toByteString
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.signal.core.models.backup.BackupId
import org.signal.core.models.backup.MediaName
import org.signal.core.models.backup.MessageBackupKey
import org.signal.core.util.CryptoUtil
import org.signal.core.util.Util
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.CollieBarkupValues
import org.thoughtcrime.securesms.net.Networking
import org.thoughtcrime.securesms.net.SocksProxy
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.whispersystems.signalservice.api.crypto.AttachmentCipherInputStream
import org.whispersystems.signalservice.api.crypto.AttachmentCipherInputStream.IntegrityCheck
import org.whispersystems.signalservice.api.crypto.AttachmentCipherOutputStream
import org.whispersystems.signalservice.internal.crypto.PaddingInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.time.Instant
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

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
      assertThrows(IOException::class.java) { client.pruneFiles() }
      assertThrows(IOException::class.java) { client.pruneFiles() }
      assertThrows(IOException::class.java) { client.pruneFiles() }
      assertEquals(0, trapHits.get())

      Networking.isEnabled = false
      assertThrows(IOException::class.java) { client.pruneFiles() }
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

      // File resume via Range: bytes=<existing>- -> 206 Partial Content.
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
      assertTrue("bytes=70000-" in seenRanges)
      assertTrue("bytes=${mediaBytes.size}-" in seenRanges)
    }
  }

  @Test
  fun `range downloads reject mismatched Content-Range, truncated streams, and ignored ranges on streams`() {
    val ts = "2026-11-27-12-34-56"
    val mediaName = "abcdef0123456789".repeat(4)
    val step = AtomicInteger(0)

    MockBarkupServer(tls) { exchange ->
      when (step.getAndIncrement()) {
        // 0: Wrong Content-Range start on 206
        0 -> MockResponse(
          206,
          ByteArray(10),
          mapOf("Content-Range" to "bytes 0-9/100")
        ).writeTo(exchange)
        // 1: Server returns 200 OK when caller requested non-zero range into an OutputStream
        1 -> MockResponse(200, ByteArray(100)).writeTo(exchange)
        // 2: Server returns 200 OK when downloadToFile requested resume -> client rewrites cleanly from byte 0
        2 -> MockResponse(200, "full-rewritten-body".toByteArray()).writeTo(exchange)
        // 3: Truncated response body (Content-Length 50, only 10 bytes sent before close)
        else -> {
          exchange.sendResponseHeaders(200, 50)
          exchange.responseBody.write(ByteArray(10))
          exchange.responseBody.close()
        }
      }
    }.use { server ->
      val client = BarkupClient(server.api, "tok-range", tls.httpClient())

      assertThrows(IOException::class.java) {
        client.downloadMedia(mediaName, ByteArrayOutputStream(), BarkupByteRange(50L))
      }
      assertThrows(IOException::class.java) {
        client.downloadMedia(mediaName, ByteArrayOutputStream(), BarkupByteRange(50L))
      }

      val dest = File(temp.newFolder(), "main")
      dest.writeBytes("stale-partial".toByteArray())
      val rewritten = client.downloadSnapshotMemberToFile(ts, "main", dest, resume = true)
      assertEquals("full-rewritten-body".length.toLong(), rewritten)
      assertEquals("full-rewritten-body", dest.readText())

      assertThrows(IOException::class.java) {
        client.downloadSnapshotMember(ts, "metadata", ByteArrayOutputStream())
      }
    }
  }

  @Test
  fun `path traversal and invalid path segments are rejected before any HTTP call`() {
    val requests = AtomicInteger(0)
    MockBarkupServer(tls) { exchange ->
      requests.incrementAndGet()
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
      }

      assertEquals(0, requests.get())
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
    val requests = AtomicInteger(0)
    MockBarkupServer(tls) { exchange ->
      requests.incrementAndGet()
      MockResponse(200, "[]".toByteArray()).writeTo(exchange)
    }.use { server ->
      val staging = File(temp.newFolder(), "restore")
      val repo = BarkupRestoreRepository(stagingRoot = staging, httpFactory = tls::httpClient)
      val session = BarkupRestoreSession(server.api, "tok-disabled")
      val offerJson = """{"collie_barkup_pairing":1,"url":"${server.api}","token":"restore-offer","expires_at":"2099-01-01T00:00:00Z"}"""

      assertNull(repo.activeSession())
      assertThrows(BarkupRestoreDisabledException::class.java) { repo.redeemOffer(offerJson) }
      assertThrows(BarkupRestoreDisabledException::class.java) { repo.discoverLatestSnapshot(session) }
      assertThrows(BarkupRestoreDisabledException::class.java) { repo.fetchSnapshot(session) }
      assertThrows(BarkupRestoreDisabledException::class.java) {
        repo.streamSnapshotMedia(session, File(staging, "files")) { ByteArrayOutputStream() }
      }
      assertEquals(0, requests.get())
      assertFalse(staging.exists())
    }
  }

  @Test
  fun `parseFilesManifest accepts canonical contract frame and fails closed on traversal, unknown fields, and truncation`() {
    val canonicalHex = "420a4030313233343536373839616263646566303132333435363738396162636465663031323334353637383961626364656630313233343536373839616263646566"
    val canonicalFile = temp.newFile("canonical-files")
    canonicalFile.writeBytes(canonicalHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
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
    assertThrows(IOException::class.java) { BarkupRestoreRepository.parseFilesManifest(traversalManifest) }

    val unknownFieldManifest = temp.newFile("unknown-field-files")
    val validFrame = FilesFrame(mediaName = "0123456789abcdef".repeat(4)).encode()
    val extraField = byteArrayOf(0x10, 0x01) // field 2, varint 1
    val withUnknown = validFrame + extraField
    unknownFieldManifest.writeBytes(byteArrayOf(withUnknown.size.toByte()) + withUnknown)
    assertThrows(IOException::class.java) { BarkupRestoreRepository.parseFilesManifest(unknownFieldManifest) }

    val truncatedManifest = temp.newFile("truncated-files")
    truncatedManifest.writeBytes(canonicalFile.readBytes().copyOfRange(0, 12))
    assertThrows(IOException::class.java) { BarkupRestoreRepository.parseFilesManifest(truncatedManifest) }
  }

  @Test
  fun `end-to-end remote restore redeems restore offer, discovers newest snapshot, resumes via Range 206, and decrypts V2 archive and media`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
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

    val metadataBytes = encodeMetadata(key, backupId)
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
        "/v1/snapshots/$newestTs/metadata" -> serveRangePayload(exchange, metadataBytes)
        "/v1/snapshots/$newestTs/main" -> {
          if (!droppedMainOnce && rangeHeader == null) {
            droppedMainOnce = true
            val partial = mainBytes.size / 2
            exchange.sendResponseHeaders(200, mainBytes.size.toLong())
            exchange.responseBody.write(mainBytes, 0, partial)
            exchange.responseBody.close()
          } else {
            serveRangePayload(exchange, mainBytes)
          }
        }
        "/v1/snapshots/$newestTs/files" -> serveRangePayload(exchange, filesManifestBytes)
        "/v1/files/${photoName.take(2)}/$photoName" -> {
          if (!droppedPhotoOnce && rangeHeader == null) {
            droppedPhotoOnce = true
            val partial = 32_768
            exchange.sendResponseHeaders(200, photoCipher.size.toLong())
            exchange.responseBody.write(photoCipher, 0, partial)
            exchange.responseBody.close()
          } else {
            serveRangePayload(exchange, photoCipher)
          }
        }
        "/v1/files/${stickerName.take(2)}/$stickerName" -> serveRangePayload(exchange, stickerCipher)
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
      val active = assertNotNull(repo.activeSession())
      assertEquals("restored-bearer", repo.activeSession()?.token)

      // 2. Discover newest finalized snapshot.
      assertEquals(newestTs, repo.discoverLatestSnapshot(session))

      // 3. First fetch drops mid-main; second drops mid-photo; third completes via HTTP Range 206 resume.
      assertThrows(IOException::class.java) { repo.fetchSnapshot(session) }
      assertThrows(IOException::class.java) { repo.fetchSnapshot(session) }
      val staged = repo.fetchSnapshot(session)

      assertTrue(droppedMainOnce)
      assertTrue(droppedPhotoOnce)
      assertTrue(observedRanges.any { (p, r) -> p == "/v1/snapshots/$newestTs/main" && r == "bytes=${mainBytes.size / 2}-" })
      assertTrue(observedRanges.any { (p, r) -> p == "/v1/files/${photoName.take(2)}/$photoName" && r == "bytes=32768-" })
      assertEquals(newestTs, staged.timestamp)
      assertEquals(listOf(photoName, stickerName), staged.referencedMedia)

      // 4. Staged directory opens cleanly in Collie's V2 ArchiveFileSystem & LocalArchiver pipeline.
      val archiveFs = staged.openArchiveFileSystem(context)
      val listed = archiveFs.listSnapshots()
      assertEquals(1, listed.size)
      assertEquals("signal-backup-$newestTs", listed.single().name)

      assertTrue(repo.canDecryptSnapshot(context, staged, key))
      assertFalse(repo.canDecryptSnapshot(context, staged, MessageBackupKey(Util.getSecretBytes(32))))

      // Decrypt main archive via EncryptedBackupReader and verify BackupInfo + AccountData frame.
      val decryptedFrames = EncryptedBackupReader.createForLocalOrLinking(
        key = key,
        backupId = backupId,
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
      decryptAndVerify(staged.mediaFiles.getValue(photoName), plainPhoto, photoHash, photoKey)
      decryptAndVerify(staged.mediaFiles.getValue(stickerName), plainSticker, stickerHash, stickerKey)

      // 5. Direct streaming media helper streams exact ciphertext for all manifest entries.
      val streamed = LinkedHashMap<String, ByteArrayOutputStream>()
      val streamedNames = repo.streamSnapshotMedia(session, staged.filesManifest) { name ->
        ByteArrayOutputStream().also { streamed[name] = it }
      }
      assertEquals(listOf(photoName, stickerName), streamedNames)
      assertArrayEquals(photoCipher, streamed.getValue(photoName).toByteArray())
      assertArrayEquals(stickerCipher, streamed.getValue(stickerName).toByteArray())

      // 6. Staging cleanup removes all staged files.
      repo.clearStaging()
      assertFalse(staging.exists())
      assertNotNull(active)
    }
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

  private fun encodeMetadata(key: MessageBackupKey, backupId: BackupId): ByteArray {
    val iv = Util.getSecretBytes(12)
    val encryptedId = Cipher.getInstance("AES/CTR/NoPadding").run {
      init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.deriveLocalBackupMetadataKey(), "AES"), IvParameterSpec(iv + ByteArray(4)))
      doFinal(backupId.value)
    }
    return Metadata(
      version = 1,
      backupId = Metadata.EncryptedBackupId(iv = iv.toByteString(), encryptedId = encryptedId.toByteString())
    ).encode()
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
        exchange.responseHeaders.set("Content-Length", "0")
        exchange.sendResponseHeaders(status, -1)
      } else {
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.write(body)
      }
      exchange.responseBody.close()
    }
  }

  private class MockBarkupServer(
    tls: LoopbackTls,
    handler: (HttpExchange) -> Unit
  ) : Closeable {
    private val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
      httpsConfigurator = HttpsConfigurator(tls.serverContext)
      createContext("/") { exchange ->
        try {
          handler(exchange)
        } catch (t: Throwable) {
          runCatching {
            exchange.sendResponseHeaders(500, -1)
            exchange.close()
          }
          throw t
        }
      }
      start()
    }

    val api = barkupApi("https://127.0.0.1:${server.address.port}")

    override fun close() {
      server.stop(0)
    }
  }

  private class LoopbackTls(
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
          GeneralNames(GeneralName(GeneralName.iPAddress, "127.0.0.1"))
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val cert = JcaX509CertificateConverter().getCertificate(builder.build(signer))

        val password = "test".toCharArray()
        val serverStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
          load(null, null)
          setKeyEntry("server", keyPair.private, password, arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
          init(serverStore, password)
        }
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
          load(null, null)
          setCertificateEntry("server", cert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
          init(trustStore)
        }
        val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().single()
        val serverContext = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        val clientContext = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }
        return LoopbackTls(serverContext, clientContext, trustManager)
      }
    }
  }
}
