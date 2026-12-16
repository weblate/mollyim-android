/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.testing.Property
import kotlin.random.Random

/**
 * Generated sequences of cancel/authorize operations and gate-callback races against
 * [PassphraseAttempt], verifying mutual exclusion between cancellation and durable wrapper switch.
 */
class PassphraseAttemptPropertyTest {

  private enum class Op {
    CANCEL,
    AUTHORIZE,
    CHECK_CANCELLED
  }

  private enum class HookRace {
    NONE,
    CANCEL_IN_BEFORE_DECISION,
    CANCEL_IN_DECISION_GATE,
    CANCEL_IN_AFTER_AUTHORIZATION
  }

  private data class Scenario(
    val hookRace: HookRace,
    val ops: List<Op>
  )

  private fun scenario(random: Random): Scenario {
    val length = random.nextInt(1, 20)
    return Scenario(
      hookRace = HookRace.entries.random(random),
      ops = List(length) { Op.entries.random(random) }
    )
  }

  @Test
  fun `cancel and authorizeDurableSwitch never both win across arbitrary interleavings`() =
    Property.check(::scenario) { s ->
      var cancelWonCount = 0
      var switchWonCount = 0
      var observedCancelled = false
      var hookFired = false

      lateinit var attempt: PassphraseAttempt
      val beforeHook = Runnable {
        if (s.hookRace == HookRace.CANCEL_IN_BEFORE_DECISION && !hookFired) {
          hookFired = true
          if (attempt.cancel()) cancelWonCount++
        }
      }
      val afterHook = Runnable {
        if (s.hookRace == HookRace.CANCEL_IN_AFTER_AUTHORIZATION && !hookFired) {
          hookFired = true
          if (attempt.cancel()) cancelWonCount++
        }
      }
      val gateHook = Runnable {
        if (s.hookRace == HookRace.CANCEL_IN_DECISION_GATE && !hookFired) {
          hookFired = true
          if (attempt.cancel()) cancelWonCount++
        }
      }
      attempt = PassphraseAttempt(beforeHook, afterHook)

      for (op in s.ops) {
        when (op) {
          Op.CANCEL -> {
            if (attempt.cancel()) cancelWonCount++
            assertTrue("cancel() must leave isCancelled() == true", attempt.isCancelled())
            observedCancelled = true
          }
          Op.AUTHORIZE -> {
            val won = attempt.authorizeDurableSwitch(gateHook)
            if (won) switchWonCount++
            if (observedCancelled) {
              assertFalse("authorizeDurableSwitch() must not win after cancellation", won)
            }
          }
          Op.CHECK_CANCELLED -> {
            val now = attempt.isCancelled()
            if (observedCancelled) {
              assertTrue("isCancelled() must be monotonic once true", now)
            }
            if (now) observedCancelled = true
          }
        }
        assertTrue(
          "at most one of cancel ($cancelWonCount) or durable switch ($switchWonCount) may win",
          cancelWonCount + switchWonCount <= 1
        )
      }

      if (s.ops.contains(Op.CANCEL) || s.ops.contains(Op.AUTHORIZE)) {
        assertEquals(
          "a non-empty sequence with cancel or authorize must have exactly one winner",
          1,
          cancelWonCount + switchWonCount
        )
      }
      if (s.hookRace == HookRace.CANCEL_IN_AFTER_AUTHORIZATION && switchWonCount == 1) {
        assertTrue(
          "cancel during afterSwitchAuthorization must mark the completed switch stale",
          attempt.isCancelled()
        )
      }
    }
}
