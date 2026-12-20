/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptionCleanupTest {
  @Test fun `blocked remote cleanup does not delay another binding`() {
    val executor = Executors.newFixedThreadPool(2)
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val other = CountDownLatch(1)
    try {
      dispatchCleanup(listOf({ entered.countDown(); release.await() }, { other.countDown() })) { executor.execute(it) }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      assertTrue(other.await(10, TimeUnit.SECONDS))
    } finally { release.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS)) }
  }
}
