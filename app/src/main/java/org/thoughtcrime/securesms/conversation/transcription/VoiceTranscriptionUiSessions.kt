/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

/** Conversation owners register only while their view exists. Called on the main thread at lock. */
object VoiceTranscriptionUiSessions {
  private val clearers = mutableSetOf<() -> Unit>()

  internal fun register(clear: () -> Unit) { clearers.add(clear) }
  internal fun remove(clear: () -> Unit) { clearers.remove(clear) }

  @JvmStatic fun onLock() {
    TranscriptionSessions.cancelAll()
    clearAll()
  }

  @JvmStatic fun clearAll() {
    clearers.toList().forEach { it() }
  }
}
