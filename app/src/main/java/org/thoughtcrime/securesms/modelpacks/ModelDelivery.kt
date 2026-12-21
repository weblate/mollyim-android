/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.modelpacks

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.CancellationSignal
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.net.Networking
import org.thoughtcrime.securesms.net.DohClient
import org.thoughtcrime.securesms.net.SequentialDns
import org.thoughtcrime.securesms.net.SocksProxy
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Semaphore

/** Stable identifiers shared with the companion integration. */
object ModelPacks {
  const val TINYASR_MULTILINGUAL_V1 = "tinyasr-en-es-it-pt-v1"
  const val TINYASR_MULTILINGUAL_V1_ASR = "tinyasr-en-es-it-pt-v1-asr"
  const val TINYASR_MULTILINGUAL_V1_VAD = "tinyasr-en-es-it-pt-v1-vad"
}

/** Catalog entries are shipped in the application, never supplied by a companion or server. */
internal data class ModelArtifact(val id: String, val url: String, val length: Long, val sha256: String)

internal object ModelCatalog {
  private const val BASE = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/444b8ff30da9237f4b0e9532bf483d158dde40cb/models"
  val artifacts: Map<String, ModelArtifact> = listOf(
    ModelArtifact(ModelPacks.TINYASR_MULTILINGUAL_V1_ASR, "$BASE/en-es-it-pt.tzf.gz", 32_201_841, "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20"),
    ModelArtifact(ModelPacks.TINYASR_MULTILINGUAL_V1_VAD, "$BASE/silero_vad.onnx.gz", 1_936_861, "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13")
  ).associateBy { it.id }
}

/**
 * The integration authenticates the companion and its installation receipt before calling
 * the future receipt adapter. A descriptor is read-only and the source remains until explicit cleanup.
 * All operations perform disk or network I/O and must run off the main thread.
 * A cancellation signal may be used by only one active operation across all instances;
 * concurrent reuse is rejected with IOException. Sequential reuse is supported.
 */
class ModelDelivery internal constructor(
  private val context: Context,
  private val catalog: Map<String, ModelArtifact>,
  private val client: OkHttpClient?,
  private val enabled: () -> Boolean
) {
  internal companion object {
    val processLock = Any()
    private val signalLock = Any()
    private val activeSignals = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<CancellationSignal, Boolean>())
    val importSlot = Semaphore(1)
    private class Policy {
      var retired = false
      var systemRoute: Proxy? = null
      var socks: SocksProxy? = null
      val clients = mutableListOf<OkHttpClient>()
      val calls = mutableSetOf<Call>()
      val sockets = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Socket, Boolean>())
      lateinit var artifactClient: OkHttpClient
      fun retire() {
        retired = true
        calls.forEach { it.cancel() }
        sockets.toList().forEach { runCatching { it.close() } }
        clients.forEach { it.dispatcher.cancelAll(); it.connectionPool.evictAll() }
      }
    }
    private var policy: Policy? = null
    private val listener = Networking.addPolicyListener {
      policy?.retire()
      policy = null
    }

    private val observingProxy = AtomicBoolean(false)
    @Volatile private var appContext: Context? = null
    private val proxyReceiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context?, intent: Intent?) { Networking.invalidateNetworkPolicy() }
    }
    @Suppress("DEPRECATION")
    private fun observeProxy(context: Context) {
      val app = context.applicationContext ?: context
      appContext = app
      if (observingProxy.compareAndSet(false, true)) {
        try { app.registerReceiver(proxyReceiver, IntentFilter("android.intent.action.PROXY_CHANGE")) }
        catch (error: RuntimeException) { observingProxy.set(false); throw error }
      }
    }
    private fun systemRoute(): Proxy {
      val manager = appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
      val configuredProxy = manager?.defaultProxy
      val pac = configuredProxy?.pacFileUrl
      if (pac != null && pac != Uri.EMPTY && pac.toString().isNotEmpty()) throw IOException("PAC proxy routes cannot be pinned")
      val selector = ProxySelector.getDefault() ?: run {
        if (configuredProxy != null && !configuredProxy.host.isNullOrBlank()) throw IOException("Configured system proxy has no selector")
        return Proxy.NO_PROXY
      }
      val routes = listOf("huggingface.co", "us.aws.cdn.hf.co", "1.1.1.1", "9.9.9.9").map { host ->
        selector.select(java.net.URI("https://$host"))?.firstOrNull() ?: throw IOException("No system proxy route")
      }
      if (configuredProxy != null && !configuredProxy.host.isNullOrBlank()) {
        val expectedHost = configuredProxy.host!!
        val expectedPort = configuredProxy.port
        if (routes.any { route ->
            val address = route.address() as? InetSocketAddress
            route.type() != Proxy.Type.HTTP || address == null ||
              !address.hostString.equals(expectedHost, ignoreCase = true) || address.port != expectedPort
          }) throw IOException("Configured system proxy route does not match")
      }
      if (routes.any { it != routes.first() }) throw IOException("Different system proxy routes are unsupported")
      return routes.first()
    }
    // Platform proxy inspection may use Binder or DNS; never perform it under policyLock.
    private fun checkRoute(current: Policy) {
      if (current.systemRoute != null && systemRoute() != current.systemRoute) throw IOException("Network policy changed")
    }
    private fun checkPolicy(current: Policy) {
      if (current.retired || policy !== current || !Networking.isEnabled || Networking.socksProxy != current.socks) throw IOException("Network policy changed")
    }
    private fun generation(): Policy {
      val socks = Networking.socksProxy
      val route = if (socks != null) socks.makeProxy() ?: Networking.DUMMY_PROXY else systemRoute()
      if (route == Networking.DUMMY_PROXY) throw IOException("Proxy socket address not available")
      val existing = Networking.withPolicyLock {
        if (!Networking.isEnabled || Networking.socksProxy != socks) throw IOException("Network policy changed")
        policy?.let { current ->
          if (!current.retired && current.socks == socks && current.systemRoute == if (socks == null) route else null) current
          else { current.retire(); policy = null; null }
        }
      }
      if (existing != null) return existing
      val generation = Policy().apply { this.socks = socks; systemRoute = if (socks == null) route else null }
      val socketProxy = if (route.type() == Proxy.Type.SOCKS) route else Proxy.NO_PROXY
      val selectorRoute = if (route.type() == Proxy.Type.HTTP) route else Proxy.NO_PROXY
      val selector = object : ProxySelector() {
        override fun select(uri: java.net.URI?): List<Proxy> = listOf(selectorRoute)
        override fun connectFailed(uri: java.net.URI?, address: SocketAddress?, error: IOException?) = Unit
      }
      val sockets = object : SocketFactory() {
        override fun createSocket(): Socket {
          checkRoute(generation)
          return Networking.withPolicyLock {
            checkPolicy(generation)
            Socket(socketProxy).also { generation.sockets.add(it) }
          }
        }
        override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: String?, port: Int, local: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int, local: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()
      }
      val guard = Interceptor { chain ->
        checkRoute(generation)
        Networking.withPolicyLock { checkPolicy(generation) }
        chain.proceed(chain.request())
      }
      fun doh(url: String): Dns {
        val http = DohClient.buildHttpClient(sockets, selector).newBuilder()
          .connectionPool(ConnectionPool()).followRedirects(false).followSslRedirects(false).addInterceptor(guard).build()
        generation.clients.add(http)
        return DohClient(url, http)
      }
      val first = doh("https://1.1.1.1/dns-query")
      val second = doh("https://9.9.9.9/dns-query")
      val dns = if (route.type() == Proxy.Type.SOCKS) SequentialDns(first, second) else SequentialDns(Dns.SYSTEM, first, second)
      generation.artifactClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool()).socketFactory(sockets).dns(dns).proxySelector(selector)
        .followRedirects(false).followSslRedirects(false).addInterceptor(guard).build()
      generation.clients.add(generation.artifactClient)
      return Networking.withPolicyLock {
        if (!Networking.isEnabled || Networking.socksProxy != socks) throw IOException("Network policy changed")
        val current = policy
        if (current != null) {
          generation.retire()
          if (current.socks != socks || current.systemRoute != generation.systemRoute || current.retired) throw IOException("Network policy changed")
          current
        } else {
          policy = generation
          generation
        }
      }
    }
    internal fun networkClient(): OkHttpClient = generation().artifactClient
  }

  constructor(context: Context) : this(context, ModelCatalog.artifacts, null, { CollieFlags.modelDelivery }) {
    observeProxy(context)
  }

  private class Operation {
    val cancelled = AtomicBoolean(false)
    @Volatile var call: Call? = null
    @Volatile var signal: CancellationSignal? = null
    @Volatile var descriptor: ParcelFileDescriptor? = null
    @Volatile var generation: Policy? = null
    fun cancel() {
      val resources = synchronized(this) {
        cancelled.set(true)
        Triple(call, signal, descriptor)
      }
      resources.first?.cancel()
      Networking.withPolicyLock {
        generation?.let { current ->
          if (policy === current) { current.retire(); policy = null }
        }
      }
      resources.second?.cancel()
      runCatching { resources.third?.close() }
    }
  }
  private val operations = mutableSetOf<Operation>()
  private val currentOperation = ThreadLocal<Operation>()
  private val root = File(context.noBackupFilesDir, "model-delivery")

  private inline fun <T> operation(cancellation: CancellationSignal? = null, action: () -> T): T {
    val value = Operation()
    synchronized(operations) {
      if (cancellation != null) {
        synchronized(signalLock) {
          if (!activeSignals.add(cancellation)) throw IOException("Cancellation signal already in use")
        }
      }
      operations.add(value)
    }
    if (cancellation != null) {
      try { cancellation.setOnCancelListener { value.cancel() } }
      catch (error: Throwable) {
        runCatching { cancellation.setOnCancelListener(null) }
        synchronized(operations) {
          operations.remove(value)
          synchronized(signalLock) { activeSignals.remove(cancellation) }
        }
        throw error
      }
    }
    val previous = currentOperation.get()
    currentOperation.set(value)
    try { return action() } finally {
      try {
        if (cancellation != null) {
          try { cancellation.setOnCancelListener(null) } finally { synchronized(signalLock) { activeSignals.remove(cancellation) } }
        }
      } finally {
        if (previous == null) currentOperation.remove() else currentOperation.set(previous)
        synchronized(operations) { operations.remove(value) }
      }
    }
  }

  /** Interrupts current operations. Partial downloads remain available for resumption. */
  fun cancel() {
    val snapshot = synchronized(operations) { operations.toList() }
    snapshot.forEach { it.cancel() }
  }

  /** Progress runs on the caller's thread. A cancellation signal may be used by only one active operation across instances. */
  fun download(id: String, cancellation: CancellationSignal? = null, progress: (Long, Long) -> Unit = { _, _ -> }) = operation(cancellation) { locked(id) { artifact, partial, validator ->
    val op = currentOperation.get()!!
    val ready = File(root, "${artifact.id}.ready")
    if (ready.exists()) {
      verify(artifact, ready)
      progress(artifact.length, artifact.length)
      return@locked
    }
    val generation = if (client == null) generation() else null
    synchronized(op) {
      checkCancelled()
      op.generation = generation
    }
    // A full partial after a crash has no evidence of clean HTTP body termination.
    if (partial.length() >= artifact.length) {
      partial.delete()
      validator.delete()
    }
    var offset = partial.length()
    var etag = if (validator.isFile && validator.length() <= 1024) validator.readText() else ""
    if (offset > artifact.length || !strong(etag)) {
      partial.delete(); validator.delete(); offset = 0; etag = ""
    }
    var restarted = false
    while (true) {
      checkCancelled()
      val request = Request.Builder().url(artifact.url).header("Accept-Encoding", "identity")
      if (offset > 0) request.header("Range", "bytes=$offset-").header("If-Range", etag)
      try {
        val completed = execute(request.build(), generation, op).use { response ->
          val current = response.header("ETag") ?: ""
          if (response.code == 429 || response.code in 500..599) throw IOException("Temporary model server failure")
          if (offset > 0 && response.code !in listOf(200, 206, 416)) throw IOException("Model server rejected resume")
          if (offset > 0 && (response.code != 206 || current != etag ||
              response.header("Content-Range") != "bytes $offset-${artifact.length - 1}/${artifact.length}")) {
            if (restarted) throw IOException("Invalid resumed response")
            partial.delete(); validator.delete(); offset = 0; etag = ""; restarted = true
            return@use false
          }
          if (offset == 0L && response.code != 200) throw IOException("Unexpected response")
          if (response.header("Content-Encoding")?.let { it != "identity" } == true) throw IOException("Encoded response")
          val body = response.body ?: throw IOException("Missing response body")
          val declared = body.contentLength()
          if (declared != -1L && declared != artifact.length - offset) throw IOException("Wrong response length")
          if (strong(current)) validator.writeText(current) else validator.delete()
          FileOutputStream(partial, offset > 0).use { output -> copyBounded(body.byteStream(), output, artifact.length - offset) { bytes -> progress(offset + bytes, artifact.length) } }
          true
        }
        if (!completed) continue
        verify(artifact, partial)
        if (generation != null) checkRoute(generation)
        Networking.withPolicyLock {
          synchronized(op) {
            checkCancelled()
            if (generation != null) checkPolicy(generation)
            if (!partial.renameTo(ready)) throw IOException("Cannot publish verified artifact")
          }
        }
        validator.delete()
        return@locked
      } finally {
        Networking.withPolicyLock { op.call?.let { generation?.calls?.remove(it) }; op.call = null }
      }
    }
  } }

  private fun execute(initial: Request, generation: Policy?, op: Operation): Response {
    var request = initial
    repeat(6) { hop ->
      checkCancelled()
      if (generation != null) checkRoute(generation)
      val call = Networking.withPolicyLock {
        checkCancelled()
        if (generation != null) checkPolicy(generation)
        synchronized(op) {
          checkCancelled()
          (client ?: generation!!.artifactClient).newCall(request).also { op.call = it; generation?.calls?.add(it) }
        }
      }
      val response = call.execute()
      if (response.code !in listOf(301, 302, 303, 307, 308)) return response
      val target = response.header("Location")?.let { request.url.resolve(it) }
      response.close()
      Networking.withPolicyLock { generation?.calls?.remove(call); op.call = null }
      if (hop == 5 || target == null || target.scheme != "https" || target.port != 443 ||
          target.username.isNotEmpty() || target.password.isNotEmpty() ||
          target.host !in setOf("huggingface.co", "us.aws.cdn.hf.co")) {
        throw IOException("Untrusted model redirect")
      }
      val builder = Request.Builder().url(target).header("Accept-Encoding", "identity")
      initial.header("Range")?.let { builder.header("Range", it) }
      initial.header("If-Range")?.let { builder.header("If-Range", it) }
      request = builder.build()
    }
    throw IOException("Too many redirects")
  }

  /** Imports selected bytes; progress runs on the caller's thread and a failed import preserves the verified source. */
  fun importFile(id: String, uri: Uri, cancellation: CancellationSignal? = null, progress: (Long, Long) -> Unit = { _, _ -> }) = operation(cancellation) {
    if (!importSlot.tryAcquire()) throw IOException("Another import is active")
    val op = currentOperation.get()!!
    val signal = CancellationSignal()
    op.signal = signal
    var staging: File? = null
    var descriptor: ParcelFileDescriptor? = null
    try {
      val artifact = locked(id) { value, _, _ -> value }
      checkCancelled()
      val temp = File.createTempFile("model-import-", ".part", context.cacheDir)
      staging = temp
      descriptor = context.contentResolver.openFileDescriptor(uri, "r", signal) ?: throw IOException("Cannot open import")
      op.descriptor = descriptor
      checkCancelled()
      ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
        FileOutputStream(temp).use { copyBounded(input, it, artifact.length) { bytes -> progress(bytes, artifact.length) } }
      }
      verify(artifact, temp)
      locked(id) { _, partial, validator ->
        synchronized(op) {
          checkCancelled()
          if (!temp.renameTo(File(root, "${artifact.id}.ready"))) throw IOException("Cannot publish import")
        }
        partial.delete()
        validator.delete()
      }
    } finally {
      runCatching { descriptor?.close() }
      op.descriptor = null
      op.signal = null
      staging?.delete()
      importSlot.release()
    }
  }

  fun openVerified(id: String, cancellation: CancellationSignal? = null): ParcelFileDescriptor = operation(cancellation) { locked(id) { artifact, _, _ ->
    val ready = File(root, "${artifact.id}.ready")
    verify(artifact, ready)
    ParcelFileDescriptor.open(ready, ParcelFileDescriptor.MODE_READ_ONLY)
  } }

  /** Explicitly remove retained sources after authenticated acknowledgement or user cleanup. */
  fun cleanup(id: String) = locked(id) { artifact, partial, validator ->
    partial.delete(); validator.delete(); File(root, "${artifact.id}.import").delete(); File(root, "${artifact.id}.ready").delete(); Unit
  }

  private fun <T> locked(id: String, action: (ModelArtifact, File, File) -> T): T {
    check(enabled()) { "Model delivery is unavailable" }
    val artifact = catalog[id] ?: throw IllegalArgumentException("Unknown artifact")
    require(artifact.id == id && id.matches(Regex("[a-z0-9][a-z0-9._-]{0,127}")))
    require(artifact.length > 0 && artifact.length <= 8L * 1024 * 1024 * 1024)
    require(artifact.url.startsWith("https://") && artifact.sha256.matches(Regex("[0-9a-f]{64}")))
    if (!root.mkdirs() && !root.isDirectory) throw IOException("Cannot create model directory")
    synchronized(processLock) {
      RandomAccessFile(File(root, "$id.lock"), "rw").use { lock ->
        lock.channel.lock().use { return action(artifact, File(root, "$id.part"), File(root, "$id.etag")) }
      }
    }
  }

  private fun copyBounded(input: InputStream, output: FileOutputStream, limit: Long, progress: (Long) -> Unit) {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
      checkCancelled()
      val count = input.read(buffer)
      if (count < 0) break
      total += count
      if (total > limit) throw IOException("Artifact exceeds expected length")
      output.write(buffer, 0, count)
      progress(total)
    }
    output.fd.sync()
    if (total != limit) throw IOException("Artifact truncated")
  }

  private fun verify(artifact: ModelArtifact, file: File) {
    if (file.length() != artifact.length) throw IOException("Wrong artifact length")
    val digest = MessageDigest.getInstance("SHA-256")
    FileInputStream(file).use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        checkCancelled()
        val n = input.read(buffer)
        if (n < 0) break
        digest.update(buffer, 0, n)
      }
    }
    if (digest.digest().joinToString("") { "%02x".format(it) } != artifact.sha256) throw IOException("Wrong artifact digest")
  }

  private fun checkCancelled() { if (currentOperation.get()?.cancelled?.get() == true) throw IOException("Model delivery cancelled") }
  private fun strong(value: String) = value.length >= 2 && value.startsWith('"') && value.endsWith('"') &&
    value.substring(1, value.length - 1).all { it.code in 0x21..0x7e && it != '"' }
}
