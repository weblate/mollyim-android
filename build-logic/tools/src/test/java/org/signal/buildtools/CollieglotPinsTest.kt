/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.signal.buildtools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CollieglotPinsTest {
  private val signer = "a".repeat(64)
  private fun metadata(s: String = signer, v: String? = "41") = buildString {
    append("signerSha256=").append(s).append('\n')
    if (v != null) append("minimumVersion=").append(v).append('\n')
  }

  @Test fun `missing and entirely empty metadata disable trust`() {
    assertEquals(CollieglotPins.DISABLED, CollieglotPins.parse(""))
    assertEquals(CollieglotPins.DISABLED, CollieglotPins.parse(metadata("", "")))
    assertEquals(CollieglotPins.DISABLED, CollieglotPins.parse(metadata("", null)))
  }

  @Test fun `valid signer with optional minimum version is parsed`() {
    assertEquals(CollieglotPins(signer, 41L), CollieglotPins.parse(metadata()))
    assertEquals(
      CollieglotPins("1bbe9d70013539dfa950f6042169b28c832cad61cd0dc547573cbdfe92c4ce25", 41L),
      CollieglotPins.parse(metadata("1bbe9d70013539dfa950f6042169b28c832cad61cd0dc547573cbdfe92c4ce25", "41"))
    )
    assertEquals(CollieglotPins(signer, 0L), CollieglotPins.parse(metadata(v = "")))
    assertEquals(CollieglotPins(signer, 0L), CollieglotPins.parse(metadata(v = "0")))
    assertEquals(CollieglotPins(signer, 0L), CollieglotPins.parse(metadata(v = null)))
  }

  @Test fun `partial malformed duplicate and unknown values fail closed`() {
    listOf(
      metadata("", "41"),
      metadata(signer.uppercase()),
      metadata(v = "-1"),
      metadata(v = "041"),
      metadata(v = "9223372036854775808"),
      metadata() + "signerSha256=$signer\n",
      metadata() + "apkSha256=${"b".repeat(64)}\n",
      metadata() + "extra=value\n"
    ).forEach {
      assertThrows(IllegalArgumentException::class.java) { CollieglotPins.parse(it) }
    }
  }

  @Test fun `selection disables stable and unprepared beta and never falls back to release for instrumentation`() {
    val release = CollieglotPins.parse(metadata())
    val dev = CollieglotPins.parse(metadata("c".repeat(64), "2"))
    assertEquals(CollieglotPins.DISABLED, CollieglotPins.select(beta = false, instrumentation = false, releasePrepared = true, release = release, development = dev))
    assertEquals(CollieglotPins.DISABLED, CollieglotPins.select(beta = false, instrumentation = true, releasePrepared = false, release = release, development = dev))
    assertEquals(CollieglotPins.DISABLED, CollieglotPins.select(beta = true, instrumentation = false, releasePrepared = false, release = release, development = dev))
    assertEquals(release, CollieglotPins.select(beta = true, instrumentation = false, releasePrepared = true, release = release, development = dev))
    assertEquals(dev, CollieglotPins.select(beta = true, instrumentation = true, releasePrepared = false, release = release, development = dev))
    assertEquals(CollieglotPins.DISABLED, CollieglotPins.select(beta = true, instrumentation = true, releasePrepared = false, release = release, development = CollieglotPins.DISABLED))
  }

  @Test fun `development versions allow empty zero or numeric values`() {
    assertEquals(CollieglotPins.DISABLED, CollieglotPins.development("", ""))
    assertEquals(CollieglotPins(signer, 0L), CollieglotPins.development(signer, ""))
    assertEquals(CollieglotPins(signer, 0L), CollieglotPins.development(signer, "0"))
    assertEquals(CollieglotPins(signer, 41L), CollieglotPins.development(signer, "+41"))
    assertEquals(CollieglotPins(signer, 41L), CollieglotPins.development(signer, "0041"))
    assertThrows(IllegalArgumentException::class.java) { CollieglotPins.development(signer, "-1") }
    assertThrows(IllegalArgumentException::class.java) { CollieglotPins.development("", "1") }
    assertThrows(IllegalArgumentException::class.java) { CollieglotPins.parse(metadata(v = "+41")) }
    assertThrows(IllegalArgumentException::class.java) { CollieglotPins.parse(metadata(v = "0041")) }
  }
}
