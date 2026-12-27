/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.donate

import org.thoughtcrime.securesms.main.setup.ProjectLog
import java.text.NumberFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Currency
import java.util.Locale

enum class DonateFrequency { MONTHLY, ONCE }

/** The amounts, cost figures and links behind the donate screen. Update [TOOLS_USD_PER_DAY] when the real cost changes. */
object DonateOptions {
  const val TOOLS_USD_PER_DAY = 5
  const val DAYS_PER_MONTH = 30
  const val DEFAULT_AMOUNT_USD = 5
  val AMOUNTS_USD = listOf(3, 5, 10, 25)

  /** Both services accept the amount and frequency, so nobody has to pick them again in the browser. */
  fun githubUrl(baseUrl: String, amountUsd: Int, frequency: DonateFrequency): String {
    val value = if (frequency == DonateFrequency.MONTHLY) "recurring" else "one-time"
    return "$baseUrl?frequency=$value&amount=$amountUsd"
  }

  /** Liberapay only takes repeat donations. */
  fun liberapayUrl(baseUrl: String, amountUsd: Int): String = "$baseUrl?currency=USD&period=monthly&amount=$amountUsd.00"

  fun formatUsd(amountUsd: Int, locale: Locale): String {
    return NumberFormat.getCurrencyInstance(locale).apply {
      currency = Currency.getInstance("USD")
      maximumFractionDigits = 0
    }.format(amountUsd)
  }
}

/** What this edition's bundled project log says has been done, so the number is right in every release without upkeep. */
data class DonateProgress(val improvements: Int, val since: LocalDate) {
  fun sinceLabel(locale: Locale): String = since.format(DateTimeFormatter.ofPattern("LLLL yyyy", locale))

  companion object {
    /** Null when no released entries could be read. */
    fun from(notes: ProjectLog.Notes): DonateProgress? {
      val current = notes.current.takeIf { it.kind == ProjectLog.CurrentKind.RELEASE }
      val improvements = notes.history.sumOf { it.entries.size } + (current?.entries?.size ?: 0)
      val since = (notes.history.map { it.date } + listOfNotNull(current?.date)).minOrNull()
      return if (improvements > 0 && since != null) DonateProgress(improvements, since) else null
    }
  }
}
