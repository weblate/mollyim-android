/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.signal.buildtools

import org.junit.Assert.*
import org.junit.Test

class SpeechDogPinsTest {
  private val signer = "a".repeat(64)
  private fun metadata(s: String = signer, v: String? = "7") = buildString {
    append("signerSha256=").append(s).append('\n')
    if (v != null) append("minimumVersion=").append(v).append('\n')
  }

  @Test fun `missing and entirely empty metadata disable trust`() {
    assertEquals(SpeechDogPins.DISABLED, SpeechDogPins.parse(""))
    assertEquals(SpeechDogPins.DISABLED, SpeechDogPins.parse(metadata("", "")))
    assertEquals(SpeechDogPins.DISABLED, SpeechDogPins.parse(metadata("", null)))
  }

  @Test fun `valid signer with optional minimum version is parsed`() {
    assertEquals(SpeechDogPins(signer, 7L), SpeechDogPins.parse(metadata()))
    assertEquals(
      SpeechDogPins("391eb53010c70306c918f54d98df3a239680ab6b564ef7d2ada450334ef74962", 24L),
      SpeechDogPins.parse(metadata("391eb53010c70306c918f54d98df3a239680ab6b564ef7d2ada450334ef74962", "24"))
    )
    assertEquals(SpeechDogPins(signer, 0L), SpeechDogPins.parse(metadata(v = "")))
    assertEquals(SpeechDogPins(signer, 0L), SpeechDogPins.parse(metadata(v = "0")))
    assertEquals(SpeechDogPins(signer, 0L), SpeechDogPins.parse(metadata(v = null)))
  }

  @Test fun `partial malformed duplicate and unknown values fail closed`() {
    listOf(
      metadata("", "7"),
      metadata(signer.uppercase()),
      metadata(v = "-1"),
      metadata(v = "01"),
      metadata(v = "9223372036854775808"),
      metadata() + "signerSha256=$signer\n",
      metadata() + "apkSha256=${"b".repeat(64)}\n",
      metadata() + "extra=value\n"
    ).forEach {
      assertThrows(IllegalArgumentException::class.java) { SpeechDogPins.parse(it) }
    }
  }

  @Test fun `stable is disabled and instrumentation never falls back to release`() {
    val release = SpeechDogPins.parse(metadata())
    val dev = SpeechDogPins.parse(metadata("c".repeat(64), "2"))
    assertEquals(SpeechDogPins.DISABLED, SpeechDogPins.select(false, false, release, dev))
    assertEquals(SpeechDogPins.DISABLED, SpeechDogPins.select(false, true, release, dev))
    assertEquals(release, SpeechDogPins.select(true, false, release, dev))
    assertEquals(dev, SpeechDogPins.select(true, true, release, dev))
    assertEquals(SpeechDogPins.DISABLED, SpeechDogPins.select(true, true, release, SpeechDogPins.DISABLED))
  }

  @Test fun `development versions allow empty zero or numeric values`() {
    assertEquals(SpeechDogPins.DISABLED, SpeechDogPins.development("", ""))
    assertEquals(SpeechDogPins(signer, 0L), SpeechDogPins.development(signer, ""))
    assertEquals(SpeechDogPins(signer, 0L), SpeechDogPins.development(signer, "0"))
    assertEquals(SpeechDogPins(signer, 7L), SpeechDogPins.development(signer, "+7"))
    assertEquals(SpeechDogPins(signer, 7L), SpeechDogPins.development(signer, "007"))
    assertThrows(IllegalArgumentException::class.java) { SpeechDogPins.development(signer, "-1") }
    assertThrows(IllegalArgumentException::class.java) { SpeechDogPins.development("", "1") }
    assertThrows(IllegalArgumentException::class.java) { SpeechDogPins.parse(metadata(v = "+7")) }
    assertThrows(IllegalArgumentException::class.java) { SpeechDogPins.parse(metadata(v = "007")) }
  }
}
