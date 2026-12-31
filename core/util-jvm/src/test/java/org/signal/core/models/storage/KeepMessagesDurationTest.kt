/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.core.models.storage

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isLessThan
import assertk.assertions.isNotEqualTo
import assertk.assertions.isTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.TimeUnit

class KeepMessagesDurationTest {

  @Test
  fun `valid custom day counts stay below Long MAX_VALUE and distinct from FOREVER`() {
    for (days in listOf(1, 14, 365_000, KeepMessagesDuration.MAX_CUSTOM_DAYS)) {
      assertThat(KeepMessagesDuration.isValidCustomDays(days)).isTrue()
      val custom = KeepMessagesDuration.Custom(days)
      assertThat(custom.duration).isEqualTo(TimeUnit.DAYS.toMillis(days.toLong()))
      assertThat(custom.duration).isLessThan(Long.MAX_VALUE)
      assertThat(custom.duration).isNotEqualTo(KeepMessagesDuration.FOREVER.duration)
      assertThat(custom.trimId).isLessThan(-1)
    }
  }

  @Test
  fun `out of range custom day counts are rejected`() {
    val invalidDays = listOf(
      0,
      -1,
      Int.MIN_VALUE,
      KeepMessagesDuration.MAX_CUSTOM_DAYS + 1,
      106_751_992,
      Int.MAX_VALUE
    )

    for (days in invalidDays) {
      assertThat(KeepMessagesDuration.isValidCustomDays(days)).isFalse()
      assertThrows(IllegalArgumentException::class.java) {
        KeepMessagesDuration.Custom(days)
      }
    }
  }

  @Test
  fun `trimBeforeDate never underflows negative even for large valid custom day counts`() {
    val now = 1_798_500_000_000L

    assertThat(KeepMessagesDuration.FOREVER.trimBeforeDate(now)).isEqualTo(0L)
    assertThat(KeepMessagesDuration.THIRTY_DAYS.trimBeforeDate(now)).isEqualTo(now - KeepMessagesDuration.THIRTY_DAYS.duration)
    assertThat(KeepMessagesDuration.Custom(365_000).trimBeforeDate(now)).isEqualTo(0L)
    assertThat(KeepMessagesDuration.Custom(KeepMessagesDuration.MAX_CUSTOM_DAYS).trimBeforeDate(now)).isEqualTo(0L)
    assertThat(KeepMessagesDuration.Custom(KeepMessagesDuration.MAX_CUSTOM_DAYS).trimBeforeDate(0L)).isGreaterThanOrEqualTo(0L)
  }
}
