package org.thoughtcrime.securesms.crypto.storage

import android.content.Context
import io.mockk.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord
import org.thoughtcrime.securesms.database.SenderKeySharedTable
import org.thoughtcrime.securesms.database.SenderKeyTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.whispersystems.signalservice.api.push.DistributionId
import java.util.UUID

class SenderKeyOwnerTest {
  private val context = mockk<Context>()
  private val a = mockk<SignalDatabase>()
  private val b = mockk<SignalDatabase>()
  private val global = mockk<SignalDatabase>()
  private val keysA = mockk<SenderKeyTable>(relaxed = true)
  private val keysB = mockk<SenderKeyTable>(relaxed = true)
  private val keysGlobal = mockk<SenderKeyTable>(relaxed = true)
  private val sharedA = mockk<SenderKeySharedTable>(relaxed = true)
  private val sharedB = mockk<SenderKeySharedTable>(relaxed = true)
  private val sharedGlobal = mockk<SenderKeySharedTable>(relaxed = true)

  @Before fun setup() {
    mockkObject(SignalDatabase)
    every { SignalDatabase.instance } returns global
    every { a.senderKeyTable } returns keysA
    every { b.senderKeyTable } returns keysB
    every { global.senderKeyTable } returns keysGlobal
    every { a.senderKeySharedTable } returns sharedA
    every { b.senderKeySharedTable } returns sharedB
    every { global.senderKeySharedTable } returns sharedGlobal
  }

  @After fun cleanup() = unmockkObject(SignalDatabase)

  @Test fun boundStoresRouteRecordsAndSharingWhileLegacyResolvesDynamically() {
    val sender = mockk<SignalProtocolAddress> { every { name } returns "sender" }
    val recipient = mockk<SignalProtocolAddress>()
    val id = UUID.randomUUID()
    val distribution = DistributionId.from(id)
    val recordA = mockk<SenderKeyRecord>()
    val recordB = mockk<SenderKeyRecord>()
    every { keysA.load(sender, distribution) } returns recordA
    every { keysB.load(sender, distribution) } returns recordB
    every { sharedA.getSharedWith(distribution) } returns setOf(recipient)
    every { sharedB.getSharedWith(distribution) } returns emptySet()
    val one = SignalSenderKeyStore(context, a)
    val two = SignalSenderKeyStore(context, b)
    val legacy = SignalSenderKeyStore(context)

    one.storeSenderKey(sender, id, recordA)
    two.storeSenderKey(sender, id, recordB)
    assertSame(recordA, one.loadSenderKey(sender, id))
    assertSame(recordB, two.loadSenderKey(sender, id))
    one.markSenderKeySharedWith(distribution, listOf(recipient))
    two.markSenderKeySharedWith(distribution, listOf(recipient))
    assertEquals(setOf(recipient), one.getSenderKeySharedWith(distribution))
    assertTrue(two.getSenderKeySharedWith(distribution).isEmpty())
    one.clearSenderKeySharedWith(listOf(recipient))
    two.deleteAllFor("sender", distribution)
    one.deleteAll()
    verify { keysA.store(sender, distribution, recordA); keysB.store(sender, distribution, recordB) }
    verify { sharedA.markAsShared(distribution, listOf(recipient)); sharedB.markAsShared(distribution, listOf(recipient)); sharedA.deleteAllFor(listOf(recipient)) }
    verify { keysB.deleteAllFor("sender", distribution); keysA.deleteAll() }
    verify(exactly = 0) { keysGlobal.store(any(), any(), any()) }
    verify(exactly = 0) { sharedGlobal.markAsShared(any(), any()) }

    every { SignalDatabase.instance } returns a
    assertSame(recordA, legacy.loadSenderKey(sender, id))
    every { SignalDatabase.instance } returns b
    assertSame(recordB, legacy.loadSenderKey(sender, id))
    legacy.clearSenderKeySharedWith(listOf(recipient))
    verify { sharedB.deleteAllFor(listOf(recipient)) }
  }
}
