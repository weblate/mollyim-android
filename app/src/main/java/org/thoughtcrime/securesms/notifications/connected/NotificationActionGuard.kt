/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.notifications.connected

import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import org.thoughtcrime.securesms.keyvalue.AndroidAutoValues
import org.thoughtcrime.securesms.notifications.v2.ConversationId
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-memory registry of active notification action tokens for reply and mark-as-read actions.
 *
 * Tokens are bound to the full [ConversationId] (thread + optional groupStoryId), the exact
 * eligible message IDs offered when the notification was posted, the active account identity,
 * and a monotonic expiry deadline.
 *
 * Because the registry is purely in-memory, process death, lock/wipe, revocation, account change,
 * or policy tightening invalidates stale actions. A replacement retires the previous offer,
 * except for the brief voice reply paired with an accepted read.
 */
object NotificationActionGuard {

  private const val MAX_TRACKED_TOKENS = 256
  internal val DEFAULT_GRANT_TTL_MS = TimeUnit.HOURS.toMillis(12)
  internal val REPLY_AFTER_READ_MS = TimeUnit.MINUTES.toMillis(2)

  private data class GrantSlot(
    val kind: NotificationActionKind,
    val conversationId: ConversationId? // null = summary slot
  )

  data class ActionGrant(
    val token: String,
    val kind: NotificationActionKind,
    val conversationsToMessageIds: Map<ConversationId, List<Long>>,
    val policyRevision: Long,
    val accountIdentity: String,
    val createdElapsedRealtimeMs: Long,
    val expiresElapsedRealtimeMs: Long
  ) {
    internal val consumedConversations = mutableSetOf<ConversationId>()

    fun isExpired(nowElapsedMs: Long): Boolean = nowElapsedMs >= expiresElapsedRealtimeMs
  }

  // One monitor covers both indexes and consumption. No database or provider work runs under it.
  private val grants = linkedMapOf<String, ActionGrant>()
  private val activeSlotTokens = mutableMapOf<GrantSlot, String>()
  private val accountRevoked = AtomicBoolean(false)

  @Volatile
  private var elapsedClock: () -> Long = {
    try {
      SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
      System.nanoTime() / 1_000_000L
    }
  }

  @JvmStatic
  fun isAccountRevoked(): Boolean = accountRevoked.get()

  /** Process-local stop at the authorized erase boundary. A temporary lock uses [onLock]. */
  @JvmStatic
  @Synchronized
  fun markAccountRevoked() {
    accountRevoked.set(true)
    onLock()
  }

  /** A lock followed by unlock must also invalidate the read that follows an in-flight reply. */
  @JvmStatic
  @Synchronized
  fun onLock() {
    invalidateAll()
    AndroidAutoValues.bumpPolicyRevision()
  }

  /**
   * Invalidates all outstanding action tokens (e.g. when policy tightens, projection activates,
   * or the app locks).
   */
  @JvmStatic
  @Synchronized
  fun invalidateAll() {
    grants.clear()
    activeSlotTokens.clear()
  }

  @JvmStatic
  @Synchronized
  fun retireForConversation(conversationId: ConversationId) {
    for (kind in NotificationActionKind.entries) {
      retireForConversation(conversationId, kind)
    }
  }

  @JvmStatic
  @Synchronized
  fun retireForConversation(conversationId: ConversationId, kind: NotificationActionKind) {
    val slot = GrantSlot(kind, conversationId)
    val oldToken = activeSlotTokens.remove(slot)
    if (oldToken != null) {
      grants.remove(oldToken)
    }
  }

  @JvmStatic
  @Synchronized
  fun retireSummary() {
    val slot = GrantSlot(NotificationActionKind.MARK_READ, null)
    val oldToken = activeSlotTokens.remove(slot)
    if (oldToken != null) {
      grants.remove(oldToken)
    }
  }

  @JvmStatic
  @Synchronized
  fun hasLiveGrantFor(
    conversationId: ConversationId,
    nowElapsedMs: Long = elapsedClock()
  ): Boolean {
    val replyToken = activeSlotTokens[GrantSlot(NotificationActionKind.REPLY, conversationId)]
    val readToken = activeSlotTokens[GrantSlot(NotificationActionKind.MARK_READ, conversationId)]
    val replyLive = replyToken == null || isTokenLive(replyToken, nowElapsedMs)
    val readLive = readToken == null || isTokenLive(readToken, nowElapsedMs)
    return (replyToken != null || readToken != null) && replyLive && readLive
  }

  @JvmStatic
  @Synchronized
  fun issueSingleConversationGrant(
    kind: NotificationActionKind,
    conversationId: ConversationId,
    eligibleMessageIds: List<Long>,
    policyRevision: Long = AndroidAutoValues.policyRevision,
    accountIdentity: String? = AndroidAutoValues.currentAccountIdentity(),
    nowElapsedMs: Long = elapsedClock()
  ): String? {
    if (accountRevoked.get() || eligibleMessageIds.isEmpty() || accountIdentity.isNullOrBlank()) {
      return null
    }
    return issueGrantInternal(
      slot = GrantSlot(kind, conversationId),
      kind = kind,
      conversationsToMessageIds = mapOf(conversationId to eligibleMessageIds.distinct()),
      policyRevision = policyRevision,
      accountIdentity = accountIdentity,
      nowElapsedMs = nowElapsedMs
    )
  }

  @JvmStatic
  @Synchronized
  fun issueSummaryGrant(
    kind: NotificationActionKind,
    conversationsToMessageIds: Map<ConversationId, List<Long>>,
    policyRevision: Long = AndroidAutoValues.policyRevision,
    accountIdentity: String? = AndroidAutoValues.currentAccountIdentity(),
    nowElapsedMs: Long = elapsedClock()
  ): String? {
    if (accountRevoked.get() || accountIdentity.isNullOrBlank()) {
      return null
    }
    val nonEmpty = conversationsToMessageIds.filterValues { it.isNotEmpty() }.mapValues { it.value.distinct() }
    if (nonEmpty.isEmpty()) {
      retireSummary()
      return null
    }
    return issueGrantInternal(
      slot = GrantSlot(kind, null),
      kind = kind,
      conversationsToMessageIds = nonEmpty,
      policyRevision = policyRevision,
      accountIdentity = accountIdentity,
      nowElapsedMs = nowElapsedMs
    )
  }

  private fun issueGrantInternal(
    slot: GrantSlot,
    kind: NotificationActionKind,
    conversationsToMessageIds: Map<ConversationId, List<Long>>,
    policyRevision: Long,
    accountIdentity: String,
    nowElapsedMs: Long
  ): String {
    // Retire any previous grant for this exact notification slot so replaced posts cannot stay live.
    activeSlotTokens.remove(slot)?.let { oldToken ->
      grants.remove(oldToken)
    }

    evictExpiredAndOldestIfNeeded(nowElapsedMs)
    val token = UUID.randomUUID().toString()
    grants[token] = ActionGrant(
      token = token,
      kind = kind,
      conversationsToMessageIds = conversationsToMessageIds,
      policyRevision = policyRevision,
      accountIdentity = accountIdentity,
      createdElapsedRealtimeMs = nowElapsedMs,
      expiresElapsedRealtimeMs = nowElapsedMs + DEFAULT_GRANT_TTL_MS
    )
    activeSlotTokens[slot] = token
    return token
  }

  /**
   * Non-consuming preflight check (e.g. before preparing an OutgoingMessage).
   * Always follow up with [validateAndConsume] right at the write boundary.
   */
  @JvmStatic
  @JvmOverloads
  @Synchronized
  fun validateWithoutConsuming(
    token: String?,
    kind: NotificationActionKind,
    conversationId: ConversationId,
    passphraseLocked: Boolean,
    screenLocked: Boolean,
    currentDecision: ConversationExposureDecision,
    currentPolicyRevision: Long = AndroidAutoValues.policyRevision,
    currentAccountIdentity: String? = AndroidAutoValues.currentAccountIdentity(),
    nowElapsedMs: Long = elapsedClock()
  ): ActionExecutionDecision {
    val grant = token?.let { grants[it] }
    val tokenKnown = grant != null && grant.kind == kind && grant.conversationsToMessageIds.containsKey(conversationId)
    val offeredIds = if (tokenKnown) grant!!.conversationsToMessageIds[conversationId].orEmpty() else emptyList()
    val alreadyConsumed = grant?.consumedConversations?.contains(conversationId) == true
    val accountMatches = grant != null && !currentAccountIdentity.isNullOrBlank() && grant.accountIdentity == currentAccountIdentity
    val tokenExpired = grant != null && grant.isExpired(nowElapsedMs)

    return ConnectedDeviceNotificationPolicy.evaluateActionExecution(
      kind = kind,
      passphraseLocked = passphraseLocked,
      screenLocked = screenLocked,
      accountRevoked = accountRevoked.get(),
      tokenKnown = tokenKnown,
      alreadyConsumed = alreadyConsumed,
      actionPolicyRevision = grant?.policyRevision ?: -1L,
      currentPolicyRevision = currentPolicyRevision,
      currentDecision = currentDecision,
      offeredMessageIds = offeredIds,
      accountIdentityMatches = if (tokenKnown) accountMatches else true,
      tokenExpired = tokenExpired
    )
  }

  @JvmStatic
  @JvmOverloads
  @Synchronized
  fun validateAndConsume(
    token: String?,
    kind: NotificationActionKind,
    conversationId: ConversationId,
    passphraseLocked: Boolean,
    screenLocked: Boolean,
    currentDecision: ConversationExposureDecision,
    currentPolicyRevision: Long = AndroidAutoValues.policyRevision,
    currentAccountIdentity: String? = AndroidAutoValues.currentAccountIdentity(),
    nowElapsedMs: Long = elapsedClock()
  ): ActionExecutionDecision {
    val grant = token?.let { grants[it] }
    val decision = validateWithoutConsuming(
      token = token,
      kind = kind,
      conversationId = conversationId,
      passphraseLocked = passphraseLocked,
      screenLocked = screenLocked,
      currentDecision = currentDecision,
      currentPolicyRevision = currentPolicyRevision,
      currentAccountIdentity = currentAccountIdentity,
      nowElapsedMs = nowElapsedMs
    )

    if (decision is ActionExecutionDecision.Allow && grant != null) {
      // A dashboard can mark the notification read before asking for a dictated reply.
      // Keep that one matching reply through the resulting repost, never for a summary read.
      if (kind == NotificationActionKind.MARK_READ && activeSlotTokens[GrantSlot(kind, conversationId)] == grant.token) {
        val slot = GrantSlot(NotificationActionKind.REPLY, conversationId)
        val reply = activeSlotTokens[slot]?.let { grants[it] }
        if (reply != null && reply.policyRevision == grant.policyRevision && reply.accountIdentity == grant.accountIdentity &&
          reply.conversationsToMessageIds[conversationId] == decision.allowedMessageIds
        ) {
          activeSlotTokens.remove(slot)
          grants[reply.token] = reply.copy(expiresElapsedRealtimeMs = minOf(reply.expiresElapsedRealtimeMs, nowElapsedMs + REPLY_AFTER_READ_MS))
        }
      }
      grant.consumedConversations.add(conversationId)
      if (grant.consumedConversations.size == grant.conversationsToMessageIds.size) {
        consumeGrant(grant.token)
      }
    }

    return decision
  }

  @JvmStatic
  @Synchronized
  fun consumeGrant(token: String?) {
    if (token == null || grants.remove(token) == null) return
    activeSlotTokens.entries.removeIf { it.value == token }
  }

  @JvmStatic
  @Synchronized
  fun peekGrant(token: String?): ActionGrant? = token?.let { grants[it] }

  @VisibleForTesting
  @JvmStatic
  @Synchronized
  fun resetForTesting(clock: (() -> Long)? = null) {
    accountRevoked.set(false)
    grants.clear()
    activeSlotTokens.clear()
    elapsedClock = clock ?: {
      try {
        SystemClock.elapsedRealtime()
      } catch (_: Throwable) {
        System.nanoTime() / 1_000_000L
      }
    }
  }

  private fun isTokenLive(token: String, nowElapsedMs: Long): Boolean {
    val grant = grants[token] ?: return false
    return !grant.isExpired(nowElapsedMs)
  }

  private fun evictExpiredAndOldestIfNeeded(nowElapsedMs: Long) {
    grants.values.filter { it.isExpired(nowElapsedMs) }.map { it.token }.forEach(::consumeGrant)
    if (grants.size >= MAX_TRACKED_TOKENS) {
      consumeGrant(grants.keys.first())
    }
  }
}
