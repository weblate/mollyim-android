/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation

import org.thoughtcrime.securesms.database.MessageTypes
import org.thoughtcrime.securesms.database.model.StoryType
import org.thoughtcrime.securesms.flags.CollieFlags

/**
 * Pure calculations for per-chat device-local shorter disappearing message timers.
 *
 * A device-local cap shortens how long new messages stay on this phone without changing Signal's
 * shared wire timer (`expires_in`) or affecting other participants / linked devices.
 */
object LocalDisappearingMessages {

  /**
   * Returns the device-local duration in milliseconds to stamp on a new message, or `0L` if the
   * local cap does not shorten [sharedExpiresInMillis].
   */
  @JvmStatic
  @JvmOverloads
  fun localDurationMillisForNewMessage(
    sharedExpiresInMillis: Long,
    localCapSeconds: Int,
    enabled: Boolean = CollieFlags.localDisappearingMessages
  ): Long {
    if (!enabled || localCapSeconds <= 0) {
      return 0L
    }
    val localCapMillis = localCapSeconds * 1000L
    return if (sharedExpiresInMillis <= 0L || localCapMillis < sharedExpiresInMillis) {
      localCapMillis
    } else {
      0L
    }
  }

  /**
   * Returns the effective disappearing timer in seconds for display in a chat header.
   */
  @JvmStatic
  @JvmOverloads
  fun effectiveTimerSeconds(
    sharedSeconds: Int,
    localCapSeconds: Int,
    enabled: Boolean = CollieFlags.localDisappearingMessages
  ): Int {
    if (!enabled || localCapSeconds <= 0) {
      return sharedSeconds.coerceAtLeast(0)
    }
    if (sharedSeconds <= 0) {
      return localCapSeconds
    }
    return minOf(sharedSeconds, localCapSeconds)
  }

  /**
   * True when the device-local cap is actively shortening the chat's disappearing timer.
   */
  @JvmStatic
  @JvmOverloads
  fun isLocalCapActive(
    sharedSeconds: Int,
    localCapSeconds: Int,
    enabled: Boolean = CollieFlags.localDisappearingMessages
  ): Boolean {
    return enabled && localCapSeconds > 0 && (sharedSeconds <= 0 || localCapSeconds < sharedSeconds)
  }

  /**
   * Returns the effective duration (ms) for a message row that may carry both a shared wire timer
   * and a device-local cap.
   */
  @JvmStatic
  @JvmOverloads
  fun effectiveExpiresInMillis(
    sharedExpiresInMillis: Long,
    localExpiresInMillis: Long,
    enabled: Boolean = CollieFlags.localDisappearingMessages
  ): Long {
    val shared = sharedExpiresInMillis.coerceAtLeast(0L)
    if (!enabled || localExpiresInMillis <= 0L) {
      return shared
    }
    return if (shared <= 0L) localExpiresInMillis else minOf(shared, localExpiresInMillis)
  }

  /**
   * Returns the effective start timestamp (ms) corresponding to [effectiveExpiresInMillis], or `0L`
   * if the controlling timer has not started yet.
   */
  @JvmStatic
  @JvmOverloads
  fun effectiveExpireStartedMillis(
    sharedExpiresInMillis: Long,
    sharedExpireStartedMillis: Long,
    localExpiresInMillis: Long,
    localExpireStartedMillis: Long,
    enabled: Boolean = CollieFlags.localDisappearingMessages
  ): Long {
    if (!enabled || localExpiresInMillis <= 0L) {
      return if (sharedExpiresInMillis > 0L) sharedExpireStartedMillis.coerceAtLeast(0L) else 0L
    }
    val sharedActive = sharedExpiresInMillis > 0L && sharedExpireStartedMillis > 0L
    val localActive = localExpireStartedMillis > 0L

    return when {
      sharedActive && localActive -> {
        val sharedDeadline = sharedExpireStartedMillis + sharedExpiresInMillis
        val localDeadline = localExpireStartedMillis + localExpiresInMillis
        if (localDeadline <= sharedDeadline) localExpireStartedMillis else sharedExpireStartedMillis
      }
      localActive -> localExpireStartedMillis
      sharedActive -> sharedExpireStartedMillis
      else -> 0L
    }
  }

  /**
   * Returns the earliest active expiry deadline in epoch milliseconds, or `0L` if neither timer has
   * started.
   */
  @JvmStatic
  @JvmOverloads
  fun effectiveExpiresAtMillis(
    sharedExpiresInMillis: Long,
    sharedExpireStartedMillis: Long,
    localExpiresInMillis: Long,
    localExpireStartedMillis: Long,
    enabled: Boolean = CollieFlags.localDisappearingMessages
  ): Long {
    val sharedDeadline = if (sharedExpiresInMillis > 0L && sharedExpireStartedMillis > 0L) {
      sharedExpireStartedMillis + sharedExpiresInMillis
    } else {
      0L
    }
    val localDeadline = if (enabled && localExpiresInMillis > 0L && localExpireStartedMillis > 0L) {
      localExpireStartedMillis + localExpiresInMillis
    } else {
      0L
    }
    return when {
      sharedDeadline > 0L && localDeadline > 0L -> minOf(sharedDeadline, localDeadline)
      localDeadline > 0L -> localDeadline
      else -> sharedDeadline
    }
  }

  /**
   * True when a newly inserted message row is eligible for a device-local disappearing timer.
   * Excludes stories and non-content system/status updates (matching Signal's disappearing timers).
   */
  @JvmStatic
  @JvmOverloads
  fun isEligibleMessageType(type: Long, storyType: StoryType, hasParentStory: Boolean = false): Boolean {
    if (storyType != StoryType.NONE || hasParentStory) return false
    if (MessageTypes.isExpirationTimerUpdate(type)) return false
    if (MessageTypes.isGroupUpdate(type)) return false
    if (MessageTypes.isIdentityUpdate(type)) return false
    if (MessageTypes.isIdentityVerified(type)) return false
    if (MessageTypes.isIdentityDefault(type)) return false
    if (MessageTypes.isProfileChange(type)) return false
    if (MessageTypes.isJoinedType(type)) return false
    if (MessageTypes.isThreadMergeType(type)) return false
    if (MessageTypes.isSessionSwitchoverType(type)) return false
    if (MessageTypes.isChangeNumber(type)) return false
    if (MessageTypes.isEndSessionType(type)) return false
    if (MessageTypes.isPollTerminate(type)) return false
    if (MessageTypes.isPinnedMessageUpdate(type)) return false
    if (MessageTypes.isCallLog(type)) return false
    return true
  }
}
