/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.ProtocolException
import java.net.Socket
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * OkHttp assembles (and optionally inflates) a whole WebSocket message before its
 * listener runs. Whistle only emits complete binary messages and control frames.
 * Limit their declarations before OkHttp sees them. OkHttp owns the HTTP upgrade,
 * handshake validation, masking, control protocol and all frame encoding.
 */
internal class BarkupFrameLimit(private val source: InputStream) : InputStream() {
  private var upgrade = true
  private var newline = false
  private var carriageReturn = false
  private var headers = 0
  private var remaining = 0
  private val header = ByteArray(4)
  private var cursor = 0
  private var end = 0

  private fun next(): Int = source.read().also { if (it < 0) throw EOFException() }

  private fun startFrame() {
    val type = next()
    val size = next()
    if ((type != 0x82 && type !in 0x88..0x8a) || size > 126 || (size == 126 && type != 0x82)) {
      throw ProtocolException("Unsupported Barkup WebSocket frame")
    }
    header[0] = type.toByte()
    header[1] = size.toByte()
    cursor = 0
    end = 2
    remaining = size
    if (size == 126) {
      val high = next()
      val low = next()
      remaining = high * 256 + low
      if (remaining !in 126..32768) throw ProtocolException("Invalid Barkup frame length")
      header[2] = high.toByte()
      header[3] = low.toByte()
      end = 4
    }
    if (type == 0x82 && remaining == 0) throw ProtocolException("Empty Barkup frame")
  }

  override fun read(): Int {
    val one = ByteArray(1)
    return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
  }

  override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
    if (length == 0) return 0
    if (upgrade) {
      if (++headers > 65536) throw ProtocolException("Oversized WebSocket upgrade")
      val b = next()
      bytes[offset] = b.toByte()
      // OkHttp accepts LF as well as CRLF. Count consecutive logical newlines.
      if (carriageReturn && b != 10) throw ProtocolException("Invalid WebSocket upgrade")
      carriageReturn = b == 13
      if (!carriageReturn) {
        if (newline && b == 10) upgrade = false
        newline = b == 10
      }
      return 1
    }
    if (cursor == end && remaining == 0) startFrame()
    if (cursor < end) {
      val count = minOf(length, end - cursor)
      header.copyInto(bytes, offset, cursor, cursor + count)
      cursor += count
      return count
    }
    return source.read(bytes, offset, minOf(length, remaining)).also {
      if (it < 0) throw EOFException()
      remaining -= it
    }
  }

  override fun close() = source.close()
}

/** Preserve the application's trusted TLS implementation, wrapping only WSS reads. */
internal class BarkupOuterTls(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
  override fun getDefaultCipherSuites() = delegate.defaultCipherSuites
  override fun getSupportedCipherSuites() = delegate.supportedCipherSuites
  override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket =
    BoundedSocket(delegate.createSocket(socket, host, port, autoClose) as SSLSocket)
  override fun createSocket(host: String, port: Int): Socket = throw UnsupportedOperationException()
  override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
  override fun createSocket(host: InetAddress, port: Int): Socket = throw UnsupportedOperationException()
  override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()

  private class BoundedSocket(private val tls: SSLSocket) : SSLSocket() {
    private val input by lazy { BarkupFrameLimit(tls.inputStream.buffered()) }
    override fun getInputStream() = input
    override fun getOutputStream() = tls.outputStream
    override fun close() = tls.close()
    override fun isClosed() = tls.isClosed
    override fun isConnected() = tls.isConnected
    override fun getInetAddress() = tls.inetAddress
    override fun getPort() = tls.port
    override fun getRemoteSocketAddress() = tls.remoteSocketAddress
    override fun getSoTimeout() = tls.soTimeout
    override fun setSoTimeout(timeout: Int) { tls.soTimeout = timeout }
    override fun getSupportedCipherSuites() = tls.supportedCipherSuites
    override fun getEnabledCipherSuites() = tls.enabledCipherSuites
    override fun setEnabledCipherSuites(suites: Array<out String>) { tls.enabledCipherSuites = suites }
    override fun getSupportedProtocols() = tls.supportedProtocols
    override fun getEnabledProtocols() = tls.enabledProtocols
    override fun setEnabledProtocols(protocols: Array<out String>) { tls.enabledProtocols = protocols }
    override fun getSession() = tls.session
    override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener) = tls.addHandshakeCompletedListener(listener)
    override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener) = tls.removeHandshakeCompletedListener(listener)
    override fun startHandshake() = tls.startHandshake()
    override fun setUseClientMode(mode: Boolean) { tls.useClientMode = mode }
    override fun getUseClientMode() = tls.useClientMode
    override fun setNeedClientAuth(need: Boolean) { tls.needClientAuth = need }
    override fun getNeedClientAuth() = tls.needClientAuth
    override fun setWantClientAuth(want: Boolean) { tls.wantClientAuth = want }
    override fun getWantClientAuth() = tls.wantClientAuth
    override fun setEnableSessionCreation(flag: Boolean) { tls.enableSessionCreation = flag }
    override fun getEnableSessionCreation() = tls.enableSessionCreation
  }
}
