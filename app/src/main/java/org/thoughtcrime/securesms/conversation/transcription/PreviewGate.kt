/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

/** Caller serializes access with the binding lock. */
internal class PreviewGate(private val sessionId: Long = 0) {
  private var last = 0L
  private var outstanding = 0L

  fun accept(sequence: Long): Boolean {
    if (outstanding != 0L || last == Long.MAX_VALUE || sequence != last + 1) return false
    last = sequence
    outstanding = sequence
    return true
  }

  fun acknowledge(sessionId: Long, sequence: Long): Boolean {
    if (sessionId != this.sessionId || sequence <= 0 || outstanding != sequence) return false
    outstanding = 0
    return true
  }
}
