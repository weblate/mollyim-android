/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class PublicationGuardTest {
  @Test fun `clearing waits for an in-flight publication and remains final`() {
    val guard = PublicationGuard()
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val clearing = CountDownLatch(1)
    val cleared = CountDownLatch(1)
    val value = AtomicReference("initial")
    val publisher = thread { guard.run { entered.countDown(); release.await(); value.set("transcript") } }
    assertTrue(entered.await(5, TimeUnit.SECONDS))
    val closer = thread { clearing.countDown(); guard.run { value.set("cleared") }; cleared.countDown() }
    try {
      assertTrue(clearing.await(5, TimeUnit.SECONDS))
      assertFalse(guard.tryRun { value.set("cleared early") })
    } finally { release.countDown(); publisher.join(); closer.join() }
    assertEquals("cleared", value.get())
  }
}
