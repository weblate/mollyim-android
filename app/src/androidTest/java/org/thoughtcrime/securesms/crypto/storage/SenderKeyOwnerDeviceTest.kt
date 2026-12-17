package org.thoughtcrime.securesms.crypto.storage

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.util.crypto.AttachmentSecret
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.groups.GroupSessionBuilder
import org.signal.storage.database.DatabaseSecret
import org.thoughtcrime.securesms.database.SignalDatabase
import org.whispersystems.signalservice.api.push.DistributionId
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SenderKeyOwnerDeviceTest {
  @Test fun realSessionsAndSharingStayWithTheirOwner() {
    val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    val names = List(3) { "senderkey-owner-${UUID.randomUUID()}.db" }
    val helpers = names.map { SignalDatabase(app, DatabaseSecret.fromBytes(ByteArray(32) { 1 }), AttachmentSecret(null, null, ByteArray(32) { 2 }), it) }
    val original = SignalDatabase.instance!!
    try {
      SignalDatabase.setSignalDatabaseInstanceForTesting(helpers[2])
      val one = SignalSenderKeyStore(app, helpers[0])
      val two = SignalSenderKeyStore(app, helpers[1])
      val sender = SignalProtocolAddress(UUID.randomUUID().toString(), 1)
      val recipient = SignalProtocolAddress(UUID.randomUUID().toString(), 2)
      val id = UUID.randomUUID()
      val distribution = DistributionId.from(id)
      GroupSessionBuilder(one).create(sender, id)
      GroupSessionBuilder(two).create(sender, id)
      val first = one.loadSenderKey(sender, id)!!.serialize()
      val second = two.loadSenderKey(sender, id)!!.serialize()
      assertFalse(first.contentEquals(second))
      assertNull(helpers[2].senderKeyTable.load(sender, distribution))
      one.storeSenderKey(sender, id, one.loadSenderKey(sender, id)!!)
      assertArrayEquals(first, one.loadSenderKey(sender, id)!!.serialize())
      repeat(2) { one.markSenderKeySharedWith(distribution, listOf(recipient)) }
      assertEquals(setOf(recipient), one.getSenderKeySharedWith(distribution))
      assertTrue(two.getSenderKeySharedWith(distribution).isEmpty())
      assertTrue(helpers[2].senderKeySharedTable.getSharedWith(distribution).isEmpty())
      one.clearSenderKeySharedWith(listOf(recipient))
      assertTrue(one.getSenderKeySharedWith(distribution).isEmpty())
      one.deleteAllFor(sender.name, distribution)
      assertNull(one.loadSenderKey(sender, id))
      assertArrayEquals(second, two.loadSenderKey(sender, id)!!.serialize())
      two.deleteAll()
      assertNull(two.loadSenderKey(sender, id))
    } finally {
      SignalDatabase.setSignalDatabaseInstanceForTesting(original)
      helpers.forEach { it.close() }
      names.forEach { app.deleteDatabase(it) }
    }
  }
}
