/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup.offer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferFixtures.FakePhone
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferFixtures.expiresAt
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferFixtures.message
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferFixtures.now
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferFixtures.number
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferFixtures.offerId
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferFixtures.owner
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferFixtures.wrongNumber
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferGate.Confirmation
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferGate.Ended
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferGate.Opened
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferMessage.Reason

/** The phone rules of `backup-offer/v1`, in the order of `phone_states` in the contract's checker. */
class BackupOfferGateTest {
  private val phone = FakePhone()
  private val gate = BackupOfferGate(Any(), phone)
  private val screen = Any()
  private var connection = "old connection"

  private fun receive(index: Int): Reason? = gate.receive(message(index), owner().instance)

  private fun show(index: Int) {
    assertNull(receive(index))
    assertTrue(gate.open(offerId(index), screen) is Opened.Showing)
  }

  private fun confirm(index: Int, entry: String = number): Confirmation = gate.confirm(offerId(index), entry)

  private fun accept(index: Int): BackupOfferGate.Attempt {
    show(index)
    return (confirm(index) as Confirmation.Accepted).attempt
  }

  private fun finish(attempt: BackupOfferGate.Attempt, server: String): Boolean = gate.finish(attempt) {
    connection = server
    true
  }

  private fun assertGone(index: Int, why: Ended = Ended.GONE) {
    assertEquals(why, (confirm(index) as Confirmation.Unavailable).why)
    assertEquals(Ended.GONE, (gate.open(offerId(index), screen) as Opened.Unavailable).why)
  }

  @Test
  fun `the right number stores the new connection only after the server answered`() {
    val attempt = accept(1)
    assertEquals("old connection", connection)
    assertEquals(Reason.BUSY, receive(2))
    assertTrue(finish(attempt, "new connection"))
    assertEquals("new connection", connection)
    assertGone(1)
    assertFalse("the same answer again", finish(attempt, "again"))
  }

  @Test
  fun `a repeated offer is dropped, also after a restart, until it has expired`() {
    accept(1).let(gate::cancel)
    assertEquals(Reason.DUPLICATE, receive(1))
    val restarted = BackupOfferGate(Any(), phone)
    assertEquals(Reason.DUPLICATE, restarted.receive(message(1), owner().instance))
    phone.time = expiresAt
    assertEquals(Reason.EXPIRED, receive(1))
  }

  @Test
  fun `a clock that was set back is refused and ends an open request`() {
    show(1)
    phone.time = now - 1
    assertEquals(Reason.CLOCK_ROLLBACK, receive(2))
    assertGone(1)
  }

  @Test
  fun `an open request is never replaced, but a waiting one is`() {
    show(1)
    assertEquals(Reason.BUSY, receive(2))
    gate.hide(offerId(1), screen)
    assertNull(receive(3))
    assertGone(1)
    assertEquals(Ended.GONE, (confirm(3) as Confirmation.Unavailable).why)
    assertTrue("opening another ID must not touch the waiting offer", gate.open(offerId(3), screen) is Opened.Showing)
    assertTrue(confirm(3) is Confirmation.Accepted)
  }

  @Test
  fun `a closed screen does not hide the request from the screen that opened it again`() {
    show(1)
    val next = Any()
    assertTrue(gate.open(offerId(1), next) is Opened.Showing)
    gate.hide(offerId(1), screen)
    assertEquals("the request is still on screen", Reason.BUSY, receive(2))
    assertEquals(2, (confirm(1, wrongNumber) as Confirmation.WrongNumber).triesLeft)
    gate.hide(offerId(1), next)
    assertNull(receive(3))
  }

  @Test
  fun `the notification stays only as long as its offer`() {
    show(1)
    assertTrue(phone.notificationVisible)
    gate.decline(offerId(1))
    assertFalse(phone.notificationVisible)
    assertGone(1)
    assertNull(receive(2))
    gate.open(offerId(1), screen)
    assertTrue("an old notification must not remove the newer one", phone.notificationVisible)
  }

  @Test
  fun `only six ASCII digits count as a try`() {
    show(1)
    for (entry in listOf("", number.dropLast(1), number + "0", " " + number.drop(1), "\u0661".repeat(6))) {
      repeat(3) { assertEquals(Confirmation.NotSixDigits, confirm(1, entry)) }
    }
    assertTrue(confirm(1) is Confirmation.Accepted)
  }

  @Test
  fun `closing the request does not give new tries`() {
    show(1)
    for (left in listOf(2, 1)) {
      assertEquals(left, (confirm(1, wrongNumber) as Confirmation.WrongNumber).triesLeft)
      gate.hide(offerId(1), screen)
      gate.open(offerId(1), screen)
    }
    assertEquals(Ended.WRONG_NUMBERS, (confirm(1, wrongNumber) as Confirmation.Unavailable).why)
    assertGone(1)
    assertEquals(Reason.DUPLICATE, receive(1))
  }

  @Test
  fun `the third try may still be right`() {
    show(1)
    repeat(2) { confirm(1, wrongNumber) }
    assertTrue(confirm(1) is Confirmation.Accepted)
  }

  @Test
  fun `a late confirmation is expired`() {
    show(1)
    phone.time = expiresAt
    assertGone(1, Ended.EXPIRED)
  }

  @Test
  fun `a locked app drops offers and forgets the request`() {
    phone.locked = true
    assertEquals(Reason.LOCKED, receive(1))
    assertEquals(emptyList<Any>(), phone.seen)

    phone.locked = false
    show(1)
    gate.cancelAll()
    assertGone(1)
  }

  @Test
  fun `requests can be turned off`() {
    show(1)
    gate.declineWaiting()
    phone.allowed = false
    assertGone(1)
    assertEquals(Reason.REQUESTS_OFF, receive(2))
  }

  @Test
  fun `nothing is shown when the offer could not be recorded`() {
    phone.canSave = false
    assertEquals(Reason.NOT_SAVED, receive(1))
    phone.canSave = true
    phone.seen = null
    assertEquals(Reason.NOT_SAVED, receive(1))
    phone.seen = emptyList()
    phone.highWater = null
    assertEquals(Reason.NOT_SAVED, receive(1))
    assertTrue(phone.notified.isEmpty())
  }

  @Test
  fun `a full list drops new offers until old ones have expired`() {
    repeat(32) { assertNull(receive(it)) }
    assertEquals(Reason.TOO_MANY_OFFERS, receive(32))
    assertEquals(32, phone.seen?.size)
  }

  @Test
  fun `an attempt that was cancelled and restored cannot store anything`() {
    val changes = listOf(
      owner("account:2"),
      owner().copy(receiverId = offerId(99)),
      owner().copy(epoch = owner().epoch + 1),
      owner().copy(importId = offerId(98)),
      null
    )
    changes.forEachIndexed { index, changed ->
      connection = "old connection"
      val cancelled = accept(10 + 2 * index)
      phone.currentOwner = changed
      gate.cancelAll()
      assertFalse(finish(cancelled, "first server"))

      phone.currentOwner = owner()
      assertFalse("changed and changed back", finish(cancelled, "first server"))
      assertEquals(Ended.GONE, assertThrows(BackupOfferGate.AttemptEnded::class.java) { gate.checkBeforeNetwork(cancelled) }.why)

      val newer = accept(11 + 2 * index)
      assertFalse("a late answer", finish(cancelled, "first server"))
      gate.cancel(cancelled)
      gate.checkBeforeNetwork(newer)
      assertEquals("old connection", connection)
      assertTrue("a late answer must not end the newer attempt", finish(newer, "second server"))
      assertEquals("second server", connection)
    }
  }

  @Test
  fun `an owner that differs is refused even if nobody announced the change`() {
    show(1)
    phone.currentOwner = owner("account:2")
    assertGone(1)

    phone.currentOwner = owner()
    val attempt = accept(2)
    phone.currentOwner = owner("account:2")
    assertFalse(finish(attempt, "first server"))
    phone.currentOwner = owner()
    assertFalse(finish(attempt, "first server"))
    assertEquals("old connection", connection)
  }

  @Test
  fun `the network is not used after the offer expired`() {
    val attempt = accept(1)
    gate.checkBeforeNetwork(attempt)
    phone.time = expiresAt
    assertEquals(Ended.EXPIRED, assertThrows(BackupOfferGate.AttemptEnded::class.java) { gate.checkBeforeNetwork(attempt) }.why)
    assertFalse(finish(attempt, "first server"))
  }

  @Test
  fun `a failed attempt keeps the old connection and frees the phone`() {
    val attempt = accept(1)
    assertFalse(gate.finish(attempt) { false })
    assertEquals("old connection", connection)
    assertNull(receive(2))
  }
}
