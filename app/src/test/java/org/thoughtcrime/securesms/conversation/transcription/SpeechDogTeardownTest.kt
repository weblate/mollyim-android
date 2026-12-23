/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import org.junit.Assert.*
import org.junit.Test

class SpeechDogTeardownTest {
  @Test fun `only confirmed cancellation error permits teardown acknowledgement`() {
    assertTrue(teardownMayBeUnconfirmed(1))
    assertTrue(teardownMayBeUnconfirmed(3))
    assertTrue(teardownMayBeUnconfirmed(99))
    assertFalse(teardownMayBeUnconfirmed(2))
  }
}
