/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.signal.core.util.logging.Log

/** Blocking remote cleanup is isolated and bounded. Rejection does not confirm teardown. */
internal object ScribeCleanupDispatcher {
  private val TAG = Log.tag(ScribeCleanupDispatcher::class.java)
  internal const val WORKERS = 4
  internal const val QUEUE_CAPACITY = 16
  private val executor = ThreadPoolExecutor(WORKERS, WORKERS, 0, TimeUnit.SECONDS, ArrayBlockingQueue(QUEUE_CAPACITY), { task ->
    Thread(task, "scribe-cleanup").apply { isDaemon = true }
  })

  fun submit(task: Runnable): Boolean = try {
    executor.execute(task)
    true
  } catch (_: RejectedExecutionException) {
    Log.w(TAG, "Cleanup capacity exhausted; remote teardown is unconfirmed")
    false
  }
}
