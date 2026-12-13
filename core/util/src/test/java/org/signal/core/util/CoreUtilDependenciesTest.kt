/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.core.util

import org.junit.Assert.assertEquals
import org.junit.Test

class CoreUtilDependenciesTest {
  @Test
  fun `a build without a timestamp is as old as the default`() {
    assertEquals(5_000L, buildInfo(timestamp = 0L).buildTimestampOrDefault(5_000L))
  }

  @Test
  fun `a release build keeps its own timestamp`() {
    assertEquals(1_000L, buildInfo(timestamp = 1_000L).buildTimestampOrDefault(5_000L))
  }

  private fun buildInfo(timestamp: Long) = CoreUtilDependencies.BuildInfo(canonicalVersionCode = 1, buildTimestamp = timestamp, managesAppUpdates = false)
}
