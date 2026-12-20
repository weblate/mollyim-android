/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.v2.barkup

import kotlinx.coroutines.flow.MutableStateFlow

/** Counts for one encrypted media plan. Offsets are absolute so a retry never adds bytes twice. */
internal data class BarkupProgress(
  val enrollmentId: String,
  val route: String,
  val reused: Long,
  val incremental: Long,
  val confirmed: Long,
  val finishing: Boolean = false
) {
  val total: Long get() = reused + incremental
  val remaining: Long get() = incremental - confirmed

  companion object {
    val latest = MutableStateFlow<BarkupProgress?>(null)
  }
}

internal class BarkupMediaCounter(private val enrollmentId: String) {
  private var reused = 0L
  private var incremental = 0L
  private var committed = 0L

  fun include(length: Long, staged: Boolean, confirmed: Boolean) {
    if (staged) {
      incremental += length
      if (confirmed) complete(length)
    } else {
      reused += length
    }
  }

  fun complete(length: Long) {
    committed += length
  }

  fun snapshot(route: String, offset: Long = 0, finishing: Boolean = false): BarkupProgress =
    BarkupProgress(enrollmentId, route, reused, incremental, committed + offset, finishing)
}
