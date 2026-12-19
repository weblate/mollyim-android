package org.thoughtcrime.securesms.database

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.models.ServiceId
import org.signal.core.util.crypto.AttachmentSecret
import org.signal.libsignal.protocol.ReusedBaseKeyException
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.storage.database.DatabaseSecret
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class KyberPreKeyOwnerDeviceTest {
  @Test fun tupleAndDeletionFollowOwnerAndRollback() {
    val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    val names = List(3) { "prekey-owner-${UUID.randomUUID()}.db" }
    val helpers = names.map { SignalDatabase(app, DatabaseSecret.fromBytes(ByteArray(32) { 1 }), AttachmentSecret(null, null, ByteArray(32) { 2 }), it) }
    val original = SignalDatabase.instance!!
    val account = ServiceId.ACI.from(UUID.randomUUID())
    val base = ECKeyPair.generate().publicKey
    try {
      helpers.forEach { helper ->
        val db = helper.rawWritableDatabase
        db.execSQL("INSERT INTO kyber_prekey (_id, account_id, key_id, timestamp, last_resort, serialized) VALUES (1, ?, 7, 0, 1, X'00')", arrayOf(account.toString()))
        db.execSQL("INSERT INTO kyber_prekey (_id, account_id, key_id, timestamp, last_resort, serialized) VALUES (2, ?, 8, 0, 0, X'00')", arrayOf(account.toString()))
      }
      SignalDatabase.setSignalDatabaseInstanceForTesting(helpers[2])
      val a = helpers[0].kyberPreKeyTable
      val b = helpers[1].kyberPreKeyTable
      a.handleMarkKyberPreKeyUsed(account, 7, 9, base)
      assertTrue(a.hasUsedLastResortKeySet(account, 7, 9, base))
      assertFalse(b.hasUsedLastResortKeySet(account, 7, 9, base))
      assertFalse(helpers[2].kyberPreKeyTable.hasUsedLastResortKeySet(account, 7, 9, base))
      try {
        a.handleMarkKyberPreKeyUsed(account, 7, 9, base)
        fail("Duplicate tuple must be rejected")
      } catch (_: ReusedBaseKeyException) { }
      try {
        helpers[1].withTransaction {
          b.handleMarkKyberPreKeyUsed(account, 7, 9, base)
          b.handleMarkKyberPreKeyUsed(account, 8, 9, base)
          throw IllegalStateException("rollback")
        }
      } catch (_: IllegalStateException) { }
      assertFalse(b.hasUsedLastResortKeySet(account, 7, 9, base))
      assertTrue(b.contains(account, 8))
      b.handleMarkKyberPreKeyUsed(account, 8, 9, base)
      assertFalse(b.contains(account, 8))
      assertTrue(a.contains(account, 8))
    } finally {
      SignalDatabase.setSignalDatabaseInstanceForTesting(original)
      helpers.forEach { it.close() }
      names.forEach { app.deleteDatabase(it) }
    }
  }
}
