/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import okio.Pipe
import okio.buffer
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/** Only the outer WebSocket uses the public host. The inner HTTP client still
 * authenticates the scanned computer before sending the first request byte. */
internal class BarkupTunnel(base: OkHttpClient, origin: HttpUrl, generation: Long) : SocketFactory() {
  private val owner = BarkupNetworkPolicy.SocketOwner(generation)
  private val request = Request.Builder().url(origin.newBuilder().encodedPath("/.well-known/collie-barkup/v1").build()).build()
  private val outer = base.newBuilder()
    .sslSocketFactory(BarkupOuterTls(base.sslSocketFactory), requireNotNull(base.x509TrustManager))
    .authenticator(Authenticator.NONE)
    .proxyAuthenticator(Authenticator.NONE)
    .cookieJar(CookieJar.NO_COOKIES)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .minWebSocketMessageToCompress(Long.MAX_VALUE)
    .build()

  fun cancel() = owner.cancel()

  override fun createSocket(): Socket = TunnelSocket()
  override fun createSocket(host: String, port: Int): Socket = throw UnsupportedOperationException()
  override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
  override fun createSocket(host: InetAddress, port: Int): Socket = throw UnsupportedOperationException()
  override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()

  private inner class TunnelSocket : Socket() {
    private val ready = CountDownLatch(1)
    private val listener = BarkupTunnelInput(ready, ::close)
    @Volatile private var ws: WebSocket? = null
    @Volatile private var remote: InetSocketAddress? = null
    @Volatile private var timeout = 0

    private val output = object : OutputStream() {
      override fun write(b: Int) = write(byteArrayOf(b.toByte()))
      override fun write(b: ByteArray, off: Int, len: Int) {
        val socket = ws ?: throw IOException("Tunnel closed")
        var sent = 0
        while (sent < len) {
          val count = minOf(len - sent, 32768)
          // OkHttp's asynchronous send queue otherwise grows to 16 MiB and closes.
          while (socket.queueSize() > 256 * 1024) {
            if (isClosed) throw IOException("Tunnel closed")
            try {
              Thread.sleep(5)
            } catch (_: InterruptedException) {
              Thread.currentThread().interrupt()
              throw IOException("Tunnel interrupted")
            }
          }
          if (!socket.send(b.toByteString(off + sent, count))) throw IOException("Tunnel write failed")
          sent += count
        }
      }
    }

    override fun connect(endpoint: SocketAddress, timeout: Int) {
      // Retain registration through close, including while idle in the private pool.
      BarkupNetworkPolicy.beginConnect(this, owner)
      try {
        synchronized(this) {
          if (isClosed) throw IOException("Tunnel closed")
          ws = outer.newWebSocket(request, listener)
        }
        if (!ready.await(timeout.toLong(), TimeUnit.MILLISECONDS)) throw SocketTimeoutException("Tunnel unavailable")
        if (isClosed) throw IOException("Tunnel unavailable")
        remote = endpoint as InetSocketAddress
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IOException("Tunnel interrupted")
      } finally {
        if (remote == null) close()
      }
    }

    override fun isConnected() = remote != null
    override fun getRemoteSocketAddress() = remote
    override fun getInetAddress() = remote?.address
    override fun getPort() = remote?.port ?: 0
    override fun getInputStream() = listener.input
    override fun getOutputStream() = output
    override fun getSoTimeout() = timeout
    override fun setSoTimeout(value: Int) {
      timeout = value
      listener.setTimeout(value)
    }

    override fun close() {
      synchronized(this) {
        if (isClosed) return
        super.close()
        ready.countDown()
        listener.cancel()
        ws?.cancel()
      }
      BarkupNetworkPolicy.forgetSocket(this)
    }
  }
}

/** Remote EOF drains complete TLS records. Local cancellation discards them immediately. */
internal class BarkupTunnelInput(private val ready: CountDownLatch, private val abort: () -> Unit) : WebSocketListener() {
  private val incoming = Pipe(256 * 1024L)
  val input = incoming.source.buffer().inputStream()
  @Volatile private var draining = false

  fun setTimeout(value: Int) {
    incoming.source.timeout().timeout(value.toLong(), TimeUnit.MILLISECONDS)
  }

  fun cancel() = incoming.cancel()

  override fun onOpen(webSocket: WebSocket, response: Response) = ready.countDown()
  override fun onMessage(webSocket: WebSocket, text: String) = abort()
  override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
    if (bytes.size !in 1..32768) return abort()
    try {
      incoming.sink.write(Buffer().write(bytes), bytes.size.toLong())
    } catch (_: IOException) {
      abort()
    }
  }

  override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
    draining = true
    incoming.sink.close()
    webSocket.close(1000, null)
  }

  override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
    if (!draining) abort()
  }
}
