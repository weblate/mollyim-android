package org.thoughtcrime.securesms.net

import android.app.Application
import androidx.webkit.WebViewFeature
import info.guardianproject.netcipher.proxy.OrbotHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.verify
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.util.WebViewProxyGate
import org.signal.core.util.eventbus.EventBus
import org.thoughtcrime.securesms.events.NetworkAvailableEvent
import org.thoughtcrime.securesms.dependencies.AppDependencies
import java.util.function.Consumer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NetworkManagerProxyPolicyTest {
  private fun manager(helper: OrbotHelper = mockk(relaxed = true)): NetworkManager {
    return NetworkManager(Application(), helper)
  }

  @Before
  fun setup() {
    NetworkManager.resetForTesting()
    Networking.socksProxy = null
    Networking.isEnabled = false
    mockkStatic(WebViewProxyGate::class, WebViewFeature::class, AppDependencies::class)
    every { WebViewProxyGate.isReady() } returns false
    every { WebViewProxyGate.beginTransition() } returns 1L
    every { WebViewFeature.isFeatureSupported(any()) } returns false
    every { AppDependencies.resetNetwork(any()) } returns Unit
    every { WebViewProxyGate.commitTransition(any(), any(), anyNullable<Consumer<Runnable>>()) } answers {
      secondArg<Runnable>().run()
      true
    }
  }

  @After
  fun cleanup() {
    unmockkAll()
    Networking.socksProxy = null
    Networking.isEnabled = false
    NetworkManager.resetForTesting()
  }

  @Test
  fun `editing host and port on another manager preserves shared socks choice`() {
    val older = manager()
    val newer = manager()
    newer.setProxyChoice(ProxyType.SOCKS5)
    older.setProxySocksHost("proxy.example")
    older.setProxySocksPort(1234)
    assertTrue(older.isProxyEnabled)
    assertEquals(NetworkManager.ProxyApplyResult.APPLIED, older.applyProxyConfig(false, false))
    assertEquals(SocksProxy("proxy.example", 1234), Networking.socksProxy)
    assertFalse(Networking.isEnabled)
  }

  @Test
  fun `stale transition reconciles the latest proxy without enabling network`() {
    val older = manager()
    val newer = manager()
    older.setProxyChoice(ProxyType.NONE)
    var first = true
    every { WebViewProxyGate.beginTransition() } answers {
      if (first) {
        first = false
        newer.setProxyChoice(ProxyType.SOCKS5)
        newer.setProxySocksPort(1234)
      }
      1L
    }
    assertEquals(NetworkManager.ProxyApplyResult.SUPERSEDED, older.applyProxyConfig(true, true))
    assertEquals(SocksProxy(SocksProxy.LOCAL_HOST, 1234), Networking.socksProxy)
    assertFalse(Networking.isEnabled)
    assertEquals(NetworkManager.ProxyApplyResult.APPLIED, newer.applyProxyConfig(true, false))
    assertTrue(Networking.isEnabled)
    every { WebViewProxyGate.isReady() } returns true
    assertEquals(NetworkManager.ProxyApplyResult.UNCHANGED, newer.applyProxyConfig(true, false))
  }
  @Test
  fun `ready gate acknowledges route reconciled by stale apply`() {
    val first = manager()
    val second = manager()
    first.setProxyChoice(ProxyType.NONE)
    var initial = true
    every { WebViewProxyGate.beginTransition() } answers {
      if (initial) {
        initial = false
        second.setProxyChoice(ProxyType.SOCKS5)
        second.setProxySocksPort(1234)
      }
      1L
    }
    assertEquals(NetworkManager.ProxyApplyResult.SUPERSEDED, first.applyProxyConfig(true, true))
    assertFalse(Networking.isEnabled)
    every { WebViewProxyGate.isReady() } returns true
    assertEquals(NetworkManager.ProxyApplyResult.APPLIED, second.applyProxyConfig(true, false))
    assertTrue(Networking.isEnabled)
    assertEquals(NetworkManager.ProxyApplyResult.UNCHANGED, second.applyProxyConfig(true, false))
  }

  @Test
  fun `initial direct configuration is unchanged`() {
    assertEquals(NetworkManager.ProxyApplyResult.UNCHANGED, manager().applyProxyConfig(false, false))
    assertFalse(Networking.isEnabled)
  }

  @Test
  fun `checking orbot availability does not start a status request`() {
    val helper = mockk<OrbotHelper>(relaxed = true)
    every { helper.isInstalled(any()) } returns true
    assertTrue(manager(helper).isOrbotAvailable)
    verify(exactly = 0) { helper.requestStart(any()) }
  }

  @Test
  fun `saved orbot choice with missing or untrusted package retains blocked proxy`() {
    val helper = mockk<OrbotHelper>(relaxed = true)
    every { helper.isInstalled(any()) } returns false
    val subject = manager(helper)
    subject.setProxyChoice(ProxyType.ORBOT)
    subject.applyProxyConfig()
    assertEquals(Networking.DUMMY_PROXY, Networking.proxy)
    assertEquals(SocksProxy(OrbotHelper.DEFAULT_PROXY_HOST, SocksProxy.INVALID_PORT), Networking.socksProxy)
    verify(exactly = 0) { helper.requestStart(any()) }
  }

  @Test
  fun `orbot always uses the fixed endpoint and preserves manual socks settings`() {
    val helper = mockk<OrbotHelper>()
    every { helper.isInstalled(any()) } returns true
    every { helper.requestStart(any()) } returnsMany listOf(true, false)
    val subject = manager(helper)
    subject.setProxySocksHost("proxy.example")
    subject.setProxySocksPort(9150)

    repeat(2) {
      subject.setProxyChoice(ProxyType.ORBOT)
      subject.applyProxyConfig()
      assertEquals(SocksProxy("localhost", 9050), Networking.socksProxy)
      subject.setProxyChoice(ProxyType.SOCKS5)
      subject.applyProxyConfig()
      assertEquals(SocksProxy("proxy.example", 9150), Networking.socksProxy)
    }
    verify(exactly = 2) { helper.requestStart(any()) }
  }

  @Test
  fun `accepted enable requests post availability on already enabled network`() {
    val subject = manager()
    Networking.isEnabled = true
    val events = AtomicInteger()
    val subscription = EventBus.default.subscribe(NetworkAvailableEvent::class.java) { events.incrementAndGet() }
    try {
      assertEquals(NetworkManager.ProxyApplyResult.UNCHANGED, subject.applyProxyConfig(false, false))
      every { WebViewProxyGate.isReady() } returns true
      assertEquals(NetworkManager.ProxyApplyResult.UNCHANGED, subject.applyProxyConfig(true, false))
      assertEquals(0, events.get())
      assertEquals(NetworkManager.ProxyApplyResult.UNCHANGED, subject.applyProxyConfig(true, true))
      assertEquals(1, events.get())
      subject.setProxyChoice(ProxyType.SOCKS5)
      subject.setProxySocksPort(1234)
      assertEquals(NetworkManager.ProxyApplyResult.APPLIED, subject.applyProxyConfig(true, false))
      assertEquals(2, events.get())
    } finally {
      subscription.unsubscribe()
    }
  }

  @Test
  fun `superseded enable request posts no availability event`() {
    val subject = manager()
    Networking.isEnabled = true
    val events = AtomicInteger()
    val subscription = EventBus.default.subscribe(NetworkAvailableEvent::class.java) { events.incrementAndGet() }
    try {
      var initial = true
      every { WebViewProxyGate.beginTransition() } answers {
        if (initial) {
          initial = false
          subject.setProxyChoice(ProxyType.SOCKS5)
          subject.setProxySocksPort(1234)
        }
        1L
      }
      assertEquals(NetworkManager.ProxyApplyResult.SUPERSEDED, subject.applyProxyConfig(true, true))
      assertEquals(0, events.get())
    } finally {
      subscription.unsubscribe()
    }
  }

  @Test
  fun `proxy replacement waits for orbot package verification`() {
    assertReplacementWaits { helper, pause ->
      every { helper.isInstalled(any()) } answers { pause() }
    }
  }

  @Test
  fun `proxy replacement waits for orbot start dispatch`() {
    assertReplacementWaits { helper, pause ->
      every { helper.isInstalled(any()) } returns true
      every { helper.requestStart(any()) } answers { pause() }
    }
  }

  private fun assertReplacementWaits(arrange: (OrbotHelper, () -> Boolean) -> Unit) {
    val helper = mockk<OrbotHelper>(relaxed = true)
    val subject = manager(helper)
    val paused = CountDownLatch(1)
    val resume = CountDownLatch(1)
    val replacementEntered = CountDownLatch(1)
    val replacementDone = CountDownLatch(1)
    arrange(helper) {
      paused.countDown()
      check(resume.await(30, TimeUnit.SECONDS))
      true
    }
    val start = Thread { subject.setProxyChoice(ProxyType.ORBOT) }
    val replacement = Thread {
      replacementEntered.countDown()
      subject.setProxyChoice(ProxyType.NONE)
      replacementDone.countDown()
    }
    try {
      start.start()
      assertTrue(paused.await(10, TimeUnit.SECONDS))
      replacement.start()
      assertTrue(replacementEntered.await(10, TimeUnit.SECONDS))
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      while (replacement.isAlive && replacement.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
      assertEquals(Thread.State.BLOCKED, replacement.state)
      assertEquals(1L, replacementDone.count)
    } finally {
      resume.countDown()
      start.join(10_000)
      replacement.join(10_000)
    }
    assertTrue(replacementDone.await(1, TimeUnit.SECONDS))
    verify(exactly = 1) { helper.requestStart(any()) }
    assertFalse(subject.isProxyEnabled)
  }

}
