/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

/** Enforces the companion's opt-in streaming limits; caller serializes access. */
internal class SegmentBounds {
  private var bytes = 0
  private var count = 0
  private var lastStart = 0L

  fun accept(start: Long, end: Long, text: String): Boolean {
    if (start < lastStart || end < start || end > 20 * 60 * 1000L || text.length > 4096) return false
    val size = text.toByteArray(Charsets.UTF_8).size
    if (size > 4096 || bytes + size > 256 * 1024 || count >= 4096) return false
    lastStart = start
    bytes += size
    count++
    return true
  }
}
