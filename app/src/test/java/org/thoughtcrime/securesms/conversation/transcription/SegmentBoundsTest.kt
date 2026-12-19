/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import org.junit.Assert.*
import org.junit.Test

class SegmentBoundsTest {
  @Test fun `allows overlapping segments but rejects invalid timestamps and oversized UTF-8`() {
    val bounds = SegmentBounds()
    assertTrue(bounds.accept(10, 30, "first"))
    assertTrue(bounds.accept(20, 40, "second"))
    assertFalse(bounds.accept(19, 40, "out of order"))
    assertFalse(bounds.accept(30, 1_200_001, "too long"))
    assertFalse(bounds.accept(30, 40, "é".repeat(2049)))
    assertTrue(bounds.accept(30, 40, "valid"))
  }

  @Test fun `bounds total bytes and number of callbacks`() {
    val bytes = SegmentBounds()
    repeat(64) { assertTrue(bytes.accept(0, 0, "x".repeat(4096))) }
    assertFalse(bytes.accept(0, 0, "x"))
    val count = SegmentBounds()
    repeat(4096) { assertTrue(count.accept(0, 0, "")) }
    assertFalse(count.accept(0, 0, ""))
  }
}
