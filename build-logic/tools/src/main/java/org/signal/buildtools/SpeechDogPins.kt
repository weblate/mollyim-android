/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.signal.buildtools

/** Public release identity; an empty tuple disables companion trust. */
data class SpeechDogPins(val signer: String, val apk: String, val minimumVersion: Long) {
  companion object {
    val DISABLED = SpeechDogPins("", "", 0)
    private val digest = Regex("[0-9a-f]{64}")
    private val keys = setOf("signerSha256", "apkSha256", "minimumVersion")

    fun parse(text: String): SpeechDogPins {
      val values = mutableMapOf<String, String>()
      text.lineSequence().map(String::trim).filter { it.isNotEmpty() && !it.startsWith('#') }.forEach { line ->
        val parts = line.split('=', limit = 2)
        require(parts.size == 2 && parts[0] in keys && values.put(parts[0], parts[1]) == null) { "Invalid SpeechDog pin metadata" }
      }
      if (values.isEmpty()) return DISABLED
      require(values.keys == keys) { "Incomplete SpeechDog pin metadata" }
      val signer = values.getValue("signerSha256")
      val apk = values.getValue("apkSha256")
      val version = values.getValue("minimumVersion")
      if (signer.isEmpty() && apk.isEmpty() && version.isEmpty()) return DISABLED
      val number = version.toLongOrNull()
      require(digest.matches(signer) && digest.matches(apk) && number != null && number > 0 && version == number.toString()) { "Invalid SpeechDog pin metadata" }
      return SpeechDogPins(signer, apk, number)
    }

    fun select(beta: Boolean, instrumentation: Boolean, release: SpeechDogPins, development: SpeechDogPins): SpeechDogPins =
      if (!beta) DISABLED else if (instrumentation) development else release

    fun development(signer: String, apk: String, version: String): SpeechDogPins {
      if (signer.isEmpty() && apk.isEmpty() && version.isEmpty()) return DISABLED
      val number = version.toLongOrNull()
      require(digest.matches(signer) && digest.matches(apk) && number != null && number > 0) { "Invalid SpeechDog development pins" }
      return SpeechDogPins(signer, apk, number)
    }
  }
}
