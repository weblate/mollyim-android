package org.thoughtcrime.securesms.messages.protocol

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.signal.core.models.ServiceId
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.state.SessionRecord
import org.thoughtcrime.securesms.database.SessionTable
import org.thoughtcrime.securesms.database.SignalDatabase

class BufferedSessionStoreTest {

  @After
  fun tearDown() {
    unmockkObject(SignalDatabase)
  }

  @Test
  fun `existing session lookup returns cached sessions without a database read`() {
    val id = mockk<ServiceId>()
    val first = mockk<SignalProtocolAddress>()
    val second = mockk<SignalProtocolAddress>()
    val firstRecord = mockk<SessionRecord>()
    val secondRecord = mockk<SessionRecord>()
    val store = BufferedSessionStore(id)
    store.storeSession(first, firstRecord)
    store.storeSession(second, secondRecord)

    val result = store.loadExistingSessions(mutableListOf(first, second))

    assertEquals(listOf(firstRecord, secondRecord), result)
  }

  @Test
  fun `existing session lookup preserves order across cached and database records`() {
    val id = mockk<ServiceId>()
    val databaseAddress = mockk<SignalProtocolAddress>()
    val cachedAddress = mockk<SignalProtocolAddress>()
    val databaseRecord = mockk<SessionRecord>()
    val cachedRecord = mockk<SessionRecord>()
    val table = mockk<SessionTable> {
      every { load(id, listOf(databaseAddress)) } returns listOf(databaseRecord)
    }
    mockkObject(SignalDatabase)
    every { SignalDatabase.sessions } returns table
    val store = BufferedSessionStore(id)
    store.storeSession(cachedAddress, cachedRecord)

    val result = store.loadExistingSessions(mutableListOf(databaseAddress, cachedAddress))

    assertSame(databaseRecord, result[0])
    assertSame(cachedRecord, result[1])
    verify(exactly = 1) { table.load(id, listOf(databaseAddress)) }
  }
}
