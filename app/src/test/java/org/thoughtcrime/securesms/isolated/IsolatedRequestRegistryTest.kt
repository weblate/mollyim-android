/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.isolated

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class IsolatedRequestRegistryTest {
  @Test
  fun rejectsWhenLockedOrStaleGeneration() {
    var locked = true
    var generation = 5L
    val registry = IsolatedRequestRegistry(
      maxConcurrent = 1,
      isVaultLocked = { locked },
      currentLockGeneration = { generation }
    )

    try {
      registry.register(5L) { false }
      fail("Expected IOException when vault is locked")
    } catch (_: IOException) {
      // Expected
    }

    locked = false
    try {
      registry.register(4L) { false }
      fail("Expected IOException on stale lock generation")
    } catch (_: IOException) {
      // Expected
    }
  }

  @Test
  fun revokeAllCancelsRegisteredHandlesImmediately() {
    val registry = IsolatedRequestRegistry(
      maxConcurrent = 2,
      isVaultLocked = { false },
      currentLockGeneration = { 1L }
    )

    val hookFired = AtomicBoolean(false)
    val handle = registry.register(1L) { false }
    handle.addCancelHook { hookFired.set(true) }

    registry.revokeAll()

    assertTrue(handle.isCancelled())
    assertTrue(hookFired.get())
    handle.close()
  }
}
