/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

/** Constants for the frozen im.collie.speechdog.ipc.v1 contract. */
internal object SpeechDogContract {
  const val API_VERSION_V1 = 1
  const val DEFAULT_MAX_AUDIO_BYTES = 33_554_432
  const val DEFAULT_MAX_AUDIO_SECONDS = 1_200

  const val INFO_API_VERSION = "api_version"
  const val INFO_MODEL_READY = "model_ready"
  const val INFO_MODEL_NAME = "model_name"
  const val INFO_LANGUAGES = "languages"
  const val INFO_FEATURES = "features"
  const val INFO_MAX_AUDIO_BYTES = "max_audio_bytes"
  const val INFO_MAX_AUDIO_SECONDS = "max_audio_seconds"

  const val OPTION_STREAMING = "streaming"
  const val OPTION_LANGUAGE_HINT = "language_hint"

  const val FEATURE_SEGMENTS = "segments"

  const val ERROR_FAILED = 1
  const val ERROR_CANCELLED = 2
  const val ERROR_TEARDOWN_UNCONFIRMED = 3
  const val ERROR_NO_MODEL = 4
  const val ERROR_INVALID_AUDIO = 5
  const val ERROR_BUSY = 6
  const val ERROR_UNAUTHORIZED = 7
}

/** Only cancellation error 2 confirms teardown; error 1 can also mean an unconfirmed worker. */
internal fun teardownMayBeUnconfirmed(error: Int): Boolean = error != SpeechDogContract.ERROR_CANCELLED
