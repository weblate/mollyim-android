/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import org.junit.Assert.assertEquals
import org.junit.Test

class BarkupProgressTest {
  @Test
  fun resumedOffsetsReplacePartialProgressWithoutCountingCommittedFilesTwice() {
    val plan = BarkupMediaCounter("device")
    plan.include(19000, staged = false, confirmed = false)
    plan.include(400, staged = true, confirmed = true)
    plan.include(600, staged = true, confirmed = false)
    assertEquals(600L, plan.snapshot("lan", 200).confirmed)
    assertEquals(400L, plan.snapshot("vpn", 200).remaining)
    assertEquals(500L, plan.snapshot("vpn", 100).remaining)
    plan.complete(600)
    assertEquals(BarkupProgress("device", "vpn", 19000, 1000, 1000, true), plan.snapshot("vpn", finishing = true))
  }

  @Test
  fun allMediaReusedStillNeedsSnapshotConfirmation() {
    val plan = BarkupMediaCounter("device")
    plan.include(42, staged = false, confirmed = false)
    assertEquals(BarkupProgress("device", "lan", 42, 0, 0, true), plan.snapshot("lan", finishing = true))
  }
}
