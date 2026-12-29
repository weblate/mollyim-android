/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.signal.buildtools

/** Public release identity; an empty signer disables companion trust. */
data class CollieglotPins(val signer: String, val minimumVersion: Long = 0L) {
  companion object {
    val DISABLED = CollieglotPins("", 0L)
    private val digest = Regex("[0-9a-f]{64}")
    private val keys = setOf("signerSha256", "minimumVersion")

    fun parse(text: String): CollieglotPins {
      val values = mutableMapOf<String, String>()
      text.lineSequence().map(String::trim).filter { it.isNotEmpty() && !it.startsWith('#') }.forEach { line ->
        val parts = line.split('=', limit = 2)
        require(parts.size == 2 && parts[0] in keys && values.put(parts[0], parts[1]) == null) { "Invalid Collieglot pin metadata" }
      }
      if (values.isEmpty()) return DISABLED
      val signer = values["signerSha256"].orEmpty()
      val version = values["minimumVersion"].orEmpty()
      if (signer.isEmpty()) {
        require(version.isEmpty()) { "Invalid Collieglot pin metadata" }
        return DISABLED
      }
      val number = if (version.isEmpty()) 0L else version.toLongOrNull()
      require(digest.matches(signer) && number != null && number >= 0L && (version.isEmpty() || version == number.toString())) {
        "Invalid Collieglot pin metadata"
      }
      return CollieglotPins(signer, number)
    }

    fun select(
      beta: Boolean,
      instrumentation: Boolean,
      releasePrepared: Boolean,
      release: CollieglotPins,
      development: CollieglotPins
    ): CollieglotPins = when {
      !beta -> DISABLED
      instrumentation -> development
      releasePrepared -> release
      else -> DISABLED
    }

    fun development(signer: String, version: String = ""): CollieglotPins {
      if (signer.isEmpty() && version.isEmpty()) return DISABLED
      val number = if (version.isEmpty()) 0L else version.toLongOrNull()
      require(digest.matches(signer) && number != null && number >= 0L) { "Invalid Collieglot development pins" }
      return CollieglotPins(signer, number)
    }
  }
}
