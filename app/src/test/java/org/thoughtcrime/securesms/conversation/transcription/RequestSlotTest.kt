/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestSlotTest {
  @Test fun delayedCallbackCannotClaimNewRequest() {
    val slot = RequestSlot()
    val firstRequest = slot.reserve()
    assertTrue(slot.completeSubmission(11L))
    slot.clear()
    val secondRequest = slot.reserve()
    assertNotEquals(firstRequest, secondRequest)
    assertFalse(slot.matches(11L))
    assertTrue(slot.completeSubmission(12L))
    assertTrue(slot.matches(12L))
    assertFalse(slot.matches(13L))
  }
}
