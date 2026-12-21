/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.signal.buildtools

import org.junit.Assert.*
import org.junit.Test

class ScribePinsTest {
  private val signer = "a".repeat(64)
  private val apk = "b".repeat(64)
  private fun metadata(s: String = signer, a: String = apk, v: String = "7") = "signerSha256=$s\napkSha256=$a\nminimumVersion=$v\n"

  @Test fun `missing and entirely empty metadata disable trust`() {
    assertEquals(ScribePins.DISABLED, ScribePins.parse(""))
    assertEquals(ScribePins.DISABLED, ScribePins.parse(metadata("", "", "")))
  }

  @Test fun `valid tuple is parsed`() {
    assertEquals(ScribePins(signer, apk, 7), ScribePins.parse(metadata()))
  }

  @Test fun `partial malformed duplicate and unknown values fail closed`() {
    listOf("signerSha256=$signer", metadata("", apk, "7"), metadata(signer.uppercase()),
      metadata(a = "x"), metadata(v = "0"), metadata(v = "01"), metadata(v = "9223372036854775808"),
      metadata() + "signerSha256=$signer\n", metadata() + "extra=value\n").forEach {
      assertThrows(IllegalArgumentException::class.java) { ScribePins.parse(it) }
    }
  }

  @Test fun `stable is disabled and instrumentation never falls back to release`() {
    val release = ScribePins.parse(metadata())
    val dev = ScribePins.parse(metadata("c".repeat(64), "d".repeat(64), "2"))
    assertEquals(ScribePins.DISABLED, ScribePins.select(false, false, release, dev))
    assertEquals(ScribePins.DISABLED, ScribePins.select(false, true, release, dev))
    assertEquals(release, ScribePins.select(true, false, release, dev))
    assertEquals(dev, ScribePins.select(true, true, release, dev))
    assertEquals(ScribePins.DISABLED, ScribePins.select(true, true, release, ScribePins.DISABLED))
  }

  @Test fun `development versions retain their existing numeric parsing`() {
    assertEquals(ScribePins(signer, apk, 7), ScribePins.development(signer, apk, "+7"))
    assertEquals(ScribePins(signer, apk, 7), ScribePins.development(signer, apk, "007"))
    assertThrows(IllegalArgumentException::class.java) { ScribePins.parse(metadata(v = "+7")) }
    assertThrows(IllegalArgumentException::class.java) { ScribePins.parse(metadata(v = "007")) }
  }
}
