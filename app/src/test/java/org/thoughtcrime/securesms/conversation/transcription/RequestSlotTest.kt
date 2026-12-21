/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestSlotTest {
  @Test fun delayedCallbackCannotClaimNewRequest() {
    val slot = RequestSlot()
    val cancelled = slot.reserve()
    slot.clear()
    val replacement = slot.reserve()
    assertNotEquals(cancelled, replacement)
    assertFalse(slot.matches(cancelled))
    assertTrue(slot.matches(replacement))
  }
}
