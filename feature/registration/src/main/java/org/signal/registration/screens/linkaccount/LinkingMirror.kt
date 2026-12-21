/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.signal.registration.screens.linkaccount

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** The scanned pin is the sole trust anchor for this one connection. Never log the scan. */
internal class LinkingMirror private constructor(
  val address: InetSocketAddress,
  private val pin: String,
  private val token: String
) {
  companion object {
    private val format = Regex("""collie-mirror://v1\?host=([0-9.]{7,15})&port=([1-9][0-9]{0,4})&pin=([0-9a-f]{64})&token=([0-9a-f]{64})""")

    fun parse(scan: String): LinkingMirror? {
      val (host, port, pin, token) = format.matchEntire(scan)?.destructured ?: return null
      val octets = host.split('.')
      if (octets.size != 4 || port.toInt() > 65535) return null
      val bytes = octets.map {
        val n = it.toIntOrNull() ?: return null
        if (n !in 0..255 || n.toString() != it) return null
        n.toByte()
      }.toByteArray()
      val ip = InetAddress.getByAddress(bytes)
      if (!ip.isSiteLocalAddress) return null
      return LinkingMirror(InetSocketAddress(ip, port.toInt()), pin, token)
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    fun matchCode(url: String) = digest(url.toByteArray()).take(8)
  }

  private val trust = object : X509TrustManager {
    override fun getAcceptedIssuers() = emptyArray<X509Certificate>()

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
      throw CertificateException()
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
      if (chain.isEmpty() || digest(chain.first().encoded) != pin) throw CertificateException()
    }
  }

  suspend fun send(url: String): Boolean = withContext(Dispatchers.IO) {
    if (!url.startsWith("sgnl://linkdevice?") || url.any { it.code !in 33..126 }) return@withContext false
    try {
      val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
      Socket(Proxy.NO_PROXY).use { socket ->
        socket.connect(address, 5000)
        (context.socketFactory.createSocket(socket, address.address.hostAddress, address.port, true) as SSLSocket).use { tls ->
          tls.soTimeout = 5000
          tls.startHandshake()
          currentCoroutineContext().ensureActive()
          tls.outputStream.apply {
            write("$token\n$url\n".toByteArray(Charsets.US_ASCII))
            flush()
          }
          tls.inputStream.run { read() == 79 && read() == 75 && read() == 10 }
        }
      }
    } catch (_: IOException) {
      false
    } catch (_: GeneralSecurityException) {
      false
    } catch (_: SecurityException) {
      false
    }
  }
}
