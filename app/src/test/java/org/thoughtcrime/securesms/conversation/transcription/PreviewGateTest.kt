/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import org.junit.Assert.*
import org.junit.Test

class PreviewGateTest {
  @Test fun `only the current sequence releases an outstanding preview`() {
    val gate = PreviewGate(7)
    assertFalse(gate.accept(7, 2))
    assertFalse(gate.accept(6, 1))
    assertTrue(gate.accept(7, 1))
    assertFalse(gate.accept(7, 2))
    assertFalse(gate.acknowledge(7, 2))
    assertTrue(gate.acknowledge(7, 1))
    assertTrue(gate.accept(7, 2))
    assertFalse(gate.acknowledge(6, 2))
    assertFalse(gate.acknowledge(7, 1))
    assertFalse(gate.accept(7, 3))
    assertTrue(gate.acknowledge(7, 2))
    assertFalse(gate.acknowledge(7, 2))
    assertTrue(gate.accept(7, 3))
  }

  @Test fun `unbound gate binds to first accepted service session id`() {
    val gate = PreviewGate()
    assertTrue(gate.accept(42, 1))
    assertFalse(gate.acknowledge(1, 1))
    assertTrue(gate.acknowledge(42, 1))
    assertFalse(gate.accept(43, 2))
    assertTrue(gate.accept(42, 2))
  }
}
