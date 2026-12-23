/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.net

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import im.molly.app.base.ApplicationInstance
import okhttp3.Dns
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DnsProxyAwareTest {

  private val previousEnabled = Networking.isEnabled
  private val previousProxy = Networking.socksProxy
  private val previousApplication = ApplicationInstance.getOrNull()
  private val trace = mutableListOf<Pair<String, String>>()
  private val hostname = "fixture.example"
  private val answer = listOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1)))

  @Before
  fun setup() {
    ApplicationInstance.setForTests(ApplicationProvider.getApplicationContext())
    Networking.socksProxy = null
    Networking.isEnabled = true
  }

  @After
  fun restore() {
    Networking.socksProxy = previousProxy
    Networking.isEnabled = previousEnabled
    if (previousApplication == null) {
      ApplicationInstance.clearForTests()
    } else {
      ApplicationInstance.setForTests(previousApplication)
    }
  }

  @Test
  fun `direct policy tries system resolver first and stops on success`() {
    val dns = resolver()
    assertEquals(answer, dns.lookup(hostname))
    assertRoute("system")
  }

  @Test
  fun `direct policy falls back in provider order`() {
    val dns = resolver(system = { throw UnknownHostException(hostname) }, cloudflare = { emptyList() })
    assertEquals(answer, dns.lookup(hostname))
    assertRoute("system", "cloudflare", "quad9")
  }

  @Test
  fun `direct policy stops at first successful DoH resolver`() {
    val dns = resolver(system = { emptyList() })
    assertEquals(answer, dns.lookup(hostname))
    assertRoute("system", "cloudflare")
  }

  @Test
  fun `direct policy reports failure after all three resolvers fail`() {
    val dns = resolver(system = { emptyList() }, cloudflare = { emptyList() }, quad9 = { throw UnknownHostException(hostname) })
    assertThrows(UnknownHostException::class.java) { dns.lookup(hostname) }
    assertRoute("system", "cloudflare", "quad9")
  }

  @Test
  fun `selected SOCKS policy uses first DoH resolver without system DNS`() {
    selectSocks()
    val dns = resolver()
    assertEquals(answer, dns.lookup(hostname))
    assertRoute("cloudflare")
  }

  @Test
  fun `selected SOCKS policy falls back only to next DoH resolver`() {
    selectSocks()
    val dns = resolver(cloudflare = { throw UnknownHostException(hostname) })
    assertEquals(answer, dns.lookup(hostname))
    assertRoute("cloudflare", "quad9")
  }

  @Test
  fun `selected SOCKS policy exhausts DoH without system DNS`() {
    selectSocks()
    val dns = resolver(cloudflare = { emptyList() }, quad9 = { throw UnknownHostException(hostname) })
    assertThrows(UnknownHostException::class.java) { dns.lookup(hostname) }
    assertRoute("cloudflare", "quad9")
  }

  @Test
  fun `a disabled network rejects DNS before invoking any resolver`() {
    val dns = resolver()
    Networking.isEnabled = false
    assertThrows(IOException::class.java) { dns.lookup(hostname) }
    selectSocks()
    assertThrows(IOException::class.java) { dns.lookup(hostname) }
    assertRoute()
  }

  @Test
  fun `a new lookup observes updated route selection`() {
    val dns = resolver()
    assertEquals(answer, dns.lookup(hostname))
    selectSocks()
    assertEquals(answer, dns.lookup(hostname))
    assertRoute("system", "cloudflare")
  }

  @Test
  fun `DoH client uses the shared socket factory and selector`() {
    val http = DohClient.buildHttpClient(Networking.socketFactory, Networking.proxySelectorForSocks)
    assertSame(Networking.socketFactory, http.socketFactory)
    assertSame(Networking.proxySelectorForSocks, http.proxySelector)

    selectSocks()
    // The explicit SOCKS socket factory owns proxy routing; OkHttp must not also chain a system proxy.
    assertEquals(listOf(Proxy.NO_PROXY), http.proxySelector.select(URI("https://fixture.example/")))
  }

  @Test
  fun `unavailable SOCKS status remains selected and fails at socket setup`() {
    Networking.socksProxy = SocksProxy("127.0.0.1", SocksProxy.INVALID_PORT)
    val dns = resolver(
      cloudflare = { refuseUnavailableSocket() },
      quad9 = { refuseUnavailableSocket() }
    )
    assertEquals(Networking.DUMMY_PROXY, Networking.proxy)
    assertThrows(UnknownHostException::class.java) { dns.lookup(hostname) }
    assertRoute("cloudflare", "quad9")
  }

  private fun refuseUnavailableSocket(): List<InetAddress> {
    val failure = assertThrows(IOException::class.java) { Networking.socketFactory.createSocket().close() }
    throw UnknownHostException(hostname).also { it.initCause(failure) }
  }

  private fun selectSocks() {
    Networking.socksProxy = SocksProxy("127.0.0.1", 9050)
  }

  private fun resolver(
    system: () -> List<InetAddress> = { answer },
    cloudflare: () -> List<InetAddress> = { answer },
    quad9: () -> List<InetAddress> = { answer }
  ) = Networking.DnsProxyAware(
    recordingResolver("system", system),
    recordingResolver("cloudflare", cloudflare),
    recordingResolver("quad9", quad9)
  )

  private fun recordingResolver(name: String, lookup: () -> List<InetAddress>): Dns = Dns { requested ->
    trace += name to requested
    lookup()
  }

  private fun assertRoute(vararg names: String) {
    assertEquals(names.map { it to hostname }, trace)
  }
}
