/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.signal.buildtools

import org.junit.Assert.*
import org.junit.Test

class SpeechDogPinsTest {
  private val signer = "a".repeat(64)
  private val apk = "b".repeat(64)
  private fun metadata(s: String = signer, a: String = apk, v: String = "7") = "signerSha256=$s\napkSha256=$a\nminimumVersion=$v\n"

  @Test fun `missing and entirely empty metadata disable trust`() {
    assertEquals(SpeechDogPins.DISABLED, SpeechDogPins.parse(""))
    assertEquals(SpeechDogPins.DISABLED, SpeechDogPins.parse(metadata("", "", "")))
  }

  @Test fun `valid tuple is parsed`() {
    assertEquals(SpeechDogPins(signer, apk, 7), SpeechDogPins.parse(metadata()))
  }

  @Test fun `partial malformed duplicate and unknown values fail closed`() {
    listOf("signerSha256=$signer", metadata("", apk, "7"), metadata(signer.uppercase()),
      metadata(a = "x"), metadata(v = "0"), metadata(v = "01"), metadata(v = "9223372036854775808"),
      metadata() + "signerSha256=$signer\n", metadata() + "extra=value\n").forEach {
      assertThrows(IllegalArgumentException::class.java) { SpeechDogPins.parse(it) }
    }
  }

  @Test fun `stable is disabled and instrumentation never falls back to release`() {
    val release = SpeechDogPins.parse(metadata())
    val dev = SpeechDogPins.parse(metadata("c".repeat(64), "d".repeat(64), "2"))
    assertEquals(SpeechDogPins.DISABLED, SpeechDogPins.select(false, false, release, dev))
    assertEquals(SpeechDogPins.DISABLED, SpeechDogPins.select(false, true, release, dev))
    assertEquals(release, SpeechDogPins.select(true, false, release, dev))
    assertEquals(dev, SpeechDogPins.select(true, true, release, dev))
    assertEquals(SpeechDogPins.DISABLED, SpeechDogPins.select(true, true, release, SpeechDogPins.DISABLED))
  }

  @Test fun `development versions retain their existing numeric parsing`() {
    assertEquals(SpeechDogPins(signer, apk, 7), SpeechDogPins.development(signer, apk, "+7"))
    assertEquals(SpeechDogPins(signer, apk, 7), SpeechDogPins.development(signer, apk, "007"))
    assertThrows(IllegalArgumentException::class.java) { SpeechDogPins.parse(metadata(v = "+7")) }
    assertThrows(IllegalArgumentException::class.java) { SpeechDogPins.parse(metadata(v = "007")) }
  }
}
