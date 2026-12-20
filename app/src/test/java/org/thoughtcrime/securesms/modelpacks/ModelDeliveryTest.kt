package org.thoughtcrime.securesms.modelpacks

import android.app.Application
import android.content.Context
import android.content.ContentResolver
import android.net.ConnectivityManager
import android.net.ProxyInfo
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import android.net.Uri
import org.thoughtcrime.securesms.net.Networking
import org.thoughtcrime.securesms.net.SocksProxy
import org.thoughtcrime.securesms.net.SequentialDns
import okhttp3.Dns
import androidx.test.core.app.ApplicationProvider
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.MediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.URI
import java.net.ServerSocket
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class ModelDeliveryTest {
  private val context: Application = ApplicationProvider.getApplicationContext()
  private val data = "fixture bytes".toByteArray()
  private val hash = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
  private val artifact = ModelArtifact("fixture-v1", "https://huggingface.co/fixture", data.size.toLong(), hash)
  private val root get() = File(context.noBackupFilesDir, "model-delivery")

  @Before fun setup() { root.deleteRecursively() }
  private fun delivery(interceptor: Interceptor): ModelDelivery {
    val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).addInterceptor(interceptor).build()
    return ModelDelivery(context, mapOf(artifact.id to artifact), client) { true }
  }
  private fun response(chain: Interceptor.Chain, code: Int, bytes: ByteArray, vararg headers: Pair<String, String>): Response {
    val builder = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("fixture").body(bytes.toResponseBody())
    headers.forEach { builder.header(it.first, it.second) }
    return builder.build()
  }
  @Test fun `resumes a persisted partial with matching validator in a new instance`() {
    root.mkdirs()
    File(root, "fixture-v1.part").writeBytes(data.copyOfRange(0, 4))
    File(root, "fixture-v1.etag").writeText("\"v1\"")
    var calls = 0
    val progress = mutableListOf<Pair<Long, Long>>()
    delivery(Interceptor { chain ->
      calls++
      assertEquals("bytes=4-", chain.request().header("Range"))
      assertEquals("\"v1\"", chain.request().header("If-Range"))
      response(chain, 206, data.copyOfRange(4, data.size), "ETag" to "\"v1\"", "Content-Range" to "bytes 4-${data.size - 1}/${data.size}")
    }).download(artifact.id) { bytes, total -> progress.add(bytes to total) }
    assertEquals(1, calls)
    assertEquals(data.size.toLong() to data.size.toLong(), progress.last())
    assertTrue(progress.all { (bytes, total) -> bytes in 5..total && total == data.size.toLong() })
    assertArrayEquals(data, File(root, "fixture-v1.ready").readBytes())
  }
  @Test fun `changed representation restarts from zero`() {
    root.mkdirs()
    File(root, "fixture-v1.part").writeBytes(data.copyOfRange(0, 4))
    File(root, "fixture-v1.etag").writeText("\"old\"")
    var calls = 0
    delivery(Interceptor { chain ->
      calls++
      if (calls == 1) response(chain, 200, data, "ETag" to "\"new\"")
      else {
        assertNull(chain.request().header("Range"))
        response(chain, 200, data, "ETag" to "\"new\"")
      }
    }).download(artifact.id)
    assertEquals(2, calls)
    assertArrayEquals(data, File(root, "fixture-v1.ready").readBytes())
  }
  @Test fun `corrupt artifact never produces a descriptor`() {
    val delivery = delivery(Interceptor { chain -> response(chain, 200, ByteArray(data.size)) })
    assertThrows(IOException::class.java) { delivery.download(artifact.id) }
    assertThrows(IOException::class.java) { delivery.openVerified(artifact.id) }
  }
  @Test fun `redirect rejects untrusted host`() {
    val delivery = delivery(Interceptor { chain -> response(chain, 302, ByteArray(0), "Location" to "https://evil.example/file") })
    assertThrows(IOException::class.java) { delivery.download(artifact.id) }
  }
  @Test fun `redirect preserves configured client and range`() {
    root.mkdirs()
    File(root, "fixture-v1.part").writeBytes(data.copyOfRange(0, 4))
    File(root, "fixture-v1.etag").writeText("\"v1\"")
    var calls = 0
    delivery(Interceptor { chain ->
      calls++
      if (calls == 1) response(chain, 302, ByteArray(0), "Location" to "https://us.aws.cdn.hf.co/file")
      else {
        assertEquals("us.aws.cdn.hf.co", chain.request().url.host)
        assertEquals("bytes=4-", chain.request().header("Range"))
        response(chain, 206, data.copyOfRange(4, data.size), "ETag" to "\"v1\"", "Content-Range" to "bytes 4-${data.size - 1}/${data.size}")
      }
    }).download(artifact.id)
    assertEquals(2, calls)
  }
  @Test fun `offline import verifies and opens readonly descriptor`() {
    root.mkdirs()
    val source = File(context.cacheDir, "model-import-fixture")
    source.writeBytes(data)
    try {
      val delivery = delivery(Interceptor { throw AssertionError("Import must not use network") })
      delivery.importFile(artifact.id, Uri.fromFile(source))
      delivery.openVerified(artifact.id).use { descriptor ->
        assertArrayEquals(data, android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).readBytes())
      }
    } finally { source.delete() }
  }
  @Test fun `cancellation aborts transfer without publishing`() {
    lateinit var subject: ModelDelivery
    subject = delivery(Interceptor { chain ->
      subject.cancel()
      response(chain, 200, data, "ETag" to "\"v1\"")
    })
    assertThrows(IOException::class.java) { subject.download(artifact.id) }
    assertThrows(IOException::class.java) { subject.openVerified(artifact.id) }
  }
  @Test fun `a previously cancelled signal prevents starting a transfer`() {
    val signal = CancellationSignal().apply { cancel() }
    val subject = delivery(Interceptor { throw AssertionError("Cancelled transfer must not start") })
    assertThrows(IOException::class.java) { subject.download(artifact.id, signal) }
    assertFalse(File(root, "fixture-v1.ready").exists())
  }
  @Test fun `shared signal is rejected across instances without losing cancellation`() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val signal = CancellationSignal()
    val first = delivery(Interceptor { chain ->
      entered.countDown()
      release.await()
      response(chain, 200, data)
    })
    val second = delivery(Interceptor { throw AssertionError("Rejected operation must not start") })
    val result = AtomicReference<Throwable?>()
    val worker = thread { try { first.download(artifact.id, signal) } catch (error: Throwable) { result.set(error) } }
    try {
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      assertThrows(IOException::class.java) { second.download(artifact.id, signal) }
      signal.cancel()
    } finally { release.countDown(); worker.join(10000) }
    assertFalse(worker.isAlive)
    assertTrue(result.get() is IOException)
    assertFalse(File(root, "fixture-v1.ready").exists())
  }

  @Test fun `instance cancellation reaches operation while listener installation is blocked`() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val signal = mockk<CancellationSignal>(relaxed = true)
    every { signal.setOnCancelListener(any()) } answers { entered.countDown(); release.await(); Unit }
    val subject = delivery(Interceptor { throw AssertionError("Cancelled operation must not start") })
    val result = AtomicReference<Throwable?>()
    val cancelResult = AtomicReference<Throwable?>()
    val cancelled = CountDownLatch(1)
    val worker = thread(isDaemon = true) { try { subject.download(artifact.id, signal) } catch (error: Throwable) { result.set(error) } }
    var canceller: Thread? = null
    try {
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      canceller = thread(isDaemon = true) {
        try { subject.cancel() } catch (error: Throwable) { cancelResult.set(error) } finally { cancelled.countDown() }
      }
      assertTrue("Cancellation must finish while listener installation is blocked", cancelled.await(10, TimeUnit.SECONDS))
      assertNull(cancelResult.get())
    } finally {
      release.countDown()
      canceller?.join(10000)
      worker.join(10000)
    }
    assertFalse(canceller?.isAlive == true)
    assertFalse(worker.isAlive)
    assertTrue(result.get() is IOException)
    assertFalse(File(root, "fixture-v1.ready").exists())
  }

  @Test fun `listener installation failure releases the signal for later use`() {
    val signal = mockk<CancellationSignal>(relaxed = true)
    every { signal.setOnCancelListener(any()) } throws IllegalStateException("listener failure")
    val subject = delivery(Interceptor { chain -> response(chain, 200, data) })
    assertThrows(IllegalStateException::class.java) { subject.download(artifact.id, signal) }
    every { signal.setOnCancelListener(any()) } answers { Unit }
    subject.download(artifact.id, signal)
    assertArrayEquals(data, File(root, "fixture-v1.ready").readBytes())
  }

  @Test fun `nested operation restores outer cancellation before publication`() {
    root.mkdirs()
    val nested = artifact.copy(id = "nested-v1")
    File(root, "nested-v1.ready").writeBytes(data)
    val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain -> response(chain, 200, data) }).build()
    val subject = ModelDelivery(context, mapOf(artifact.id to artifact, nested.id to nested), client) { true }
    val signal = CancellationSignal()
    assertThrows(IOException::class.java) {
      subject.download(artifact.id, signal) { _, _ ->
        subject.openVerified(nested.id).close()
        signal.cancel()
      }
    }
    assertFalse(File(root, "fixture-v1.ready").exists())
  }
  @Test fun `explicit cleanup removes retained artifact`() {
    val subject = delivery(Interceptor { chain -> response(chain, 200, data) })
    subject.download(artifact.id)
    assertTrue(File(root, "fixture-v1.ready").exists())
    subject.cleanup(artifact.id)
    assertFalse(File(root, "fixture-v1.ready").exists())
  }
  @Test fun `temporary server failure retains checkpoint`() {
    root.mkdirs()
    val partial = File(root, "fixture-v1.part")
    partial.writeBytes(data.copyOfRange(0, 4))
    File(root, "fixture-v1.etag").writeText("\"v1\"")
    val subject = delivery(Interceptor { chain -> response(chain, 503, ByteArray(0)) })
    assertThrows(IOException::class.java) { subject.download(artifact.id) }
    assertArrayEquals(data.copyOfRange(0, 4), partial.readBytes())
    assertEquals("\"v1\"", File(root, "fixture-v1.etag").readText())
  }
  @Test fun `complete partial is never handed off without a clean response`() {
    root.mkdirs()
    File(root, "fixture-v1.part").writeBytes(data)
    val subject = delivery(Interceptor { throw IOException("offline") })
    assertThrows(IOException::class.java) { subject.openVerified(artifact.id) }
  }
  @Test fun `production client uses proxy socket and selector without automatic redirects`() {
    val previous = Networking.isEnabled
    val previousProxy = Networking.socksProxy
    try {
      Networking.isEnabled = true
      Networking.socksProxy = SocksProxy("127.0.0.1", 1080)
      val client = ModelDelivery.networkClient()
      assertNotNull(client.socketFactory)
      assertNotNull(client.proxySelector)
      assertFalse(client.followRedirects)
      assertFalse(client.followSslRedirects)
    } finally { Networking.socksProxy = previousProxy; Networking.isEnabled = previous }
  }
  @Test fun `invalid content range causes a clean restart`() {
    root.mkdirs()
    File(root, "fixture-v1.part").writeBytes(data.copyOfRange(0, 4))
    File(root, "fixture-v1.etag").writeText("\"v1\"")
    var calls = 0
    delivery(Interceptor { chain ->
      calls++
      if (calls == 1) response(chain, 206, data.copyOfRange(4, data.size), "ETag" to "\"v1\"", "Content-Range" to "bytes 0-${data.size - 1}/${data.size}")
      else response(chain, 200, data)
    }).download(artifact.id)
    assertEquals(2, calls)
    assertArrayEquals(data, File(root, "fixture-v1.ready").readBytes())
  }

  @Test fun `production client fails closed when networking is disabled`() {
    val previous = Networking.isEnabled
    try {
      Networking.isEnabled = false
      assertThrows(IOException::class.java) { ModelDelivery.networkClient() }
    } finally { Networking.isEnabled = previous }
  }
  @Test fun `invalid configured proxy cannot fall back to a direct socket`() {
    val previousEnabled = Networking.isEnabled
    val previousProxy = Networking.socksProxy
    try {
      Networking.isEnabled = true
      Networking.socksProxy = SocksProxy()
      assertThrows(IOException::class.java) { ModelDelivery.networkClient() }
    } finally {
      Networking.socksProxy = previousProxy
      Networking.isEnabled = previousEnabled
    }
  }

  @Test fun `direct route is available without SOCKS`() {
    val previousEnabled = Networking.isEnabled
    val previousProxy = Networking.socksProxy
    try {
      Networking.isEnabled = true
      Networking.socksProxy = null
      assertNotNull(ModelDelivery.networkClient())
    } finally {
      Networking.socksProxy = previousProxy
      Networking.isEnabled = previousEnabled
    }
  }
  @Test fun `policy transition cancels a call while its response body is being read`() {
    val previousEnabled = Networking.isEnabled
    val previousProxy = Networking.socksProxy
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    val observedCall = AtomicReference<okhttp3.Call>()
    val result = AtomicReference<Throwable>()
    var worker: Thread? = null
    try {
      Networking.socksProxy = SocksProxy("127.0.0.1", 1080)
      Networking.isEnabled = true
      val original = ModelDelivery.networkClient()
      val policyField = ModelDelivery::class.java.getDeclaredField("policy").apply { isAccessible = true }
      val policy = policyField.get(null)
      val artifactField = policy.javaClass.getDeclaredField("artifactClient").apply { isAccessible = true }
      val fixture = original.newBuilder().addInterceptor { chain ->
        observedCall.set(chain.call())
        val body = object : ResponseBody() {
          override fun contentType(): MediaType? = null
          override fun contentLength(): Long = data.size.toLong()
          override fun source(): BufferedSource = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
              started.countDown()
              if (!release.await(5, TimeUnit.SECONDS)) throw IOException("fixture timeout")
              if (chain.call().isCanceled()) throw IOException("cancelled")
              sink.write(data)
              return data.size.toLong()
            }
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() { }
          }.buffer()
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture").body(body).build()
      }.build()
      artifactField.set(policy, fixture)
      val subject = ModelDelivery(context, mapOf(artifact.id to artifact), null) { true }
      worker = thread { try { subject.download(artifact.id) } catch (error: Throwable) { result.set(error) } }
      assertTrue(started.await(5, TimeUnit.SECONDS))
      Networking.socksProxy = SocksProxy()
      assertTrue(observedCall.get().isCanceled())
      release.countDown()
      worker.join(5000)
      assertFalse(worker.isAlive)
      assertTrue(result.get() is IOException)
      assertFalse(File(root, "fixture-v1.ready").exists())
    } finally {
      release.countDown()
      worker?.join(5000)
      Networking.socksProxy = previousProxy
      Networking.isEnabled = previousEnabled
    }
  }
  @Test fun `blocked provider does not hold delivery lock or lose cancellation`() {
    val providerEntered = CountDownLatch(1)
    val providerRelease = CountDownLatch(1)
    val result = AtomicReference<Throwable>()
    val resolver = mockk<ContentResolver>()
    val fakeContext = mockk<Context>()
    val source = File(context.cacheDir, "blocked-provider-fixture")
    source.writeBytes(data)
    every { fakeContext.noBackupFilesDir } returns context.noBackupFilesDir
    every { fakeContext.cacheDir } returns context.cacheDir
    every { fakeContext.contentResolver } returns resolver
    val uri = Uri.parse("content://fixture/model")
    every { resolver.openFileDescriptor(uri, "r", any<CancellationSignal>()) } answers {
      providerEntered.countDown()
      if (!providerRelease.await(5, TimeUnit.SECONDS)) throw IOException("fixture timeout")
      ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
    }
    val subject = ModelDelivery(fakeContext, mapOf(artifact.id to artifact), OkHttpClient()) { true }
    val worker = thread { try { subject.importFile(artifact.id, uri) } catch (error: Throwable) { result.set(error) } }
    val executor = Executors.newSingleThreadExecutor()
    try {
      assertTrue(providerEntered.await(5, TimeUnit.SECONDS))
      subject.cancel()
      val concurrent = executor.submit<Boolean> {
        try { subject.openVerified(artifact.id); false } catch (_: IOException) { true }
      }
      assertTrue(concurrent.get(2, TimeUnit.SECONDS))
      providerRelease.countDown()
      worker.join(5000)
      assertFalse(worker.isAlive)
      assertTrue(result.get() is IOException)
      assertFalse(File(root, "fixture-v1.ready").exists())
    } finally {
      providerRelease.countDown()
      worker.join(5000)
      executor.shutdownNow()
      source.delete()
    }
  }

  @Test fun `policy transition between redirect hops prevents another request`() {
    val previousEnabled = Networking.isEnabled
    val previousProxy = Networking.socksProxy
    try {
      Networking.socksProxy = SocksProxy("127.0.0.1", 1080)
      Networking.isEnabled = true
      val original = ModelDelivery.networkClient()
      val policy = ModelDelivery::class.java.getDeclaredField("policy").apply { isAccessible = true }.get(null)
      val field = policy.javaClass.getDeclaredField("artifactClient").apply { isAccessible = true }
      var calls = 0
      field.set(policy, original.newBuilder().addInterceptor { chain ->
        calls++
        val stream = object : Source {
          override fun read(sink: Buffer, byteCount: Long): Long = -1
          override fun timeout(): Timeout = Timeout.NONE
          override fun close() { Networking.socksProxy = SocksProxy() }
        }.buffer()
        val body = object : ResponseBody() {
          override fun contentType(): MediaType? = null
          override fun contentLength(): Long = 0
          override fun source(): BufferedSource = stream
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302).message("fixture")
          .header("Location", "https://us.aws.cdn.hf.co/file").body(body).build()
      }.build())
      val subject = ModelDelivery(context, mapOf(artifact.id to artifact), null) { true }
      assertThrows(IOException::class.java) { subject.download(artifact.id) }
      assertEquals(1, calls)
      assertFalse(File(root, "fixture-v1.ready").exists())
    } finally {
      Networking.socksProxy = previousProxy
      Networking.isEnabled = previousEnabled
    }
  }
  @Test fun `policy transition after final byte prevents publication`() {
    val previousEnabled = Networking.isEnabled
    val previousProxy = Networking.socksProxy
    val closed = AtomicBoolean(false)
    try {
      Networking.socksProxy = SocksProxy("127.0.0.1", 1080)
      Networking.isEnabled = true
      val original = ModelDelivery.networkClient()
      val policy = ModelDelivery::class.java.getDeclaredField("policy").apply { isAccessible = true }.get(null)
      val field = policy.javaClass.getDeclaredField("artifactClient").apply { isAccessible = true }
      field.set(policy, original.newBuilder().addInterceptor { chain ->
        val body = object : ResponseBody() {
          override fun contentType(): MediaType? = null
          override fun contentLength(): Long = data.size.toLong()
          private val stream: BufferedSource = object : Source {
            var sent = false
            override fun read(sink: Buffer, byteCount: Long): Long {
              if (!sent) { sent = true; sink.write(data); return data.size.toLong() }
              Networking.socksProxy = SocksProxy()
              return -1
            }
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() { closed.set(true) }
          }.buffer()
          override fun source(): BufferedSource = stream
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture").body(body).build()
      }.build())
      val subject = ModelDelivery(context, mapOf(artifact.id to artifact), null) { true }
      assertThrows(IOException::class.java) { subject.download(artifact.id) }
      assertFalse(File(root, "fixture-v1.ready").exists())
      assertTrue(closed.get())
      assertArrayEquals(data, File(root, "fixture-v1.part").readBytes())
    } finally {
      Networking.socksProxy = previousProxy
      Networking.isEnabled = previousEnabled
    }
  }

  @Test fun `changed system proxy rejects requests from the old generation`() {
    val previousSelector = ProxySelector.getDefault()
    val previousEnabled = Networking.isEnabled
    val previousProxy = Networking.socksProxy
    var route: Proxy = Proxy.NO_PROXY
    val selector = object : ProxySelector() {
      override fun select(uri: URI?): List<Proxy> = listOf(route)
      override fun connectFailed(uri: URI?, address: SocketAddress?, error: IOException?) = Unit
    }
    try {
      ProxySelector.setDefault(selector)
      Networking.socksProxy = null
      Networking.isEnabled = true
      Networking.invalidateNetworkPolicy()
      val oldClient = ModelDelivery.networkClient()
      route = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9999))
      assertThrows(IOException::class.java) {
        oldClient.newCall(Request.Builder().url("https://huggingface.co/fixture").build()).execute()
      }
      assertEquals(route, ModelDelivery.networkClient().proxySelector.select(URI("https://huggingface.co")).first())
    } finally {
      ProxySelector.setDefault(previousSelector)
      Networking.socksProxy = previousProxy
      Networking.isEnabled = previousEnabled
      Networking.invalidateNetworkPolicy()
    }
  }

  @Test fun `invalid non ASCII validator discards checkpoint and restarts`() {
    root.mkdirs()
    File(root, "fixture-v1.part").writeBytes(data.copyOfRange(0, 4))
    File(root, "fixture-v1.etag").writeText("\"vÄ\"")
    var calls = 0
    delivery(Interceptor { chain ->
      calls++
      assertNull(chain.request().header("Range"))
      assertNull(chain.request().header("If-Range"))
      response(chain, 200, data)
    }).download(artifact.id)
    assertEquals(1, calls)
    assertArrayEquals(data, File(root, "fixture-v1.ready").readBytes())
  }
  @Test fun `verified source can be reused with networking disabled`() {
    val previousEnabled = Networking.isEnabled
    root.mkdirs()
    File(root, "fixture-v1.ready").writeBytes(data)
    try {
      Networking.isEnabled = false
      ModelDelivery(context, mapOf(artifact.id to artifact), null) { true }.download(artifact.id)
      assertArrayEquals(data, File(root, "fixture-v1.ready").readBytes())
    } finally { Networking.isEnabled = previousEnabled }
  }
  @Test fun `configured system proxy must match selected endpoint`() {
    val previousEnabled = Networking.isEnabled
    val previousProxy = Networking.socksProxy
    val previousSelector = ProxySelector.getDefault()
    val contextField = ModelDelivery::class.java.getDeclaredField("appContext").apply { isAccessible = true }
    val previousContext = contextField.get(null)
    val fakeContext = mockk<Context>()
    val manager = mockk<ConnectivityManager>()
    val info = mockk<ProxyInfo>()
    every { fakeContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns manager
    every { manager.defaultProxy } returns info
    every { info.pacFileUrl } returns Uri.EMPTY
    every { info.host } returns "proxy.example"
    every { info.port } returns 8080
    val selector = object : ProxySelector() {
      override fun select(uri: URI?): List<Proxy> = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("stale.example", 8080)))
      override fun connectFailed(uri: URI?, address: SocketAddress?, error: IOException?) = Unit
    }
    try {
      contextField.set(null, fakeContext)
      ProxySelector.setDefault(selector)
      Networking.socksProxy = null
      Networking.isEnabled = true
      Networking.invalidateNetworkPolicy()
      assertThrows(IOException::class.java) { ModelDelivery.networkClient() }
    } finally {
      contextField.set(null, previousContext)
      ProxySelector.setDefault(previousSelector)
      Networking.socksProxy = previousProxy
      Networking.isEnabled = previousEnabled
      Networking.invalidateNetworkPolicy()
    }
  }

  @Test fun `PAC configuration fails closed`() {
    val previousEnabled = Networking.isEnabled
    val previousProxy = Networking.socksProxy
    val field = ModelDelivery::class.java.getDeclaredField("appContext").apply { isAccessible = true }
    val previousContext = field.get(null)
    val fakeContext = mockk<Context>()
    val manager = mockk<ConnectivityManager>()
    val info = mockk<ProxyInfo>()
    every { fakeContext.getSystemService(Context.CONNECTIVITY_SERVICE) } returns manager
    every { manager.defaultProxy } returns info
    every { info.pacFileUrl } returns Uri.parse("https://proxy.example/proxy.pac")
    try {
      field.set(null, fakeContext)
      Networking.socksProxy = null
      Networking.isEnabled = true
      Networking.invalidateNetworkPolicy()
      assertThrows(IOException::class.java) { ModelDelivery.networkClient() }
    } finally {
      field.set(null, previousContext)
      Networking.socksProxy = previousProxy
      Networking.isEnabled = previousEnabled
      Networking.invalidateNetworkPolicy()
    }
  }
  @Test fun `direct connections prefer system DNS`() {
    val previousEnabled = Networking.isEnabled
    val previousProxy = Networking.socksProxy
    val previousSelector = ProxySelector.getDefault()
    val selector = object : ProxySelector() {
      override fun select(uri: URI?): List<Proxy> = listOf(Proxy.NO_PROXY)
      override fun connectFailed(uri: URI?, address: SocketAddress?, error: IOException?) = Unit
    }
    try {
      ProxySelector.setDefault(selector)
      Networking.socksProxy = null
      Networking.isEnabled = true
      Networking.invalidateNetworkPolicy()
      val dns = ModelDelivery.networkClient().dns as SequentialDns
      val field = SequentialDns::class.java.getDeclaredField("dnsList").apply { isAccessible = true }
      assertSame(Dns.SYSTEM, (field.get(dns) as List<*>).first())
    } finally {
      ProxySelector.setDefault(previousSelector)
      Networking.socksProxy = previousProxy
      Networking.isEnabled = previousEnabled
      Networking.invalidateNetworkPolicy()
    }
  }

}
