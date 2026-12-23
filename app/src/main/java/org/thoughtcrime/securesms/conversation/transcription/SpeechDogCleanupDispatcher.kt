/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.signal.core.util.logging.Log

/** Blocking remote cleanup is isolated and bounded. Rejection does not confirm teardown. */
internal object SpeechDogCleanupDispatcher {
  private val TAG = Log.tag(SpeechDogCleanupDispatcher::class.java)
  internal const val WORKERS = 4
  internal const val QUEUE_CAPACITY = 16
  private val executor = ThreadPoolExecutor(WORKERS, WORKERS, 0, TimeUnit.SECONDS, ArrayBlockingQueue(QUEUE_CAPACITY), { task ->
    Thread(task, "speechdog-cleanup").apply { isDaemon = true }
  })

  fun submit(task: Runnable): Boolean = try {
    executor.execute(task)
    true
  } catch (_: RejectedExecutionException) {
    Log.w(TAG, "Cleanup capacity exhausted; remote teardown is unconfirmed")
    false
  }
}

/** Capacity is claimed before binding and held until that binding's teardown finishes. */
internal object SpeechDogTeardownSlots {
  internal const val CAPACITY = 4
  private val permits = java.util.concurrent.Semaphore(CAPACITY)
  private val executor = ThreadPoolExecutor(CAPACITY, CAPACITY, 0, TimeUnit.SECONDS, ArrayBlockingQueue(CAPACITY), { task ->
    Thread(task, "speechdog-teardown").apply { isDaemon = true }
  })
  class Reservation internal constructor() {
    private val used = java.util.concurrent.atomic.AtomicBoolean()
    fun release() { if (used.compareAndSet(false, true)) permits.release() }
    fun submit(action: () -> Unit) {
      if (used.compareAndSet(false, true)) executor.execute { try { action() } finally { permits.release() } }
    }
  }
  fun reserve(): Reservation? = if (permits.tryAcquire()) Reservation() else null
}
