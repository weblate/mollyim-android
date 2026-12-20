/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.conversation.transcription

import org.thoughtcrime.securesms.service.KeyCachingService
import org.signal.core.util.concurrent.SignalExecutors

/** Tracks connections so lock can revoke them before delayed shutdown. */
object TranscriptionSessions {
  private val lock = Any()
  private val sessions = mutableSetOf<ScribeBinding>()
  private val cancellationActions = mutableMapOf<Any, Pair<ScribeBinding, () -> Unit>>()
  private val clearActions = mutableMapOf<Any, Pair<ScribeBinding, () -> Unit>>()
  private var locked = false

  internal fun register(session: ScribeBinding): Boolean = synchronized(lock) {
    if (locked || KeyCachingService.isLocked()) false else sessions.add(session)
  }

  internal fun remove(session: ScribeBinding) {
    val actions = synchronized(lock) {
      sessions.remove(session)
      clearActions.filterValues { it.first === session }.also { matching ->
        matching.values.forEach { it.second() }
        matching.keys.forEach(clearActions::remove)
      }
      val matching = cancellationActions.filterValues { it.first === session }
      matching.keys.forEach(cancellationActions::remove)
      matching.values.map { it.second }
    }
    dispatchCleanup(actions, ::dispatch)
  }

  internal fun registerCancellation(session: ScribeBinding, key: Any, cancel: () -> Unit): Boolean = synchronized(lock) {
    if (locked || session !in sessions || KeyCachingService.isLocked()) false
    else { cancellationActions[key] = session to cancel; true }
  }

  internal fun removeCancellation(key: Any) { synchronized(lock) { cancellationActions.remove(key) } }

  /** Clear callbacks must be nonblocking and must not perform I/O. */
  internal fun registerClear(session: ScribeBinding, key: Any, clear: () -> Unit): Boolean = synchronized(lock) {
    if (locked || session !in sessions || KeyCachingService.isLocked()) false
    else { clearActions[key] = session to clear; true }
  }

  internal fun removeClear(key: Any) { synchronized(lock) { clearActions.remove(key) } }

  @JvmStatic fun cancelAll() {
    val snapshot = synchronized(lock) {
      locked = true
      clearActions.values.forEach { it.second() }
      clearActions.clear()
      val bindings = sessions.toList().also { sessions.clear(); it.forEach(ScribeBinding::revoke) }
      val actions = cancellationActions.values.map { it.second }.also { cancellationActions.clear() }
      bindings to actions
    }
    dispatchCleanup(snapshot.second + snapshot.first.map { session -> { session.close() } }, ::dispatch)
  }

  private fun dispatch(cleanup: Runnable) {
    try { SignalExecutors.BOUNDED.execute(cleanup) }
    catch (_: java.util.concurrent.RejectedExecutionException) { runCatching { Thread(cleanup, "scribe-cleanup").start() } }
  }

  internal fun publish(session: ScribeBinding, action: () -> Unit): Boolean = synchronized(lock) {
    if (locked || session !in sessions || KeyCachingService.isLocked()) false else { action(); true }
  }

  internal fun <T> consume(session: ScribeBinding, action: () -> T?): T? = synchronized(lock) {
    if (locked || session !in sessions || KeyCachingService.isLocked()) null else action()
  }

  @JvmStatic fun onUnlock() { synchronized(lock) { locked = false } }
}

/** Schedule each cleanup separately so one blocked Binder call does not hold the rest. */
internal fun dispatchCleanup(actions: List<() -> Unit>, schedule: (Runnable) -> Unit) {
  actions.forEach { action -> schedule(Runnable { runCatching { action() } }) }
}
