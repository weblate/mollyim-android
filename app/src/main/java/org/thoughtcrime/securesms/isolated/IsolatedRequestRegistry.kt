/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.isolated

import android.os.SystemClock
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Tracks active isolated-worker requests per instance with atomic vault-lock revocation
 * and cancellable concurrency admission (no polling sleeps).
 */
class IsolatedRequestRegistry(
  private val maxConcurrent: Int,
  private val isVaultLocked: () -> Boolean,
  private val currentLockGeneration: () -> Long
) {
  init {
    require(maxConcurrent >= 1) { "maxConcurrent must be >= 1" }
  }

  private val lock = ReentrantLock()
  private val slotChanged = lock.newCondition()
  private val nextId = AtomicLong(1L)
  private val activeRequests = HashMap<Long, RequestHandle>()
  private var inFlightSlots = 0

  @Throws(IOException::class)
  fun register(lockGeneration: Long, externalCancelCheck: () -> Boolean): RequestHandle {
    lock.withLock {
      if (isVaultLocked() || lockGeneration != currentLockGeneration() || externalCancelCheck()) {
        throw IOException("Isolated worker request rejected: vault locked or cancelled")
      }
      val id = nextId.getAndIncrement()
      val handle = RequestHandle(id, lockGeneration, externalCancelCheck, this)
      activeRequests[id] = handle
      return handle
    }
  }

  @Throws(IOException::class)
  fun acquireSlot(handle: RequestHandle, deadlineElapsedMs: Long) {
    var acquired = false
    lock.withLock {
      try {
        while (inFlightSlots >= maxConcurrent) {
          if (handle.isCancelled()) {
            throw IOException("Isolated worker request cancelled while waiting for slot")
          }
          val remainingMs = deadlineElapsedMs - SystemClock.elapsedRealtime()
          if (remainingMs <= 0L) {
            throw IOException("Timed out waiting for isolated worker slot")
          }
          slotChanged.await(remainingMs, TimeUnit.MILLISECONDS)
        }
        if (handle.isCancelled()) {
          throw IOException("Isolated worker request cancelled")
        }
        inFlightSlots++
        acquired = true
      } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IOException("Interrupted waiting for isolated worker slot", e)
      }
    }
    if (acquired) {
      handle.markSlotAcquired()
    }
  }

  internal fun releaseSlot(handle: RequestHandle) {
    lock.withLock {
      if (handle.clearSlotAcquired()) {
        inFlightSlots = (inFlightSlots - 1).coerceAtLeast(0)
        slotChanged.signalAll()
      }
    }
  }

  internal fun unregister(handle: RequestHandle) {
    lock.withLock {
      activeRequests.remove(handle.id)
      if (handle.clearSlotAcquired()) {
        inFlightSlots = (inFlightSlots - 1).coerceAtLeast(0)
      }
      slotChanged.signalAll()
    }
  }

  internal fun signalCancellation() {
    lock.withLock {
      slotChanged.signalAll()
    }
  }

  /**
   * Atomically revokes and cancels all active requests (e.g. on vault lock).
   * Non-blocking: safe to invoke from lock broadcast paths.
   */
  fun revokeAll() {
    val snapshot = lock.withLock {
      val list = activeRequests.values.toList()
      activeRequests.clear()
      slotChanged.signalAll()
      list
    }
    for (handle in snapshot) {
      handle.cancel()
    }
  }

  class RequestHandle internal constructor(
    val id: Long,
    val lockGeneration: Long,
    private val externalCancelCheck: () -> Boolean,
    private val registry: IsolatedRequestRegistry
  ) : Closeable {
    private val cancelled = AtomicBoolean(false)
    private val slotHeld = AtomicBoolean(false)
    private val cancelHooks = CopyOnWriteArrayList<() -> Unit>()

    fun isCancelled(): Boolean {
      if (cancelled.get()) return true
      if (externalCancelCheck()) {
        cancel()
        return true
      }
      return false
    }

    fun addCancelHook(hook: () -> Unit) {
      if (cancelled.get()) {
        runCatching(hook)
        return
      }
      cancelHooks.add(hook)
      if (cancelled.get()) {
        runCatching(hook)
      }
    }

    fun cancel() {
      if (!cancelled.compareAndSet(false, true)) return
      registry.signalCancellation()
      for (hook in cancelHooks) {
        runCatching(hook)
      }
      cancelHooks.clear()
    }

    internal fun markSlotAcquired() {
      slotHeld.set(true)
    }

    internal fun clearSlotAcquired(): Boolean = slotHeld.compareAndSet(true, false)

    override fun close() {
      cancelHooks.clear()
      registry.unregister(this)
    }
  }
}
