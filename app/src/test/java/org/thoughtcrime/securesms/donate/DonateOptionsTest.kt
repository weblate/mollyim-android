/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.donate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.thoughtcrime.securesms.main.setup.ProjectLog
import java.time.LocalDate
import java.util.Locale

class DonateOptionsTest {
  private val older = "version: 1.0.0-1\ndate: 2026-11-04\n\nOne.\n\nTwo."
  private val newer = "version: 1.0.0-2\ndate: 2026-12-01\n\nThree."

  @Test
  fun `links carry the chosen amount and frequency`() {
    assertEquals("https://g?frequency=recurring&amount=10", DonateOptions.githubUrl("https://g", 10, DonateFrequency.MONTHLY))
    assertEquals("https://g?frequency=one-time&amount=10", DonateOptions.githubUrl("https://g", 10, DonateFrequency.ONCE))
    assertEquals("https://l?currency=USD&period=monthly&amount=10.00", DonateOptions.liberapayUrl("https://l", 10))
  }

  @Test
  fun `progress counts the installed release and history from the first release`() {
    val notes = ProjectLog.notes(listOf(older, newer), emptyList(), "1.0.0-2", prepared = true)
    assertEquals(DonateProgress(3, LocalDate.of(2026, 11, 4)), DonateProgress.from(notes))
    assertEquals("November 2026", DonateProgress.from(notes)?.sinceLabel(Locale.US))
  }

  @Test
  fun `unreleased work is not counted`() {
    val notes = ProjectLog.notes(listOf(older), listOf("Pending."), "dev", prepared = false)
    assertEquals(2, DonateProgress.from(notes)?.improvements)
  }

  @Test
  fun `no number is claimed when the log is unavailable`() {
    val current = ProjectLog.Current("1.0.0", ProjectLog.CurrentKind.UNAVAILABLE, emptyList())
    assertNull(DonateProgress.from(ProjectLog.Notes(current, emptyList())))
  }
}
