/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.main.setup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.main.setup.BackupHealth.GRACE_MS
import org.thoughtcrime.securesms.main.setup.BackupHealth.Method

class BackupHealthTest {

  private val now = 1_800_000_000_000L
  private val healthy = Method(failed = false, lastSuccessMs = now - 1)

  private fun isFailing(vararg methods: Method) = BackupHealth.isFailing(methods.toList(), now)

  @Test
  fun `no backups, or old ones that did not fail, are not a failure`() {
    assertFalse(isFailing())
    assertFalse(isFailing(healthy))
    assertFalse(isFailing(Method(failed = false, lastSuccessMs = now - 10 * GRACE_MS)))
  }

  @Test
  fun `a failure shows once there has been no good backup for three days`() {
    assertFalse(isFailing(Method(failed = true, lastSuccessMs = now - GRACE_MS + 1)))
    assertTrue(isFailing(Method(failed = true, lastSuccessMs = now - GRACE_MS)))
  }

  @Test
  fun `a backup that never worked shows as soon as it fails`() {
    assertTrue(isFailing(Method(failed = true, lastSuccessMs = 0)))
  }

  @Test
  fun `a backup that retries for three days counts, a new attempt after a quiet week does not`() {
    val lastWeek = now - 7 * GRACE_MS
    assertTrue(isFailing(Method(failed = false, lastSuccessMs = lastWeek, tryingSinceMs = now - GRACE_MS)))
    assertFalse(isFailing(Method(failed = false, lastSuccessMs = lastWeek, tryingSinceMs = now - 1)))
  }

  @Test
  fun `one working backup does not hide another that stopped`() {
    assertTrue(isFailing(healthy, Method(failed = true, lastSuccessMs = 0)))
  }
}
