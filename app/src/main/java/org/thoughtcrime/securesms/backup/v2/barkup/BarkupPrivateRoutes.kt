/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import com.fasterxml.jackson.databind.JsonNode
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.conscrypt.Conscrypt
import okhttp3.OkHttpClient
import okio.ByteString.Companion.decodeBase64
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** One identity for the private addresses advertised by a scanned computer. */
internal class BarkupPrivateRoutes private constructor(
  val origins: List<HttpUrl>,
  val certificate: String,
  val tunnel: HttpUrl?,
  private val leaf: X509Certificate
) {
  companion object {
    fun parse(node: JsonNode, api: HttpUrl): BarkupPrivateRoutes? {
      if (!node.has("certificate") && !node.has("routes") && !node.has("tunnel")) return null
      val tunnel = node.get("tunnel")?.let {
        val raw = it.textValue() ?: throw IOException("Invalid Barkup tunnel")
        val url = raw.toHttpUrlOrNull() ?: throw IOException("Invalid Barkup tunnel")
        if (!url.isHttps || url.encodedPath != "/" || url.query != null || url.fragment != null ||
          url.username.isNotEmpty() || url.password.isNotEmpty() || url.toString() != "$raw/"
        ) throw IOException("Expected a canonical HTTPS origin")
        url
      }
      val routes = node.path("routes")
      if (!routes.isArray || routes.size() !in 1..8) throw IOException("Invalid Barkup routes")
      val origins = routes.map {
        val origin = it.textValue() ?: throw IOException("Invalid Barkup route")
        val url = barkupApi(origin)
        val parts = url.host.split('.')
        val octets = parts.map { octet -> octet.toIntOrNull() ?: -1 }
        if (origin != "https://${url.host}:18083" || octets.size != 4 ||
          octets.indices.any { i -> octets[i] !in 0..255 || octets[i].toString() != parts[i] } ||
          !(octets[0] == 10 || octets[0] == 172 && octets[1] in 16..31 ||
            octets[0] == 192 && octets[1] == 168 || octets[0] == 100 && octets[1] in 64..127)
        ) throw IOException("Invalid private Barkup address")
        url
      }
      if (origins.first() != api || origins.distinct().size != origins.size) throw IOException("Invalid Barkup origin")

      val encoded = node.path("certificate").textValue() ?: throw IOException("Missing Barkup identity")
      val der = encoded.decodeBase64()?.takeIf { it.base64() == encoded }?.toByteArray() ?: throw IOException("Invalid Barkup identity")
      try {
        val leaf = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
        if (!leaf.encoded.contentEquals(der) || leaf.subjectAlternativeNames?.none { it[0] == 2 && it[1] == "barkup.invalid" } != false) {
          throw IOException("Invalid Barkup certificate")
        }
        leaf.verify(leaf.publicKey)
        return BarkupPrivateRoutes(origins, encoded, tunnel, leaf)
      } catch (e: GeneralSecurityException) {
        throw IOException("Invalid Barkup certificate", e)
      }
    }
  }

  fun ordered(active: HttpUrl?): List<HttpUrl> {
    val preferred = origins.sortedBy { it.host.startsWith("100.") }
    return preferred.sortedByDescending { it == active } + listOfNotNull(tunnel)
  }

  fun secure(base: OkHttpClient, overTunnel: Boolean = false): OkHttpClient {
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
      load(null, null)
      setCertificateEntry("computer", leaf)
    }
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
    val manager = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
    val tls = if (overTunnel) SSLContext.getInstance("TLS", Conscrypt.newProvider()) else SSLContext.getInstance("TLS")
    tls.init(null, arrayOf(manager), null)
    val sockets = tls.socketFactory
    // A WebSocket has streams but no native TCP file descriptor.
    if (overTunnel) Conscrypt.setUseEngineSocket(sockets, true)
    return base.newBuilder()
      .sslSocketFactory(sockets, manager)
      .hostnameVerifier { host, session ->
        origins.any { it.host == host } && session.peerCertificates.firstOrNull() == leaf &&
          base.hostnameVerifier.verify("barkup.invalid", session)
      }
      .connectTimeout(5, TimeUnit.SECONDS)
      .addNetworkInterceptor { chain ->
        // The TLS handshake succeeded. Never replay a possibly sent request on another route.
        chain.request().tag(Attempt::class.java)?.connected = true
        chain.proceed(chain.request())
      }
      .build()
  }

  class Attempt {
    @Volatile var connected = false
  }
}
