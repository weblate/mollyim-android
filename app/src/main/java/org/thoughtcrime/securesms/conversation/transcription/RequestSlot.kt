/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

/**
 * Caller serializes access with the binding lock.
 * Client request IDs are monotonic per binding; service-assigned session IDs are bound
 * independently and retired on completion or cancellation so late callbacks cannot match later requests.
 */
internal class RequestSlot {
  private var lastRequest = 0L
  private var inFlight = false
  private var pendingSubmission = false
  private val retiredSessions = HashSet<Long>()

  var active = 0L
    private set

  fun reserve(): Long {
    if (inFlight || lastRequest == Long.MAX_VALUE) return 0L
    inFlight = true
    pendingSubmission = true
    active = 0L
    return ++lastRequest
  }

  fun matches(id: Long): Boolean {
    if (!inFlight || id <= 0L || id in retiredSessions) return false
    if (active == id) return true
    if (pendingSubmission && active == 0L) {
      active = id
      return true
    }
    return false
  }

  fun completeSubmission(sessionId: Long): Boolean {
    pendingSubmission = false
    if (!inFlight || sessionId <= 0L || sessionId in retiredSessions) return false
    if (active == sessionId) return true
    if (active == 0L) {
      active = sessionId
      return true
    }
    return false
  }

  fun clear(): Long {
    val previous = active
    if (previous > 0L) {
      retiredSessions.add(previous)
    }
    inFlight = false
    pendingSubmission = false
    active = 0L
    return previous
  }
}
