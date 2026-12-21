/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Serializes publication and synchronous clearing. */
internal class PublicationGuard {
  private val lock = ReentrantLock()
  fun run(action: () -> Unit) = lock.withLock { action() }
  internal fun tryRun(action: () -> Unit): Boolean {
    if (!lock.tryLock()) return false
    try { action(); return true } finally { lock.unlock() }
  }
}
