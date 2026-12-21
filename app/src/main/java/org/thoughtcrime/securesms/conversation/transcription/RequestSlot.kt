/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

/** Caller serializes access with the binding lock. IDs are never reused in a binding. */
internal class RequestSlot {
  private var last = 0L
  var active = 0L
    private set

  fun reserve(): Long {
    if (active != 0L || last == Long.MAX_VALUE) return 0L
    active = ++last
    return active
  }

  fun matches(id: Long): Boolean = id > 0 && active == id

  fun clear(): Long = active.also { active = 0L }
}
