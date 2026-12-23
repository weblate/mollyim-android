package org.thoughtcrime.securesms.net

import okhttp3.Dns
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import javax.net.SocketFactory

object Networking {

  private val policyLock = Any()
  private val policyListeners = mutableListOf<() -> Unit>()

  /** Serializes call registration with changes to the network routing policy. */
  fun <T> withPolicyLock(action: () -> T): T = synchronized(policyLock) { action() }

  fun addPolicyListener(listener: () -> Unit) = synchronized(policyLock) {
    policyListeners.add(listener)
  }

  fun invalidateNetworkPolicy() = synchronized(policyLock) {
    policyListeners.forEach { it() }
  }

  @JvmStatic
  @Volatile
  var isEnabled: Boolean = false
    set(value) = synchronized(policyLock) {
      if (field != value) {
        field = value
        policyListeners.forEach { it() }
      }
    }

  @JvmStatic
  val socketFactory: SocketFactory = ProxySocketFactory {
    ensureNetworkEnabled()
    proxy.also { validateProxyAddress(it) }
  }

  @JvmStatic
  @Volatile
  var socksProxy: SocksProxy? = null
    set(value) = synchronized(policyLock) {
      if (field != value) {
        field = value
        policyListeners.forEach { it() }
      }
    }

  /**
   * A SOCKS [Proxy] instance pointing to the "discard" service on localhost (port 9),
   * effectively a black hole for outgoing network traffic.
   */
  @JvmStatic
  val DUMMY_PROXY = Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("localhost", 9))

  /**
   * Retrieves the current proxy configuration.
   *
   * It checks if a proxy is configured and attempts to create a [Proxy] instance
   * using the specified socket address. If the address is invalid or unavailable,
   * it defaults to [DUMMY_PROXY] to prevent IP leaks.
   *
   * If no proxy is configured, it returns [Proxy.NO_PROXY] to indicate direct
   * connection without a proxy.
   */
  @JvmStatic
  val proxy: Proxy
    get() {
      val currentSocksProxy = socksProxy ?: return Proxy.NO_PROXY
      return currentSocksProxy.makeProxy() ?: DUMMY_PROXY
    }

  @JvmStatic
  val proxySelectorForSocks = object : ProxySelector() {
    private val systemDefault = getDefault()

    override fun select(uri: URI?): List<Proxy> {
      return if (socksProxy != null) {
        // Do not chain to system proxy if SOCKS proxy is selected
        listOf(Proxy.NO_PROXY)
      } else {
        systemDefault.select(uri)
      }
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) =
      systemDefault.connectFailed(uri, sa, ioe)
  }

  @JvmStatic
  val dns: Dns = DnsProxyAware()

  private fun ensureNetworkEnabled() {
    if (!isEnabled) throw IOException("Network is disabled")
  }

  private fun validateProxyAddress(proxy: Proxy) {
    if (proxy == DUMMY_PROXY) throw IOException("Proxy socket address not available yet")
  }

  /** Resolver injection lets the policy be verified without making external DNS requests. */
  internal class DnsProxyAware(
    systemDns: Dns = Dns.SYSTEM,
    cloudflare: Dns = DohClient("https://1.1.1.1/dns-query", socketFactory, proxySelectorForSocks),
    quad9: Dns = DohClient("https://9.9.9.9/dns-query", socketFactory, proxySelectorForSocks)
  ) : Dns {
    private val systemDnsResolver: Dns = SequentialDns(systemDns, cloudflare, quad9)
    private val dohDnsResolver: Dns = SequentialDns(cloudflare, quad9)

    override fun lookup(hostname: String): List<InetAddress> {
      ensureNetworkEnabled()
      return if (socksProxy == null) {
        systemDnsResolver.lookup(hostname)
      } else {
        dohDnsResolver.lookup(hostname)
      }
    }
  }
}
