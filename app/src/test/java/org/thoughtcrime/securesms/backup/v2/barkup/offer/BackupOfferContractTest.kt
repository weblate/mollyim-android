/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup.offer

import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferFixtures.FakePhone
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOfferMessage.Reason
import java.io.File
import java.security.MessageDigest

/** Runs the cases of `backup-offer/v1`, copied unchanged from CollieSocket. */
class BackupOfferContractTest {
  private val fixtures = BackupOfferFixtures

  @Test
  fun `the copied contract is unchanged`() {
    val directory = File(checkNotNull(javaClass.getResource(BackupOfferFixtures.DIRECTORY)).toURI())
    val expected = fixtures.json("copy-manifest.json")["files"].associate { it["path"].asText() to it["sha256"].asText() }
    val actual = directory.walkTopDown().filter { it.isFile && it.name != "copy-manifest.json" }.associate { file ->
      file.relativeTo(directory).invariantSeparatorsPath to MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
    }
    assertEquals(expected, actual)
  }

  @Test
  fun `every message case has the contract's result`() {
    val base = fixtures.message
    val cases = fixtures.json("fixtures/message-cases.json")["cases"]
    assertEquals(41, cases.size())
    for (case in cases) {
      val name = case["name"].asText()
      val text = fixtures.change(base, fixtures.mapper.writeValueAsString(base), "\$MESSAGE", case)
      val phone = FakePhone().apply { time = case["now"]?.asLong() ?: fixtures.now }
      val result = BackupOfferGate(Any(), phone).receive(text.toByteArray(), fixtures.owner().instance)
      assertEquals(name, case["error"].textValue(), result?.name?.lowercase())
      if (result == null) {
        assertEquals(name, listOf(base["offer_id"].asText()), phone.notified)
      } else {
        assertTrue(name, phone.notified.isEmpty() && phone.seen == emptyList<Any>() && phone.highWater == 0L)
      }
    }
  }

  @Test
  fun `every offer case that concerns the form has the contract's result`() {
    // These three are about how long the sender still has. The phone checks time on the message instead.
    val senderOnly = setOf("ten seconds left", "expired", "661 seconds left")
    val cases = fixtures.json("fixtures/offer-cases.json")["cases"]
    assertEquals(83, cases.size())
    assertEquals(senderOnly, cases.filter { it["error"].textValue() != null && it.has("now") }.map { it["name"].asText() }.toSet())
    for (case in cases) {
      val name = case["name"].asText()
      val text = fixtures.change(fixtures.mapper.readTree(fixtures.line) as ObjectNode, fixtures.line, "\$OFFER", case)
      val result = try {
        BackupOfferMessage.checkOffer(text)
        null
      } catch (e: BackupOfferMessage.Rejected) {
        e.reason.name.lowercase()
      }
      assertEquals(name, case["error"].textValue().takeUnless { name in senderOnly }, result)
    }
  }

  @Test
  fun `every number has the contract's value`() {
    val vectors = fixtures.json("fixtures/confirmation-codes.json")["vectors"]
    assertTrue(vectors.size() > 1)
    for (vector in vectors) {
      BackupOfferMessage.checkOffer(vector["offer"].asText())
      assertEquals(vector["name"].asText(), vector["confirmation_code"].asText(), BackupOfferMessage.confirmationCode(vector["offer"].asText()))
    }
  }

  @Test
  fun `padding is allowed up to the size of every encrypted push`() {
    val text = fixtures.message(1)
    val padded = text.copyOf(3993).also { it.fill(' '.code.toByte(), text.size) }
    assertNull(BackupOfferGate(Any(), FakePhone()).receive(padded, fixtures.owner().instance))
    assertEquals(Reason.INVALID_MESSAGE, BackupOfferGate(Any(), FakePhone()).receive(padded + ' '.code.toByte(), fixtures.owner().instance))
  }

  @Test
  fun `only this protocol is taken out of ordinary push handling`() {
    assertTrue(BackupOfferMessage.isBackupOffer(fixtures.message(1)))
    assertTrue("a broken offer must not reach another handler", BackupOfferMessage.isBackupOffer("""{"protocol":"backup-offer/v1","protocol":"x"}""".toByteArray()))
    for (other in listOf("", "wake", "[]", "{}", """{"version":4,"kind":"wake"}""", """{"protocol":"encrypted-push/v4"}""")) {
      assertFalse(other, BackupOfferMessage.isBackupOffer(other.toByteArray()))
    }
  }
}
