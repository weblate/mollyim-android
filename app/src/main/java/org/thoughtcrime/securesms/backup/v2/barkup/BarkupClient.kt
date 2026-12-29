/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.HttpUrl
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.BufferedSource
import okio.HashingSink
import okio.blackholeSink
import okio.buffer
import okio.source
import org.signal.network.util.JsonUtil
import org.thoughtcrime.securesms.net.Networking
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

internal class BarkupOffer private constructor(val api: HttpUrl, val token: String, val privateRoutes: BarkupPrivateRoutes?) {
  companion object {
    internal fun parse(text: String, now: Instant = Instant.now()): BarkupOffer {
      if (text.length > 4096) throw IOException("Barkup offer exceeds size limit")
      val node = barkupJson(text)
      val fields = node.fieldNames().asSequence().toSet()
      val standard = setOf("collie_barkup_pairing", "url", "token", "expires_at")
      val phone = standard + setOf("certificate", "routes")
      if ((fields != standard && fields != phone && fields != phone + "tunnel") ||
        !node.path("collie_barkup_pairing").isInt || node.path("collie_barkup_pairing").asInt() != 1
      ) {
        throw IOException("Invalid Barkup pairing offer")
      }
      val expires = try {
        val expiration = node.text("expires_at")
        if (!BARKUP_EXPIRY.matches(expiration)) throw IOException("Invalid Barkup offer expiry")
        Instant.parse(expiration)
      } catch (_: DateTimeParseException) {
        throw IOException("Invalid Barkup offer expiry")
      }
      if (!expires.isAfter(now)) throw IOException("Barkup pairing offer expired")
      val api = barkupApi(node.text("url"))
      return BarkupOffer(api, node.bearer("token"), BarkupPrivateRoutes.parse(node, api))
    }
  }
}

internal class BarkupCredentials(val deviceId: String, val token: String, val privateRoutes: BarkupPrivateRoutes? = null)

internal val BARKUP_MEDIA_SHARD = Regex("[a-f0-9]{2}")
internal val BARKUP_MEDIA_NAME = Regex("[a-f0-9]{64}")
internal val BARKUP_TIMESTAMP = Regex("[0-9]{4}(-[0-9]{2}){5}")
private val REQUIRED_MEMBERS = setOf("metadata", "main", "files")
private val SNAPSHOT_MEMBERS = REQUIRED_MEMBERS + "collie-settings"
private val CONTENT_RANGE_BYTES = Regex("^bytes ([0-9]+)-([0-9]+)/([0-9]+)$")
private val CONTENT_RANGE_UNSATISFIED = Regex("^bytes \\*/([0-9]+)$")
private val BARKUP_UPLOAD_ID = Regex("[A-Za-z0-9]{16}")
private val BARKUP_DEVICE_ID = Regex("[A-Za-z0-9]{12}")
private val BARKUP_EXPIRY = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")
private val BARKUP_LABEL = Regex("[A-Za-z0-9 _.\\-]{1,64}")
internal val BEARER_TOKEN = Regex("[A-Za-z0-9._~+/-]{1,512}={0,2}")
private val BARKUP_JSON = ObjectMapper()
  .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
  .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

internal fun barkupApi(value: String): HttpUrl {
  val url = value.toHttpUrlOrNull() ?: throw IOException("Invalid Barkup URL")
  if (!url.isHttps || url.query != null || url.fragment != null || url.encodedUsername.isNotEmpty() ||
    url.encodedPassword.isNotEmpty() || value.contains('@') || value.contains('\\') || value.any { it.isWhitespace() || it.isISOControl() }
  ) {
    throw IOException("Barkup requires an HTTPS URL without credentials, a query, or a fragment")
  }

  val path = url.encodedPath.trimEnd('/')
  return url.newBuilder().encodedPath(if (path.endsWith("/v1")) path else "$path/v1").build()
}

internal fun barkupJson(value: String): JsonNode {
  return try {
    BARKUP_JSON.readTree(value) ?: throw IOException("Missing Barkup JSON")
  } catch (_: IOException) {
    throw IOException("Invalid Barkup JSON")
  }
}

private fun JsonNode.text(name: String): String = path(name).textValue() ?: throw IOException("Missing Barkup field")

private fun JsonNode.bearer(name: String): String {
  return text(name).takeIf(BEARER_TOKEN::matches) ?: throw IOException("Invalid Barkup token")
}

/** Barkup v1 uses one service origin. Each request rechecks the caller's enrollment. */
internal class BarkupClient(
  private val api: HttpUrl,
  private val token: String? = null,
  http: OkHttpClient = newHttpClient(),
  private val checkActive: () -> Unit = {},
  private val downloadChunkBytes: Long = DEFAULT_DOWNLOAD_CHUNK_BYTES,
  private val privateRoutes: BarkupPrivateRoutes? = null,
  private val abortTimeoutMillis: Long = DEFAULT_ABORT_TIMEOUT_MS,
  private val awaitAbortResult: (CountDownLatch, Long) -> Boolean = { done, timeoutNanos ->
    done.await(timeoutNanos, TimeUnit.NANOSECONDS)
  }
) {
  @Volatile var activeRoute: HttpUrl? = null
    private set
  private val baseHttp = http
  private val http = privateRoutes?.secure(baseHttp) ?: baseHttp
  private val networkGeneration = BarkupNetworkPolicy.register(http).let { registered ->
    (http.dns as? BarkupDns)?.generation ?: registered
  }
  private val tunnel = privateRoutes?.tunnel?.let { BarkupTunnel(baseHttp, it, networkGeneration) }
  private val tunneled = tunnel?.let {
    // The outer WebSocket inherits proxy, DNS and network policy from the regular client.
    // The inner connection uses a separate pool and never opens a direct socket.
    requireNotNull(privateRoutes).secure(baseHttp, overTunnel = true).newBuilder()
      .proxy(java.net.Proxy.NO_PROXY)
      .socketFactory(it)
      .connectionPool(okhttp3.ConnectionPool(1, 5, TimeUnit.SECONDS))
      .build()
  }
  private val activeCalls = mutableSetOf<Call>()
  private var canceled = false
  companion object {
    private val JSON = "application/json".toMediaType()
    private val BINARY = "application/octet-stream".toMediaType()
    private val EMPTY_BODY = ByteArray(0).toRequestBody()
    private const val MAX_CHUNK = 32 * 1024 * 1024
    private const val SEND_CHUNK = 4 * 1024 * 1024
    private const val MAX_CONTROL_RESPONSE = 16 * 1024 * 1024L
    internal const val DEFAULT_DOWNLOAD_CHUNK_BYTES = 4L * 1024 * 1024
    internal const val DEFAULT_MAX_DOWNLOAD_BYTES = 4L * 1024 * 1024 * 1024
    internal const val DEFAULT_ABORT_TIMEOUT_MS = 5_000L
    private val ABORT_LOCK = ReentrantLock()
    private val ABORT_IDLE = ABORT_LOCK.newCondition()
    private var abortWorkerActive = false

    private fun releaseAbortWorker() {
      ABORT_LOCK.lock()
      try {
        abortWorkerActive = false
        ABORT_IDLE.signalAll()
      } finally {
        ABORT_LOCK.unlock()
      }
    }

    internal fun awaitAbortWorkerIdle(timeoutMillis: Long = DEFAULT_ABORT_TIMEOUT_MS): Boolean {
      var remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
      ABORT_LOCK.lock()
      try {
        while (abortWorkerActive) {
          if (remainingNanos <= 0L) return false
          remainingNanos = ABORT_IDLE.awaitNanos(remainingNanos)
        }
        return true
      } finally {
        ABORT_LOCK.unlock()
      }
    }

    internal fun newHttpClient(): OkHttpClient {
      val dns = BarkupDns.create()
      return OkHttpClient.Builder()
      .socketFactory(BarkupSocketFactory(dns.socketOwner))
      .proxySelector(Networking.proxySelectorForSocks)
      .dns(dns)
      .addInterceptor { chain ->
        if (!Networking.isEnabled) throw IOException("Network is disabled")
        chain.proceed(chain.request())
      }
      .followRedirects(false)
      .followSslRedirects(false)
      .retryOnConnectionFailure(false)
      .callTimeout(90, TimeUnit.SECONDS)
      .build()
    }
  }

  init {
    require(api.isHttps && api.query == null && api.fragment == null && api.username.isEmpty() && api.password.isEmpty())
    require(token == null || BEARER_TOKEN.matches(token))
    require(downloadChunkBytes > 0L) { "Invalid Barkup download chunk size" }
    require(abortTimeoutMillis > 0L) { "Invalid Barkup abort timeout" }
  }

  fun redeem(offer: BarkupOffer): BarkupCredentials {
    require(api == offer.api && token == null && privateRoutes === offer.privateRoutes)
    return execute("POST", "pair/redeem", json(mapOf("token" to offer.token))) { response ->
      response.expect(200)
      val node = response.json()
      val deviceId = node.text("device_id")
      if (!node.path("version").isInt || node.path("version").asInt() != 1 || !BARKUP_DEVICE_ID.matches(deviceId) || !BARKUP_LABEL.matches(node.text("label"))) {
        throw IOException("Invalid Barkup pairing response")
      }
      BarkupCredentials(deviceId, node.bearer("token"), privateRoutes)
    }
  }

  suspend fun redeemCancellable(offer: BarkupOffer): BarkupCredentials = cancellable { redeem(offer) }

  suspend fun snapshotsCancellable(): List<String> = cancellable { snapshots() }

  private suspend fun <T> cancellable(request: () -> T): T = coroutineScope {
    suspendCancellableCoroutine { continuation ->
      val worker = launch(Dispatchers.IO) {
        continuation.resumeWith(runCatching(request))
      }
      continuation.invokeOnCancellation {
        cancel()
        worker.cancel()
      }
    }
  }

  fun mediaInventory(): Map<String, Long> = execute("GET", "files") { response ->
    response.expect(200)
    val files = response.json().path("files")
    if (!files.isObject) throw IOException("Invalid Barkup inventory")
    files.fields().asSequence().associate { (name, length) ->
      if (!BARKUP_MEDIA_NAME.matches(name) || !length.isIntegralNumber || !length.canConvertToLong() || length.asLong() <= 0) {
        throw IOException("Invalid Barkup inventory item")
      }
      name to length.asLong()
    }
  }

  fun snapshots(): List<String> = execute("GET", "snapshots") { response ->
    response.expect(200)
    val list = response.json()
    if (!list.isArray) throw IOException("Invalid Barkup snapshot list")
    list.map { item ->
      val name = item.textValue() ?: throw IOException("Invalid Barkup snapshot name")
      val timestamp = name.removePrefix("signal-backup-")
      if (timestamp == name || !BARKUP_TIMESTAMP.matches(timestamp)) throw IOException("Invalid Barkup snapshot name")
      timestamp
    }
  }

  fun beginSnapshot(timestamp: String) {
    require(BARKUP_TIMESTAMP.matches(timestamp))
    execute("POST", "snapshots/$timestamp", EMPTY_BODY) { it.expect(201) }
  }

  fun abortSnapshot(timestamp: String) {
    require(BARKUP_TIMESTAMP.matches(timestamp))
    checkActive()
    ABORT_LOCK.lock()
    val acquired = try {
      if (abortWorkerActive) {
        false
      } else {
        abortWorkerActive = true
        true
      }
    } finally {
      ABORT_LOCK.unlock()
    }
    if (!acquired) {
      throw IOException("Barkup snapshot abort worker busy")
    }
    val deadline = CallDeadline(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(abortTimeoutMillis))
    val failure = AtomicReference<Throwable?>()
    val done = CountDownLatch(1)
    val worker = try {
      Thread(
        {
          try {
            execute("DELETE", listOf("snapshots", timestamp), deadline = deadline) { it.expect(204, 404) }
          } catch (error: Throwable) {
            failure.set(error)
          } finally {
            releaseAbortWorker()
            done.countDown()
          }
        },
        "barkup-abort-$timestamp"
      ).apply {
        isDaemon = true
        start()
      }
    } catch (error: Throwable) {
      releaseAbortWorker()
      throw error
    }
    try {
      val remainingNanos = deadline.remainingNanos()
      if (remainingNanos <= 0L || !awaitAbortResult(done, remainingNanos)) {
        deadline.expire()
        worker.interrupt()
        throw SocketTimeoutException("Barkup snapshot abort timed out")
      }
    } catch (interrupted: InterruptedException) {
      deadline.expire()
      worker.interrupt()
      Thread.currentThread().interrupt()
      throw SocketTimeoutException("Barkup snapshot abort interrupted").also { it.initCause(interrupted) }
    }
    failure.get()?.let { throw it }
  }

  fun uploadMedia(name: String, ciphertext: File, session: BarkupUploadSession, confirmed: (Long) -> Unit = {}) {
    require(BARKUP_MEDIA_NAME.matches(name))
    val path = "files/${name.take(2)}/$name"
    upload("uploads", mapOf("name" to name, "length" to ciphertext.length()), ciphertext, session, confirmed) {
      sameBytes(path, ciphertext)
    }
  }

  fun uploadMember(timestamp: String, member: String, file: File, session: BarkupUploadSession) {
    require(BARKUP_TIMESTAMP.matches(timestamp) && member in SNAPSHOT_MEMBERS)
    if (file.length() <= SEND_CHUNK) {
      execute("PUT", "snapshots/$timestamp/$member", file.asRequestBody(BINARY)) { it.expect(204) }
    } else {
      upload("snapshots/$timestamp/uploads/$member", mapOf("length" to file.length()), file, session) { false }
    }
  }

  fun finalizeSnapshot(timestamp: String, members: Map<String, File>) {
    require(BARKUP_TIMESTAMP.matches(timestamp))
    val created = execute("POST", "snapshots/$timestamp/finalize", EMPTY_BODY) { response ->
      response.expect(200, 201)
      response.code == 201
    }
    if (created) {
      if (timestamp !in snapshots()) throw IOException("Barkup did not retain the new snapshot")
    } else if (!matchesSnapshot(timestamp, members)) {
      throw IOException("Barkup snapshot does not match the staged archive")
    }
  }

  fun pruneFiles(): BarkupPruneResult = execute("POST", listOf("files", "prune"), EMPTY_BODY) { response ->
    if (response.code == 409) return@execute BarkupPruneResult.Conflict
    response.expect(200)
    val node = response.json()
    if (!node.isObject || node.fieldNames().asSequence().toSet() != setOf("removed_bytes")) {
      throw IOException("Invalid Barkup prune response")
    }
    val removedBytes = node.long("removed_bytes")
    if (removedBytes < 0L) throw IOException("Invalid Barkup prune byte count")
    BarkupPruneResult.Pruned(removedBytes)
  }

  fun downloadSnapshotMember(
    timestamp: String,
    member: String,
    sink: OutputStream,
    range: BarkupByteRange? = null,
    maxBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES
  ): BarkupDownloadResult {
    validateSnapshotMember(timestamp, member)
    return download(listOf("snapshots", timestamp, member), sink, range, maxBytes)
  }

  fun downloadSnapshotMemberToFile(
    timestamp: String,
    member: String,
    destination: File,
    resume: Boolean = true,
    maxBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES,
    checkCapacity: (Long) -> Unit = {}
  ): Long {
    validateSnapshotMember(timestamp, member)
    return downloadToFile(listOf("snapshots", timestamp, member), destination, resume, maxBytes, checkCapacity)
  }

  fun downloadMedia(
    name: String,
    sink: OutputStream,
    range: BarkupByteRange? = null,
    maxBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES
  ): BarkupDownloadResult {
    require(BARKUP_MEDIA_NAME.matches(name)) { "Invalid Barkup media name" }
    return downloadMedia(name.take(2), name, sink, range, maxBytes)
  }

  fun downloadMedia(
    shard: String,
    name: String,
    sink: OutputStream,
    range: BarkupByteRange? = null,
    maxBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES
  ): BarkupDownloadResult {
    validateMediaSegments(shard, name)
    return download(listOf("files", shard, name), sink, range, maxBytes)
  }

  fun downloadMediaChunked(
    name: String,
    sink: OutputStream,
    maxBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES
  ): Long {
    require(BARKUP_MEDIA_NAME.matches(name)) { "Invalid Barkup media name" }
    return downloadMediaChunked(name.take(2), name, sink, maxBytes)
  }

  fun downloadMediaChunked(
    shard: String,
    name: String,
    sink: OutputStream,
    maxBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES
  ): Long {
    validateMediaSegments(shard, name)
    return downloadChunked(listOf("files", shard, name), sink, maxBytes)
  }

  fun downloadMediaToFile(
    name: String,
    destination: File,
    resume: Boolean = true,
    maxBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES,
    checkCapacity: (Long) -> Unit = {}
  ): Long {
    require(BARKUP_MEDIA_NAME.matches(name)) { "Invalid Barkup media name" }
    return downloadMediaToFile(name.take(2), name, destination, resume, maxBytes, checkCapacity)
  }

  fun downloadMediaToFile(
    shard: String,
    name: String,
    destination: File,
    resume: Boolean = true,
    maxBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES,
    checkCapacity: (Long) -> Unit = {}
  ): Long {
    validateMediaSegments(shard, name)
    return downloadToFile(listOf("files", shard, name), destination, resume, maxBytes, checkCapacity)
  }

  @Synchronized
  fun cancel() {
    canceled = true
    tunnel?.cancel()
    (http.dns as? BarkupDns)?.cancel()
    activeCalls.toList().forEach { it.cancel() }
  }

  fun matchesSnapshot(timestamp: String, members: Map<String, File>): Boolean {
    require(BARKUP_TIMESTAMP.matches(timestamp) && (members.keys == REQUIRED_MEMBERS || members.keys == SNAPSHOT_MEMBERS))
    return timestamp in snapshots() && members.all { (member, file) -> sameBytes("snapshots/$timestamp/$member", file) }
  }

  private fun upload(startPath: String, startFields: Map<String, Any>, file: File, session: BarkupUploadSession, confirmed: (Long) -> Unit = {}, recoverCommit: () -> Boolean) {
    val length = file.length()
    require(length > 0)
    val previous = session.read()
    val previousOffset = previous?.let(::uploadOffset)
    if (previous != null && previousOffset == null && recoverCommit()) {
      session.clear()
      return
    }
    val id = if (previousOffset != null) {
      checkNotNull(previous)
    } else {
      execute("POST", startPath, json(startFields)) { response ->
        response.expect(201)
        val info = response.json()
        val newId = info.text("id")
        if (!BARKUP_UPLOAD_ID.matches(newId) || info.long("offset") != 0L || info.long("chunk_max") != MAX_CHUNK.toLong()) {
          throw IOException("Invalid Barkup upload session")
        }
        session.save(newId)
        newId
      }
    }
    var offset = previousOffset ?: 0L
    if (offset !in 0..length) throw IOException("Invalid Barkup upload offset")
    confirmed(offset)

    while (offset < length) {
      val count = minOf(length - offset, SEND_CHUNK.toLong())
      val nextOffset = offset + count
      val recorded = execute("PATCH", "uploads/$id", FileChunk(file, offset, count), offset) { response ->
        response.expect(204)
        response.uploadOffset()
      }
      if (recorded != nextOffset) throw IOException("Unexpected Barkup upload offset")
      offset = recorded
      confirmed(offset)
    }

    execute("POST", "uploads/$id/commit", EMPTY_BODY) { it.expect(200, 201) }
    session.clear()
  }

  private fun uploadOffset(id: String): Long? {
    if (!BARKUP_UPLOAD_ID.matches(id)) throw IOException("Invalid saved Barkup upload session")
    return execute("HEAD", "uploads/$id") { response ->
      if (response.code == 404) {
        null
      } else {
        response.expect(204)
        response.uploadOffset()
      }
    }
  }

  private fun sameBytes(path: String, file: File): Boolean = execute("GET", path) { response ->
    if (response.code == 404) return@execute false
    response.expect(200)
    val length = file.length()
    val body = response.body ?: throw IOException("Missing Barkup data")
    if (body.contentLength() != length) return@execute false

    val expected = HashingSink.sha256(blackholeSink())
    file.source().use { source -> expected.buffer().use { it.writeAll(source) } }
    val actual = HashingSink.sha256(blackholeSink())
    val size = actual.buffer().use { sink ->
      val input = body.source()
      var remaining = length
      while (remaining > 0L) {
        checkActive()
        val read = input.read(sink.buffer, minOf(remaining, 64 * 1024L))
        if (read == -1L) break
        remaining -= read
        sink.emitCompleteSegments()
      }
      length - remaining
    }
    size == length && body.source().exhausted() && actual.hash == expected.hash
  }

  private fun validateSnapshotMember(timestamp: String, member: String) {
    require(BARKUP_TIMESTAMP.matches(timestamp)) { "Invalid Barkup snapshot timestamp" }
    require(member in SNAPSHOT_MEMBERS) { "Invalid Barkup snapshot member" }
  }

  private fun validateMediaSegments(shard: String, name: String) {
    require(BARKUP_MEDIA_SHARD.matches(shard)) { "Invalid Barkup media shard" }
    require(BARKUP_MEDIA_NAME.matches(name)) { "Invalid Barkup media name" }
    require(name.startsWith(shard)) { "Barkup media shard does not match media name" }
  }

  private fun download(
    segments: List<String>,
    sink: OutputStream,
    range: BarkupByteRange?,
    maxBytes: Long
  ): BarkupDownloadResult {
    require(maxBytes >= 0L) { "Invalid Barkup maxBytes" }
    if (range != null && range.start > maxBytes) {
      throw IOException("Barkup download exceeds size limit")
    }
    return execute("GET", segments, range = range) { response ->
      if (range != null) {
        when (response.code) {
          206 -> {
            val rangeInfo = response.parseContentRange(range)
            if (rangeInfo.total > maxBytes) {
              throw IOException("Barkup download exceeds size limit")
            }
            val contentLength = response.strictContentLength()
            val expectedChunk = rangeInfo.end - rangeInfo.start + 1
            if (contentLength != expectedChunk) {
              throw IOException("Barkup Content-Length does not match Content-Range")
            }
            if (expectedChunk > maxBytes) {
              throw IOException("Barkup download exceeds size limit")
            }
            val body = response.body ?: throw IOException("Missing Barkup data")
            streamExact(body.source(), expectedChunk, maxBytes) { bytes, count -> sink.write(bytes, 0, count) }
            sink.flush()
            BarkupDownloadResult(
              bytesWritten = expectedChunk,
              totalLength = rangeInfo.total,
              rangeStart = rangeInfo.start,
              partial = true
            )
          }
          200 -> {
            if (range.start != 0L || range.endInclusive != null) {
              throw IOException("Barkup server ignored requested byte range")
            }
            val contentLength = response.strictContentLength()
            if (contentLength > maxBytes) {
              throw IOException("Barkup download exceeds size limit")
            }
            val body = response.body ?: throw IOException("Missing Barkup data")
            streamExact(body.source(), contentLength, maxBytes) { bytes, count -> sink.write(bytes, 0, count) }
            sink.flush()
            BarkupDownloadResult(
              bytesWritten = contentLength,
              totalLength = contentLength,
              rangeStart = 0L,
              partial = false
            )
          }
          else -> {
            response.expect(206)
            error("Unreachable")
          }
        }
      } else {
        response.expect(200)
        val contentLength = response.strictContentLength()
        if (contentLength > maxBytes) {
          throw IOException("Barkup download exceeds size limit")
        }
        val body = response.body ?: throw IOException("Missing Barkup data")
        streamExact(body.source(), contentLength, maxBytes) { bytes, count -> sink.write(bytes, 0, count) }
        sink.flush()
        BarkupDownloadResult(
          bytesWritten = contentLength,
          totalLength = contentLength,
          rangeStart = 0L,
          partial = false
        )
      }
    }
  }

  private fun downloadChunked(
    segments: List<String>,
    sink: OutputStream,
    maxBytes: Long
  ): Long {
    require(maxBytes >= 0L) { "Invalid Barkup maxBytes" }
    var offset = 0L
    var expectedTotal: Long? = null

    while (true) {
      val range = nextChunkRange(offset, expectedTotal, maxBytes)
      val finished = execute("GET", segments, range = range) { response ->
        when (response.code) {
          206 -> {
            val rangeInfo = response.parseContentRange(range)
            if (rangeInfo.total > maxBytes) {
              throw IOException("Barkup download exceeds size limit")
            }
            val previousTotal = expectedTotal
            if (previousTotal != null && rangeInfo.total != previousTotal) {
              throw IOException("Barkup Content-Range total changed during download")
            }
            expectedTotal = rangeInfo.total
            val contentLength = response.strictContentLength()
            val expectedChunk = rangeInfo.end - rangeInfo.start + 1
            if (contentLength != expectedChunk) {
              throw IOException("Barkup Content-Length does not match Content-Range")
            }
            if (expectedChunk > maxBytes - offset) {
              throw IOException("Barkup download exceeds size limit")
            }
            val body = response.body ?: throw IOException("Missing Barkup data")
            streamExact(body.source(), expectedChunk, maxBytes - offset) { bytes, count ->
              sink.write(bytes, 0, count)
            }
            offset = rangeInfo.end + 1
            offset == rangeInfo.total
          }
          200 -> {
            if (offset != 0L || expectedTotal != null) {
              throw IOException("Barkup server ignored byte range during chunked download")
            }
            val contentLength = response.strictContentLength()
            if (contentLength > maxBytes) {
              throw IOException("Barkup download exceeds size limit")
            }
            val body = response.body ?: throw IOException("Missing Barkup data")
            streamExact(body.source(), contentLength, maxBytes) { bytes, count ->
              sink.write(bytes, 0, count)
            }
            offset = contentLength
            expectedTotal = contentLength
            true
          }
          416 -> {
            val total = response.unsatisfiedRangeTotal()
            if (total > maxBytes) {
              throw IOException("Barkup download exceeds size limit")
            }
            if (offset == 0L && expectedTotal == null && total == 0L) {
              expectedTotal = 0L
              true
            } else {
              throw IOException("Invalid Barkup 416 response during chunked download")
            }
          }
          else -> {
            response.expect(206)
            error("Unreachable")
          }
        }
      }
      if (finished) break
    }
    sink.flush()
    return offset
  }

  private fun downloadToFile(
    segments: List<String>,
    destination: File,
    resume: Boolean,
    maxBytes: Long,
    checkCapacity: (Long) -> Unit
  ): Long {
    require(maxBytes >= 0L) { "Invalid Barkup maxBytes" }
    val destPath = destination.toPath()
    if (Files.isSymbolicLink(destPath)) {
      throw IOException("Barkup download destination must not be a symbolic link")
    }
    val parent = destination.parentFile
    if (parent != null) {
      val parentPath = parent.toPath()
      if (Files.isSymbolicLink(parentPath)) {
        throw IOException("Barkup download directory must not be a symbolic link")
      }
      if (!Files.exists(parentPath, LinkOption.NOFOLLOW_LINKS)) {
        if (!parent.mkdirs() && !Files.isDirectory(parentPath, LinkOption.NOFOLLOW_LINKS)) {
          throw IOException("Unable to create Barkup download directory")
        }
      } else if (!Files.isDirectory(parentPath, LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("Barkup download parent is not a directory")
      }
    }

    val existingLength = if (resume && Files.exists(destPath, LinkOption.NOFOLLOW_LINKS)) {
      if (!Files.isRegularFile(destPath, LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("Barkup download destination is not a regular file")
      }
      val length = destination.length()
      if (length > maxBytes) {
        Files.deleteIfExists(destPath)
        throw IOException("Barkup partial download exceeds size limit")
      }
      length
    } else {
      0L
    }

    val workingFile = if (resume) {
      destination
    } else {
      File(parent ?: File("."), ".${destination.name}.${UUID.randomUUID()}.tmp")
    }

    var offset = existingLength
    var expectedTotal: Long? = null
    var capacityChecked = false

    try {
      while (true) {
        val range = nextChunkRange(offset, expectedTotal, maxBytes)
        val finished = execute("GET", segments, range = range) { response ->
          when (response.code) {
            416 -> {
              val total = response.unsatisfiedRangeTotal()
              if (total > maxBytes) {
                throw IOException("Barkup download exceeds size limit")
              }
              if (expectedTotal != null) {
                if (total < offset) {
                  Files.deleteIfExists(workingFile.toPath())
                }
                throw IOException("Unexpected Barkup 416 during chunked download")
              }
              when {
                total == offset -> {
                  if (offset == 0L) {
                    writeEmptyFileAtomically(workingFile)
                  } else {
                    val workingPath = workingFile.toPath()
                    if (Files.isSymbolicLink(workingPath) ||
                      !Files.isRegularFile(workingPath, LinkOption.NOFOLLOW_LINKS) ||
                      workingFile.length() != total
                    ) {
                      throw IOException("Barkup completed file length mismatch")
                    }
                  }
                  expectedTotal = total
                  true
                }
                total < offset -> {
                  Files.deleteIfExists(workingFile.toPath())
                  throw BarkupHttpException(416)
                }
                else -> {
                  throw IOException("Invalid Barkup 416 response for in-bounds range")
                }
              }
            }
            206 -> {
              val rangeInfo = response.parseContentRange(range)
              if (rangeInfo.total > maxBytes) {
                throw IOException("Barkup download exceeds size limit")
              }
              val previousTotal = expectedTotal
              if (previousTotal != null && rangeInfo.total != previousTotal) {
                throw IOException("Barkup Content-Range total changed during download")
              }
              val contentLength = response.strictContentLength()
              val expectedChunk = rangeInfo.end - rangeInfo.start + 1
              if (contentLength != expectedChunk) {
                throw IOException("Barkup Content-Length does not match Content-Range")
              }
              if (expectedChunk > maxBytes - offset) {
                throw IOException("Barkup download exceeds size limit")
              }
              if (!capacityChecked) {
                checkCapacity(rangeInfo.total - offset)
                capacityChecked = true
              }
              expectedTotal = rangeInfo.total
              val body = response.body ?: throw IOException("Missing Barkup data")
              val workingPath = workingFile.toPath()
              if (Files.isSymbolicLink(workingPath)) {
                throw IOException("Barkup download target must not be a symbolic link")
              }
              if (offset > 0L && !Files.isRegularFile(workingPath, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Barkup partial download file is missing")
              }
              RandomAccessFile(workingFile, "rw").use { output ->
                val currentLength = output.length()
                if (currentLength != offset) {
                  throw IOException("Barkup partial download length mismatch")
                }
                output.seek(offset)
                streamExact(body.source(), expectedChunk, maxBytes - offset) { bytes, count ->
                  output.write(bytes, 0, count)
                }
                output.fd.sync()
                val expectedEnd = rangeInfo.end + 1
                if (output.length() != expectedEnd) {
                  throw IOException("Barkup resumed download length mismatch")
                }
              }
              offset = rangeInfo.end + 1
              offset == rangeInfo.total
            }
            200 -> {
              if (expectedTotal != null) {
                throw IOException("Barkup server ignored byte range during chunked download")
              }
              val contentLength = response.strictContentLength()
              if (contentLength > maxBytes) {
                throw IOException("Barkup download exceeds size limit")
              }
              if (!capacityChecked) {
                checkCapacity(contentLength)
                capacityChecked = true
              }
              val body = response.body ?: throw IOException("Missing Barkup data")
              val temp = File(workingFile.parentFile ?: File("."), ".${workingFile.name}.${UUID.randomUUID()}.tmp")
              try {
                if (Files.isSymbolicLink(temp.toPath())) {
                  throw IOException("Barkup temporary file must not be a symbolic link")
                }
                FileOutputStream(temp, false).use { output ->
                  streamExact(body.source(), contentLength, maxBytes) { bytes, count ->
                    output.write(bytes, 0, count)
                  }
                  output.fd.sync()
                }
                if (temp.length() != contentLength) {
                  throw IOException("Barkup download length mismatch")
                }
                replaceFileAtomically(temp, workingFile)
              } finally {
                runCatching { Files.deleteIfExists(temp.toPath()) }
              }
              offset = contentLength
              expectedTotal = contentLength
              true
            }
            else -> {
              response.expect(206)
              error("Unreachable")
            }
          }
        }
        if (finished) break
      }

      val finalTotal = expectedTotal ?: offset
      if (workingFile.length() != finalTotal) {
        throw IOException("Barkup download length mismatch")
      }
      if (workingFile != destination) {
        replaceFileAtomically(workingFile, destination)
      }
      return finalTotal
    } finally {
      if (workingFile != destination) {
        runCatching { Files.deleteIfExists(workingFile.toPath()) }
      }
    }
  }

  private fun nextChunkRange(offset: Long, expectedTotal: Long?, maxBytes: Long): BarkupByteRange {
    if (offset > maxBytes) {
      throw IOException("Barkup download exceeds size limit")
    }
    if (offset == maxBytes) {
      return BarkupByteRange(offset, offset)
    }
    val maxEnd = if (expectedTotal != null) minOf(expectedTotal - 1, maxBytes - 1) else maxBytes - 1
    val chunkEnd = if (offset > Long.MAX_VALUE - (downloadChunkBytes - 1)) {
      maxEnd
    } else {
      minOf(offset + downloadChunkBytes - 1, maxEnd)
    }
    return BarkupByteRange(offset, chunkEnd)
  }

  private fun writeEmptyFileAtomically(target: File) {
    val temp = File(target.parentFile ?: File("."), ".${target.name}.${UUID.randomUUID()}.tmp")
    try {
      if (Files.isSymbolicLink(temp.toPath())) {
        throw IOException("Barkup temporary file must not be a symbolic link")
      }
      FileOutputStream(temp, false).use { output ->
        output.fd.sync()
      }
      replaceFileAtomically(temp, target)
    } finally {
      runCatching { Files.deleteIfExists(temp.toPath()) }
    }
  }

  private fun replaceFileAtomically(source: File, target: File) {
    val targetPath = target.toPath()
    if (Files.isSymbolicLink(targetPath)) {
      throw IOException("Barkup download target must not be a symbolic link")
    }
    try {
      Files.move(source.toPath(), targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
      Files.move(source.toPath(), targetPath, StandardCopyOption.REPLACE_EXISTING)
    }
  }

  private fun streamExact(source: BufferedSource, expectedBytes: Long, maxBytes: Long, write: (ByteArray, Int) -> Unit) {
    if (expectedBytes > maxBytes) throw IOException("Barkup download exceeds size limit")
    val buffer = ByteArray(64 * 1024)
    var remaining = expectedBytes
    var totalRead = 0L
    while (remaining > 0L) {
      checkActive()
      BarkupNetworkPolicy.checkGeneration(networkGeneration)
      val toRead = minOf(remaining, buffer.size.toLong()).toInt()
      val read = source.read(buffer, 0, toRead)
      if (read == -1) throw EOFException("Truncated Barkup download")
      if (read == 0) throw IOException("Barkup download made no progress")
      totalRead += read
      if (totalRead > maxBytes) throw IOException("Barkup download exceeds size limit")
      write(buffer, read)
      remaining -= read
    }
    if (!source.exhausted()) throw IOException("Unexpected trailing Barkup download bytes")
  }

  private fun <T> execute(method: String, path: String, body: RequestBody? = null, offset: Long? = null, read: (Response) -> T): T {
    return execute(method, path.split('/'), body, offset, null, null, read)
  }

  private fun <T> execute(
    method: String,
    segments: List<String>,
    body: RequestBody? = null,
    offset: Long? = null,
    range: BarkupByteRange? = null,
    deadline: CallDeadline? = null,
    read: (Response) -> T
  ): T {
    checkActive()
    val url = api.newBuilder().apply {
      segments.forEach { segment ->
        require(segment.isNotEmpty() && segment != "." && segment != "..") { "Invalid Barkup path segment" }
        addPathSegment(segment)
      }
    }.build()
    val builder = Request.Builder().url(url).method(method, body).header("Accept-Encoding", "identity")
    token?.let { builder.header("Authorization", "Bearer $it") }
    offset?.let { builder.header("Upload-Offset", it.toString()) }
    range?.let { builder.header("Range", it.headerValue()) }
    val routes = privateRoutes?.ordered(activeRoute) ?: listOf(api)
    for ((index, route) in routes.withIndex()) {
      checkActive()
      val remainingMillis = deadline?.remainingMillis()
      val attempt = BarkupPrivateRoutes.Attempt()
      val viaTunnel = route == privateRoutes?.tunnel
      val baseClient = if (viaTunnel) requireNotNull(tunneled) else http
      val client = if (remainingMillis != null) baseClient.withCallDeadline(remainingMillis) else baseClient
      val request = builder.url(if (viaTunnel) url else url.newBuilder().host(route.host).build()).tag(BarkupPrivateRoutes.Attempt::class.java, attempt).build()
      try {
        return executeOnce(client, request, deadline, read).also { activeRoute = route }
      } catch (failure: IOException) {
        if (attempt.connected || index == routes.lastIndex) throw failure
      }
    }
    throw IOException("No Barkup route")
  }

  private fun <T> executeOnce(http: OkHttpClient, request: Request, deadline: CallDeadline?, read: (Response) -> T): T {
    val call = synchronized(this) {
      if (canceled) throw IOException("Barkup client canceled")
      BarkupNetworkPolicy.newCall(http, networkGeneration, request).also { activeCalls.add(it) }
    }
    try {
      deadline?.attach(call)
      val result = call.execute().use { response ->
        if (response.priorResponse != null) {
          throw IOException("Unexpected Barkup redirect")
        }
        response.requireIdentityEncoding()
        read(response)
      }
      synchronized(this) {
        if (canceled) throw IOException("Barkup client canceled")
        BarkupNetworkPolicy.complete(call, networkGeneration)
      }
      return result
    } finally {
      deadline?.detach(call)
      BarkupNetworkPolicy.finish(call)
      synchronized(this) { activeCalls.remove(call) }
    }
  }

  private fun OkHttpClient.withCallDeadline(timeoutMillis: Long): OkHttpClient {
    fun clamp(current: Int): Long = if (current == 0) timeoutMillis else minOf(current.toLong(), timeoutMillis)
    return newBuilder()
      .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
      .connectTimeout(clamp(connectTimeoutMillis), TimeUnit.MILLISECONDS)
      .readTimeout(clamp(readTimeoutMillis), TimeUnit.MILLISECONDS)
      .writeTimeout(clamp(writeTimeoutMillis), TimeUnit.MILLISECONDS)
      .build()
  }

  private class CallDeadline(private val deadlineNanos: Long) {
    private val lock = Any()
    private var expired = false
    private var currentCall: Call? = null

    fun remainingNanos(): Long = deadlineNanos - System.nanoTime()

    fun remainingMillis(): Long {
      if (synchronized(lock) { expired }) throw SocketTimeoutException("Barkup request timed out")
      val millis = TimeUnit.NANOSECONDS.toMillis(remainingNanos())
      if (millis <= 0L) {
        expire()
        throw SocketTimeoutException("Barkup request timed out")
      }
      return millis
    }

    fun attach(call: Call) {
      val shouldCancel = synchronized(lock) {
        if (expired) {
          true
        } else {
          currentCall = call
          false
        }
      }
      if (shouldCancel) {
        call.cancel()
        throw SocketTimeoutException("Barkup request timed out")
      }
    }

    fun detach(call: Call) = synchronized(lock) {
      if (currentCall === call) currentCall = null
    }

    fun expire() {
      val call = synchronized(lock) {
        expired = true
        currentCall.also { currentCall = null }
      }
      call?.cancel()
    }
  }

  private fun json(fields: Map<String, Any>): RequestBody = JsonUtil.toJson(fields).toRequestBody(JSON)

  private fun Response.json(): JsonNode {
    val source = body?.source() ?: throw IOException("Missing Barkup response")
    if (source.request(MAX_CONTROL_RESPONSE + 1)) throw IOException("Barkup response exceeds size limit")
    return barkupJson(source.readUtf8())
  }

  private fun JsonNode.long(name: String): Long {
    val field = path(name)
    if (!field.isIntegralNumber || !field.canConvertToLong()) throw IOException("Invalid Barkup number")
    return field.asLong()
  }

  private fun Response.uploadOffset(): Long = header("Upload-Offset")?.toLongOrNull() ?: throw IOException("Missing Barkup upload offset")

  private fun Response.requireIdentityEncoding() {
    val values = headers("Content-Encoding")
    for (header in values) {
      val tokens = header.split(',')
      if (tokens.isEmpty() || tokens.any { !it.trim().equals("identity", ignoreCase = true) }) {
        throw IOException("Unsupported Barkup Content-Encoding")
      }
    }
  }

  private fun Response.strictContentLength(): Long {
    val contentLengthHeaders = headers("Content-Length")
    if (contentLengthHeaders.size > 1) throw IOException("Duplicate Barkup Content-Length")
    val contentLength = body?.contentLength() ?: -1L
    if (contentLength < 0L) throw IOException("Missing Barkup Content-Length")
    return contentLength
  }

  private fun Response.singleContentRange(): String {
    val values = headers("Content-Range")
    if (values.isEmpty()) throw IOException("Missing Barkup Content-Range")
    if (values.size != 1) throw IOException("Duplicate Barkup Content-Range")
    return values.single()
  }

  private fun Response.parseContentRange(requested: BarkupByteRange): ContentRange {
    val value = singleContentRange()
    val match = CONTENT_RANGE_BYTES.matchEntire(value) ?: throw IOException("Invalid Barkup Content-Range")
    val start = match.groupValues[1].toLongOrNull() ?: throw IOException("Invalid Barkup Content-Range")
    val end = match.groupValues[2].toLongOrNull() ?: throw IOException("Invalid Barkup Content-Range")
    val total = match.groupValues[3].toLongOrNull() ?: throw IOException("Invalid Barkup Content-Range")
    if (start < 0L || start > end || end >= total) throw IOException("Invalid Barkup Content-Range bounds")
    if (start != requested.start) throw IOException("Unexpected Barkup Content-Range start")
    val expectedEnd = if (requested.endInclusive != null) minOf(requested.endInclusive, total - 1) else total - 1
    if (end != expectedEnd) throw IOException("Unexpected Barkup Content-Range end")
    return ContentRange(start, end, total)
  }

  private fun Response.unsatisfiedRangeTotal(): Long {
    val value = singleContentRange()
    val match = CONTENT_RANGE_UNSATISFIED.matchEntire(value) ?: throw IOException("Invalid Barkup Content-Range")
    return match.groupValues[1].toLongOrNull() ?: throw IOException("Invalid Barkup Content-Range")
  }

  private fun Response.expect(vararg statuses: Int) {
    if (code !in statuses) throw BarkupHttpException(code)
  }

  private data class ContentRange(val start: Long, val end: Long, val total: Long)

  private class FileChunk(private val file: File, private val offset: Long, private val length: Long) : RequestBody() {
    override fun contentType() = BINARY
    override fun contentLength() = length

    override fun writeTo(sink: BufferedSink) {
      RandomAccessFile(file, "r").use { input ->
        input.seek(offset)
        val bytes = ByteArray(64 * 1024)
        var remaining = length
        while (remaining > 0) {
          val count = minOf(remaining, bytes.size.toLong()).toInt()
          input.readFully(bytes, 0, count)
          sink.write(bytes, 0, count)
          remaining -= count
        }
      }
    }
  }
}

internal class BarkupHttpException(val status: Int) : IOException("Barkup HTTP $status")

internal sealed interface BarkupPruneResult {
  data class Pruned(val removedBytes: Long) : BarkupPruneResult
  data object Conflict : BarkupPruneResult
}

internal data class BarkupByteRange(val start: Long, val endInclusive: Long? = null) {
  init {
    require(start >= 0L) { "Invalid Barkup range start" }
    require(endInclusive == null || endInclusive >= start) { "Invalid Barkup range end" }
  }

  fun headerValue(): String = if (endInclusive != null) "bytes=$start-$endInclusive" else "bytes=$start-"
}

internal data class BarkupDownloadResult(
  val bytesWritten: Long,
  val totalLength: Long,
  val rangeStart: Long,
  val partial: Boolean
)

internal interface BarkupUploadSession {
  fun read(): String?
  fun save(id: String)
  fun clear()
}
