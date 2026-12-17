package org.thoughtcrime.securesms.messages.protocol

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertSame
import org.junit.Test
import org.signal.core.models.ServiceId
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.state.SessionRecord
import org.thoughtcrime.securesms.crypto.storage.TextSecureSessionStore
import org.thoughtcrime.securesms.database.SessionTable
import org.whispersystems.signalservice.api.SignalServiceAccountDataStore

class BufferedSessionOwnerTest {
  @Test
  fun `existing session lookup preserves order across cached and database records`() {
    val id = mockk<ServiceId>()
    val cachedAddress = mockk<SignalProtocolAddress>()
    val databaseAddress = mockk<SignalProtocolAddress>()
    val cached = mockk<SessionRecord>()
    val database = mockk<SessionRecord>()
    val table = mockk<SessionTable> {
      every { load(id, listOf(databaseAddress)) } returns listOf(database)
    }
    val buffer = BufferedSessionStore(id, table)
    buffer.storeSession(cachedAddress, cached)

    val result = buffer.loadExistingSessions(mutableListOf(databaseAddress, cachedAddress))

    assertSame(database, result[0])
    assertSame(cached, result[1])
    verify(exactly = 1) { table.load(id, listOf(databaseAddress)) }
  }

  @Test
  fun `overlapping identifiers read from supplied tables and flush to supplied stores`() {
    val id = mockk<ServiceId>()
    val address = mockk<SignalProtocolAddress>()
    val recordA = mockk<SessionRecord>()
    val recordB = mockk<SessionRecord>()
    val tableA = mockk<SessionTable> { every { load(id, address) } returns recordA }
    val tableB = mockk<SessionTable> { every { load(id, address) } returns recordB }
    val outputA = mockk<SignalServiceAccountDataStore>(relaxed = true)
    val outputB = mockk<SignalServiceAccountDataStore>(relaxed = true)
    val bufferA = BufferedSessionStore(id, tableA)
    val bufferB = BufferedSessionStore(id, tableB)

    assertSame(recordA, bufferA.loadSession(address))
    assertSame(recordB, bufferB.loadSession(address))
    bufferA.storeSession(address, recordA)
    bufferB.storeSession(address, recordB)
    bufferA.flushToDisk(outputA)
    bufferB.flushToDisk(outputB)

    verify(exactly = 1) { outputA.storeSession(address, recordA) }
    verify(exactly = 0) { outputA.storeSession(address, recordB) }
    verify(exactly = 1) { outputB.storeSession(address, recordB) }
    verify(exactly = 0) { outputB.storeSession(address, recordA) }
  }

  @Test
  fun `persistent session stores use their supplied tables for overlapping identifiers`() {
    val id = mockk<ServiceId>()
    val address = mockk<SignalProtocolAddress>()
    val recordA = mockk<SessionRecord>()
    val recordB = mockk<SessionRecord>()
    val tableA = mockk<SessionTable>(relaxed = true) { every { load(id, address) } returns recordA }
    val tableB = mockk<SessionTable>(relaxed = true) { every { load(id, address) } returns recordB }
    val storeA = TextSecureSessionStore(id, tableA)
    val storeB = TextSecureSessionStore(id, tableB)

    assertSame(recordA, storeA.loadSession(address))
    assertSame(recordB, storeB.loadSession(address))
    storeA.storeSession(address, recordA)
    storeB.storeSession(address, recordB)
    verify(exactly = 1) { tableA.store(id, address, recordA) }
    verify(exactly = 0) { tableA.store(id, address, recordB) }
    verify(exactly = 1) { tableB.store(id, address, recordB) }
    verify(exactly = 0) { tableB.store(id, address, recordA) }
  }

}
