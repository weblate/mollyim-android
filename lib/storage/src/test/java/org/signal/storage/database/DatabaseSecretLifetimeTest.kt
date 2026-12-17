package org.signal.storage.database

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DatabaseSecretLifetimeTest {
  private class Store : DatabaseSecretStore {
    override var legacyUnencryptedSecret: String? = null
    override var encryptedSecret: String? = null
  }

  private class Sealer(private val prefix: String) : DatabaseSecretSealer {
    override fun seal(secret: ByteArray): String = prefix + DatabaseSecret.fromBytes(secret).asHex()
    override fun unseal(sealed: String): ByteArray {
      require(sealed.startsWith(prefix))
      return DatabaseSecret.fromHex(sealed.removePrefix(prefix)).asBytes()
    }
  }

  @Test
  fun `lifetimes isolate persisted secrets and caches and reopen their own keys`() {
    val a = Store()
    val b = Store()
    val sealerA = Sealer("a:")
    val sealerB = Sealer("b:")
    val first = DatabaseSecretLifetime(a, { false }, sealerA)
    val second = DatabaseSecretLifetime(b, { false }, sealerB)
    val keyA = first.getOrCreateDatabaseSecret()
    val keyB = second.getOrCreateDatabaseSecret()
    assertNotEquals(keyA.asHex(), keyB.asHex())
    assertSame(keyA, first.getOrCreateDatabaseSecret())
    assertSame(keyB, second.getOrCreateDatabaseSecret())
    assertEquals(keyA.asHex(), DatabaseSecretLifetime(a, { true }, sealerA).getOrCreateDatabaseSecret().asHex())
    assertEquals(keyB.asHex(), DatabaseSecretLifetime(b, { true }, sealerB).getOrCreateDatabaseSecret().asHex())
    assertThrows(IllegalArgumentException::class.java) { DatabaseSecretLifetime(a, { true }, sealerB).getOrCreateDatabaseSecret() }
  }

  @Test
  fun `missing secret for existing database fails without writing`() {
    val store = Store()
    val lifetime = DatabaseSecretLifetime(store, { true }, Sealer("a:"))
    assertThrows(IllegalStateException::class.java) { lifetime.getOrCreateDatabaseSecret() }
    assertNull(store.encryptedSecret)
    assertNull(store.legacyUnencryptedSecret)
  }

  @Test
  fun `legacy secret is sealed and removed`() {
    val store = Store().apply { legacyUnencryptedSecret = "0102" }
    val result = DatabaseSecretLifetime(store, { true }, Sealer("a:")).getOrCreateDatabaseSecret()
    assertEquals("0102", result.asHex())
    assertEquals("a:0102", store.encryptedSecret)
    assertNull(store.legacyUnencryptedSecret)
  }
  @Test
  fun `concurrent callers share one initialized secret`() {
    val store = Store()
    val lifetime = DatabaseSecretLifetime(store, { false }, Sealer("a:"))
    val executor = Executors.newFixedThreadPool(8)
    val start = CountDownLatch(1)
    try {
      val calls = (1..8).map { executor.submit<DatabaseSecret> { start.await(); lifetime.getOrCreateDatabaseSecret() } }
      start.countDown()
      val first = calls.first().get(10, TimeUnit.SECONDS)
      calls.forEach { assertSame(first, it.get(10, TimeUnit.SECONDS)) }
      assertEquals("a:" + first.asHex(), store.encryptedSecret)
    } finally {
      executor.shutdownNow()
    }
  }

  @Test
  fun `failed initial write is confirmed on retry before returning`() {
    val store = FailingStore().apply { failEncrypted = true }
    val lifetime = DatabaseSecretLifetime(store, { false }, Sealer("a:"))
    assertThrows(IllegalStateException::class.java) { lifetime.getOrCreateDatabaseSecret() }
    val pending = store.encryptedSecret
    assertNull(store.persistedEncrypted)
    store.failEncrypted = false
    assertEquals(pending, "a:" + lifetime.getOrCreateDatabaseSecret().asHex())
    assertEquals(pending, store.persistedEncrypted)
  }

  @Test
  fun `failed migration writes and clears can be retried`() {
    val store = FailingStore().apply { legacyUnencryptedSecret = "0102"; failEncrypted = true }
    val lifetime = DatabaseSecretLifetime(store, { true }, Sealer("a:"))
    assertThrows(IllegalStateException::class.java) { lifetime.getOrCreateDatabaseSecret() }
    assertEquals("0102", store.persistedLegacy)
    store.failEncrypted = false
    store.failClear = true
    assertThrows(IllegalStateException::class.java) { lifetime.getOrCreateDatabaseSecret() }
    assertEquals("a:0102", store.persistedEncrypted)
    store.failClear = false
    assertEquals("0102", lifetime.getOrCreateDatabaseSecret().asHex())
    assertEquals("a:0102", store.persistedEncrypted)
    assertNull(store.persistedLegacy)
  }

  @Test
  fun `malformed secrets never cause replacement`() {
    val legacy = Store().apply { legacyUnencryptedSecret = "zz" }
    assertThrows(IllegalArgumentException::class.java) { DatabaseSecretLifetime(legacy, { false }, Sealer("a:")).getOrCreateDatabaseSecret() }
    assertEquals("zz", legacy.legacyUnencryptedSecret)
    assertNull(legacy.encryptedSecret)
    val sealed = Store().apply { encryptedSecret = "wrong" }
    assertThrows(IllegalArgumentException::class.java) { DatabaseSecretLifetime(sealed, { false }, Sealer("a:")).getOrCreateDatabaseSecret() }
    assertEquals("wrong", sealed.encryptedSecret)
  }

  @Test
  fun `cold open of durable sealed secret performs no write`() {
    val store = FailingStore().apply { encryptedSecret = "a:0102"; encryptedWrites = 0 }
    assertEquals("0102", DatabaseSecretLifetime(store, { true }, Sealer("a:")).getOrCreateDatabaseSecret().asHex())
    assertEquals(0, store.encryptedWrites)
  }

  @Test
  fun `restart reads durable state after each failed migration step`() {
    val store = FailingStore().apply { legacyUnencryptedSecret = "0102"; failEncrypted = true }
    assertThrows(IllegalStateException::class.java) { DatabaseSecretLifetime(store, { true }, Sealer("a:")).getOrCreateDatabaseSecret() }
    val afterFailedWrite = store.restart()
    assertEquals("0102", DatabaseSecretLifetime(afterFailedWrite, { true }, Sealer("a:")).getOrCreateDatabaseSecret().asHex())
    assertNull(afterFailedWrite.persistedLegacy)

    store.failEncrypted = false
    store.failClear = true
    assertThrows(IllegalStateException::class.java) { DatabaseSecretLifetime(store, { true }, Sealer("a:")).getOrCreateDatabaseSecret() }
    val afterFailedClear = store.restart()
    assertEquals("0102", DatabaseSecretLifetime(afterFailedClear, { true }, Sealer("a:")).getOrCreateDatabaseSecret().asHex())
    assertNull(afterFailedClear.persistedLegacy)
    val afterSuccess = afterFailedClear.restart().apply { encryptedWrites = 0 }
    assertEquals("0102", DatabaseSecretLifetime(afterSuccess, { true }, Sealer("a:")).getOrCreateDatabaseSecret().asHex())
    assertEquals(0, afterSuccess.encryptedWrites)
  }

  @Test
  fun `restart after failed initial write uses durable absence`() {
    val store = FailingStore().apply { failEncrypted = true }
    assertThrows(IllegalStateException::class.java) { DatabaseSecretLifetime(store, { false }, Sealer("a:")).getOrCreateDatabaseSecret() }
    val restarted = store.restart()
    assertNull(restarted.encryptedSecret)
    assertThrows(IllegalStateException::class.java) { DatabaseSecretLifetime(restarted, { true }, Sealer("a:")).getOrCreateDatabaseSecret() }
    val created = DatabaseSecretLifetime(restarted, { false }, Sealer("a:")).getOrCreateDatabaseSecret()
    assertEquals(created.asHex(), DatabaseSecretLifetime(restarted.restart(), { true }, Sealer("a:")).getOrCreateDatabaseSecret().asHex())
  }

  private class FailingStore : DatabaseSecretStore {
    var encryptedWrites = 0
    fun restart(): FailingStore = FailingStore().also {
      it.legacyUnencryptedSecret = persistedLegacy
      it.encryptedSecret = persistedEncrypted
    }
    var failEncrypted = false
    var failClear = false
    var persistedEncrypted: String? = null
    var persistedLegacy: String? = null
    override var encryptedSecret: String? = null
      set(value) {
        encryptedWrites++
        field = value
        check(!failEncrypted)
        persistedEncrypted = value
      }
    override var legacyUnencryptedSecret: String? = null
      set(value) {
        field = value
        check(value != null || !failClear)
        persistedLegacy = value
      }
  }

}
