/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.testing

import kotlin.random.Random

/**
 * Checks a property against many generated cases, each made from its own seed.
 *
 * PR checks use the same seeds every time, so they never fail by chance. The nightly run sets
 * `COLLIE_PROPERTY_BASE` to a new number and `COLLIE_PROPERTY_RUNS` higher to look further.
 * A failure names its seed; `COLLIE_PROPERTY_SEED=<seed>` replays only that case.
 */
object Property {
  private val runs = System.getenv("COLLIE_PROPERTY_RUNS")?.toIntOrNull() ?: 300
  private val base = System.getenv("COLLIE_PROPERTY_BASE")?.toLongOrNull() ?: 0x5eed
  private val replay = System.getenv("COLLIE_PROPERTY_SEED")?.toLongOrNull()

  fun <T> check(generate: (Random) -> T, property: (T) -> Unit) {
    val seeds = replay?.let { sequenceOf(it) } ?: (0 until runs).asSequence().map { base * 1_000_003 + it }
    for (seed in seeds) {
      val case = generate(Random(seed))
      try {
        property(case)
      } catch (failure: Throwable) {
        throw AssertionError("Failed for seed $seed. Replay with COLLIE_PROPERTY_SEED=$seed\nCase: $case\n${failure.message}", failure)
      }
    }
  }
}
