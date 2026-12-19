package org.thoughtcrime.securesms.crypto.storage

import io.mockk.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.signal.core.models.ServiceId
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.thoughtcrime.securesms.database.*
import java.util.UUID

class PreKeyOwnerTest {
  private val account = ServiceId.ACI.from(UUID.randomUUID())
  private val a = mockk<SignalDatabase>()
  private val b = mockk<SignalDatabase>()
  private val global = mockk<SignalDatabase>()
  private val ecA = mockk<OneTimePreKeyTable>(relaxed = true)
  private val ecB = mockk<OneTimePreKeyTable>(relaxed = true)
  private val ecGlobal = mockk<OneTimePreKeyTable>(relaxed = true)
  private val signedA = mockk<SignedPreKeyTable>(relaxed = true)
  private val signedB = mockk<SignedPreKeyTable>(relaxed = true)
  private val signedGlobal = mockk<SignedPreKeyTable>(relaxed = true)
  private val kyberA = mockk<KyberPreKeyTable>(relaxed = true)
  private val kyberB = mockk<KyberPreKeyTable>(relaxed = true)
  private val kyberGlobal = mockk<KyberPreKeyTable>(relaxed = true)

  @Before fun setup() {
    mockkObject(SignalDatabase)
    every { SignalDatabase.instance } returns global
    every { a.preKeyDatabase } returns ecA
    every { b.preKeyDatabase } returns ecB
    every { global.preKeyDatabase } returns ecGlobal
    every { a.signedPreKeyTable } returns signedA
    every { b.signedPreKeyTable } returns signedB
    every { global.signedPreKeyTable } returns signedGlobal
    every { a.kyberPreKeyTable } returns kyberA
    every { b.kyberPreKeyTable } returns kyberB
    every { global.kyberPreKeyTable } returns kyberGlobal
  }
  @After fun cleanup() = unmockkObject(SignalDatabase)

  @Test fun ecRoutesToOwnerAndLegacyResolvesEachTime() {
    val keyA = mockk<PreKeyRecord>()
    val keyB = mockk<PreKeyRecord>()
    val signed = mockk<SignedPreKeyRecord>()
    every { ecA.get(account, 7) } returns keyA
    every { ecB.get(account, 7) } returns keyB
    every { signedA.get(account, 7) } returns signed
    val one = TextSecurePreKeyStore(account, a)
    val two = TextSecurePreKeyStore(account, b)
    val legacy = TextSecurePreKeyStore(account)
    one.storePreKey(7, keyA); two.storePreKey(7, keyB)
    one.storeSignedPreKey(7, signed)
    assertSame(keyA, one.loadPreKey(7)); assertSame(keyB, two.loadPreKey(7))
    assertSame(signed, one.loadSignedPreKey(7))
    one.loadSignedPreKeys(); one.containsPreKey(7); one.containsSignedPreKey(7)
    one.removePreKey(7); one.removeSignedPreKey(7)
    one.markAllOneTimeEcPreKeysStaleIfNecessary(10); one.deleteAllStaleOneTimeEcPreKeys(20, 2)
    verify { ecA.insert(account, 7, keyA); ecB.insert(account, 7, keyB); signedA.insert(account, 7, signed) }
    verify { ecA.delete(account, 7); signedA.delete(account, 7); ecA.markAllStaleIfNecessary(account, 10); ecA.deleteAllStaleBefore(account, 20, 2) }
    every { SignalDatabase.instance } returns b
    assertSame(keyB, legacy.loadPreKey(7))
    every { SignalDatabase.instance } returns a
    assertSame(keyA, legacy.loadPreKey(7))
    verify(exactly = 0) { ecGlobal.insert(any(), any(), any()) }
  }

  @Test fun kyberRoutesAllOperationsToOwner() {
    val key = mockk<KyberPreKeyRecord>()
    val base = mockk<ECPublicKey>()
    every { kyberA.get(account, 7) } returns KyberPreKeyTable.KyberPreKey(key, true)
    every { kyberB.get(account, 7) } returns KyberPreKeyTable.KyberPreKey(key, false)
    every { kyberA.getAll(account) } returns listOf(KyberPreKeyTable.KyberPreKey(key, true))
    every { kyberA.getAllLastResort(account) } returns listOf(KyberPreKeyTable.KyberPreKey(key, true))
    val one = SignalKyberPreKeyStore(a, account)
    val two = SignalKyberPreKeyStore(b, account)
    val legacy = SignalKyberPreKeyStore(account)
    one.storeLastResortKyberPreKey(7, key); two.storeKyberPreKey(7, key)
    assertSame(key, one.loadKyberPreKey(7)); assertSame(key, two.loadKyberPreKey(7))
    assertEquals(listOf(key), one.loadKyberPreKeys()); assertEquals(listOf(key), one.loadLastResortKyberPreKeys())
    one.containsKyberPreKey(7); one.markKyberPreKeyUsed(7, 9, base); one.removeKyberPreKey(7)
    one.markAllOneTimeKyberPreKeysStaleIfNecessary(10); one.deleteAllStaleOneTimeKyberPreKeys(20, 2)
    verify { kyberA.insert(account, 7, key, true); kyberB.insert(account, 7, key, false); kyberA.handleMarkKyberPreKeyUsed(account, 7, 9, base) }
    verify { kyberA.delete(account, 7); kyberA.markAllStaleIfNecessary(account, 10); kyberA.deleteAllStaleBefore(account, 20, 2) }
    every { SignalDatabase.instance } returns a
    assertSame(key, legacy.loadKyberPreKey(7))
    every { SignalDatabase.instance } returns b
    legacy.markKyberPreKeyUsed(7, 9, base)
    verify { kyberB.handleMarkKyberPreKeyUsed(account, 7, 9, base) }
    verify(exactly = 0) { kyberGlobal.handleMarkKyberPreKeyUsed(any(), any(), any(), any()) }
  }
}
