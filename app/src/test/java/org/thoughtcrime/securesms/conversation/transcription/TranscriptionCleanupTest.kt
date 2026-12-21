/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.content.Context
import io.mockk.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.util.concurrent.SignalExecutors

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class TranscriptionCleanupTest {
  @Test fun `reserved teardown remains bounded and recovers after blocked work`() {
    val entered = CountDownLatch(ScribeTeardownSlots.CAPACITY)
    val release = CountDownLatch(1)
    val finished = CountDownLatch(ScribeTeardownSlots.CAPACITY)
    val reservations = (1..ScribeTeardownSlots.CAPACITY).map { requireNotNull(ScribeTeardownSlots.reserve()) }
    try {
      reservations.forEach { it.submit { entered.countDown(); try { release.await() } finally { finished.countDown() } } }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      assertTrue(ScribeTeardownSlots.reserve() == null)
    } finally { release.countDown(); assertTrue(finished.await(10, TimeUnit.SECONDS)) }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    var recovered: ScribeTeardownSlots.Reservation? = null
    while (recovered == null && System.nanoTime() < deadline) { recovered = ScribeTeardownSlots.reserve(); if (recovered == null) Thread.yield() }
    assertTrue(recovered != null)
    recovered?.release()
  }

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

  @Test fun `production cleanup saturation is bounded and does not occupy shared executor`() {
    val entered = CountDownLatch(ScribeCleanupDispatcher.WORKERS)
    val release = CountDownLatch(1)
    val finished = CountDownLatch(ScribeCleanupDispatcher.WORKERS + ScribeCleanupDispatcher.QUEUE_CAPACITY)
    val shared = CountDownLatch(1)
    try {
      repeat(ScribeCleanupDispatcher.WORKERS) {
        assertTrue(ScribeCleanupDispatcher.submit(Runnable { entered.countDown(); try { release.await() } finally { finished.countDown() } }))
      }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      repeat(ScribeCleanupDispatcher.QUEUE_CAPACITY) { assertTrue(ScribeCleanupDispatcher.submit(Runnable { finished.countDown() })) }
      assertFalse(ScribeCleanupDispatcher.submit(Runnable { error("Rejected cleanup must not run") }))
      val context = mockk<Context>(relaxed = true)
      every { context.applicationContext } returns context
      val listener = mockk<ScribeBinding.Listener>(relaxed = true)
      val binding = ScribeBinding(context, mockk(relaxed = true), { it.run() }, listener)
      fun field(name: String) = ScribeBinding::class.java.getDeclaredField(name).apply { isAccessible = true }
      field("bound").setBoolean(binding, true)
      field("receiverRegistered").setBoolean(binding, true)
      ScribeBinding::class.java.getDeclaredMethod("scheduleClose").apply { isAccessible = true }.invoke(binding)
      verify(exactly = 1) { context.unbindService(any()) }
      verify(exactly = 1) { context.unregisterReceiver(any()) }
      verify(exactly = 1) { listener.onDisconnected() }
      SignalExecutors.BOUNDED.execute { shared.countDown() }
      assertTrue(shared.await(10, TimeUnit.SECONDS))
    } finally { release.countDown(); assertTrue(finished.await(10, TimeUnit.SECONDS)) }
  }
}
