package org.thoughtcrime.securesms.crypto.storage

import android.content.Context
import io.mockk.*
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.thoughtcrime.securesms.database.IdentityTable
import org.thoughtcrime.securesms.database.SQLiteDatabase
import org.thoughtcrime.securesms.database.SignalDatabase

class IdentityCacheTransactionTest {
  private val global = mockk<SignalDatabase>()
  private val globalTable = mockk<IdentityTable>()
  private val injectedTable = mockk<IdentityTable>(relaxed = true)
  private val db = mockk<SQLiteDatabase>(relaxed = true)

  @Before fun setup() {
    mockkObject(SignalDatabase)
    every { SignalDatabase.instance } returns global
    every { global.identityTable } returns globalTable
    every { injectedTable.writableDatabase } returns db
  }

  @After fun cleanup() = unmockkObject(SignalDatabase)

  @Test fun `delete uses injected table transaction`() {
    val store = SignalBaseIdentityKeyStore(mockk<Context>(), injectedTable)
    store.delete("address")
    verifyOrder {
      injectedTable.writableDatabase
      db.beginTransaction()
      injectedTable.delete("address")
      db.setTransactionSuccessful()
      db.endTransaction()
    }
    verify(exactly = 0) { globalTable.writableDatabase }
  }

  @Test fun `failed delete ends transaction without marking success`() {
    every { injectedTable.delete("address") } throws IllegalStateException("write failed")
    val store = SignalBaseIdentityKeyStore(mockk<Context>(), injectedTable)
    assertThrows(IllegalStateException::class.java) { store.delete("address") }
    verify(exactly = 0) { db.setTransactionSuccessful() }
    verify(exactly = 1) { db.endTransaction() }
  }

}
