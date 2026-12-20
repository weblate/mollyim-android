package org.thoughtcrime.securesms.account

import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.account.AccountStorageBroker.Runtime
import org.thoughtcrime.securesms.database.MessageTypes
import org.thoughtcrime.securesms.jobmanager.AccountJobFixture
import org.thoughtcrime.securesms.notifications.MarkReadReceiver
import org.thoughtcrime.securesms.notifications.v2.ConversationId
import java.io.File
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class AccountTransportDeviceTest {
  private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
  private val fixture = UUID.randomUUID()
  private val catalog = AccountCatalog.forTesting(app, fixture)
  private val self = RecipientId.from(98L)
  private val peer = RecipientId.from(99L)

  @Test fun switchedForegroundDoesNotRetargetMessagesReceiptsOrActions() {
    val first = catalog.create()
    val second = catalog.create()
    val b = catalog.open(second)
    var firstDrained = false
    try {
      Notifications().use { notices ->
        val a = catalog.open(first)
        val toA: Delivery
        val toB: Delivery
        try {
          seed(a, "apricot")
          seed(b, "blueberry")
          val transport = LocalTransport(a, b, notices)
          transport.enqueueSelected()
          transport.selected = b
          transport.enqueueSelected()
          toB = transport.dispatch(a, "apricot")
          assertState(a, sent = true, delivered = false, unread = 0)
          assertState(b, sent = false, delivered = false, unread = 1)
          transport.selected = a
          toA = transport.dispatch(b, "blueberry")
          assertNotEquals(toA.action.actionIntent, toB.action.actionIntent)
          assertEquals(listOf(43L), a.search(77, "blueberry"))
          assertEquals(listOf(43L), b.search(77, "apricot"))

          toA.receipt()
          val markB = notices.receive(toB.action, b)
          markB()
          assertState(a, sent = true, delivered = false, unread = 1)
          assertState(b, sent = true, delivered = true, unread = 0)
          transport.selected = b
          toB.receipt()
          assertState(a, sent = true, delivered = true, unread = 1)
        } finally {
          a.drain()
          firstDrained = true
        }

        // Neither the old notification nor the old receipt can act on the replacement unlock.
        firstDrained = false
        val reopened = catalog.open(first)
        try {
          val staleMark = notices.receive(toA.action, a)
          assertThrows(IllegalStateException::class.java) { staleMark() }
          assertThrows(IllegalStateException::class.java) { toB.receipt() }
          assertState(reopened, sent = true, delivered = true, unread = 1)
          assertState(b, sent = true, delivered = true, unread = 0)
        } finally {
          reopened.drain()
          firstDrained = true
        }
      }
    } finally {
      b.drain()
      // Never unlink an owner lock if opening or draining its store failed.
      if (firstDrained) File(app.noBackupFilesDir, "catalog-test-$fixture").deleteRecursively()
    }
  }

  private fun seed(owner: Runtime, body: String) = owner.withMessagesForTest { db ->
    db.withTransaction {
      it.execSQL("INSERT INTO recipient (_id) VALUES (98), (99)")
      it.execSQL("INSERT INTO thread (_id, recipient_id) VALUES (77, 99)")
      it.execSQL(
        "INSERT INTO message (_id, date_sent, date_received, thread_id, from_recipient_id, to_recipient_id, type, body, read) VALUES (42, 100, 100, 77, 98, 99, ?, ?, 1)",
        arrayOf(MessageTypes.BASE_OUTBOX_TYPE, body)
      )
    }
  }

  private fun assertState(owner: Runtime, sent: Boolean, delivered: Boolean, unread: Int) = owner.withMessagesForTest { db ->
    db.rawReadableDatabase.rawQuery("SELECT type, has_delivery_receipt FROM message WHERE _id = 42", null).use {
      assertTrue(it.moveToFirst())
      assertEquals(sent, MessageTypes.isSentType(it.getLong(0)))
      assertEquals(delivered, it.getInt(1) == 1)
    }
    assertEquals(unread, db.messageTable.getUnreadCount(77))
  }

  private data class Delivery(val action: Notification.Action, val receipt: () -> Unit)

  /** The selected account only determines where a new job is enqueued. */
  private inner class LocalTransport(val first: Runtime, val second: Runtime, val notices: Notifications) {
    var selected = first
    private val controllers = listOf(first, second).associateWith { AccountJobFixture(app, it, ::send) }
    private val deliveries = ArrayDeque<Delivery>()

    fun enqueueSelected() = controllers.getValue(selected).enqueue()

    fun dispatch(owner: Runtime, expected: String): Delivery {
      val controller = controllers.getValue(owner)
      controller.finish(controller.dispatch(expected, 0))
      controller.assertEmpty()
      return deliveries.removeFirst()
    }

    private fun send(origin: Runtime, id: Long): String {
      val destination = when (origin) {
        first -> second
        second -> first
        else -> error("Unknown endpoint")
      }
      lateinit var text: String
      var sentAt = 0L
      origin.withMessagesForTest { db ->
        db.rawReadableDatabase.rawQuery("SELECT body, date_sent FROM message WHERE _id = ? AND to_recipient_id = 99", arrayOf(id.toString())).use {
          check(it.moveToFirst())
          text = it.getString(0)
          sentAt = it.getLong(1)
        }
      }
      destination.withMessagesForTest { db ->
        db.rawWritableDatabase.execSQL(
          "INSERT INTO message (_id, date_sent, date_received, thread_id, from_recipient_id, to_recipient_id, type, body, read) VALUES (43, ?, 101, 77, 99, 98, ?, ?, 0)",
          arrayOf(sentAt, MessageTypes.BASE_INBOX_TYPE, text)
        )
      }
      origin.withMessagesForTest { it.messageTable.recordSent(id, sealedSender = false) }
      deliveries.addLast(
        Delivery(notices.create(destination)) {
          origin.withMessagesForTest { db ->
            assertFalse(db.messageTable.recordDirectDelivery(self, peer, 999, 102))
            assertTrue(db.messageTable.recordDirectDelivery(self, peer, sentAt, 102))
          }
        }
      )
      return text
    }
  }

  /** Exercise Android's PendingIntent identity rules without posting a visible notification. */
  private inner class Notifications : BroadcastReceiver(), AutoCloseable {
    private val action = "account.test.$fixture"
    private val routes = mutableMapOf<Uri, Runtime>()
    private val received = LinkedBlockingQueue<Intent>()
    private val pending = mutableListOf<PendingIntent>()

    init {
      val filter = IntentFilter(action).apply { addDataScheme("account-test") }
      ContextCompat.registerReceiver(app, this, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun create(owner: Runtime): Notification.Action {
      val target = Uri.parse("account-test://notice/${UUID.randomUUID()}")
      routes[target] = owner
      val intent = Intent(action, target).setPackage(app.packageName)
        .putParcelableArrayListExtra(MarkReadReceiver.THREADS_EXTRA, arrayListOf(ConversationId.forConversation(77)))
      val token = PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_IMMUTABLE)
      pending.add(token)
      return Notification.Action.Builder(null, "Mark read", token).build()
    }

    override fun onReceive(context: Context, intent: Intent) {
      received.add(intent)
    }

    fun receive(notification: Notification.Action, expected: Runtime): () -> Unit {
      notification.actionIntent.send()
      val intent = checkNotNull(received.poll(10, TimeUnit.SECONDS))
      val owner = routes.getValue(checkNotNull(intent.data))
      val thread = checkNotNull(intent.getParcelableArrayListExtra<ConversationId>(MarkReadReceiver.THREADS_EXTRA)).single()
      assertSame(expected, owner)
      assertEquals(ConversationId.forConversation(77), thread)
      return {
        owner.withMessagesForTest {
          assertEquals(1, it.messageTable.setMessagesReadSince(thread.threadId, 101, releaseChannelId = null).size)
        }
      }
    }

    override fun close() {
      app.unregisterReceiver(this)
      pending.forEach { it.cancel() }
    }
  }
}
