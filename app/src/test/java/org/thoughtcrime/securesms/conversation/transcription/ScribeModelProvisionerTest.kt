/* Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.conversation.transcription

import android.app.Application
import android.os.ParcelFileDescriptor
import io.mockk.*
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.modelpacks.ModelDelivery

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class ScribeModelProvisionerTest {
  private val binding = mockk<ScribeBinding>(relaxed = true)
  private val delivery = mockk<ModelDelivery>(relaxed = true)
  private val asr = mockk<ParcelFileDescriptor>(relaxed = true)
  private val vad = mockk<ParcelFileDescriptor>(relaxed = true)
  private lateinit var provisioner: ScribeModelProvisioner

  @Before fun setup() {
    mockkObject(TranscriptionSessions)
    every { TranscriptionSessions.registerCancellation(binding, any(), any()) } returns true
    every { TranscriptionSessions.removeCancellation(any()) } just Runs
    every { TranscriptionSessions.consume<Boolean>(binding, any()) } answers { secondArg<() -> Boolean?>().invoke() }
    every { binding.isUsable() } returns true
    every { delivery.openVerified(any(), any()) } returnsMany listOf(asr, vad)
    provisioner = ScribeModelProvisioner(binding, delivery)
  }

  @After fun tearDown() { unmockkObject(TranscriptionSessions) }

  @Test fun `cancel during remote install retains verified sources even if success arrives`() {
    every { binding.installModel(any(), any(), any()) } answers { provisioner.cancel(); 1 }
    assertFalse(provisioner.installNetwork { _, _, _ -> })
    verify(exactly = 0) { delivery.cleanup(any()) }
  }

  @Test fun `confirmed installation cleans both retained sources`() {
    every { binding.installModel(any(), any(), any()) } returns 1
    assertTrue(provisioner.installNetwork { _, _, _ -> })
    verify(exactly = 2) { delivery.cleanup(any()) }
  }

  @Test fun `ambiguous binder failure retains sources`() {
    every { binding.installModel(any(), any(), any()) } throws IllegalStateException("binder failed")
    try { provisioner.installNetwork { _, _, _ -> }; fail("Expected failure") }
    catch (_: IllegalStateException) { }
    verify(exactly = 0) { delivery.cleanup(any()) }
  }

  @Test fun `revoked binding cannot acknowledge installation`() {
    every { binding.isUsable() } returns false
    every { binding.installModel(any(), any(), any()) } returns 1
    assertFalse(provisioner.installNetwork { _, _, _ -> })
    verify(exactly = 0) { delivery.cleanup(any()) }
  }

  @Test fun `verified status reconciles retained sources after an ambiguous install`() {
    every { binding.modelState(any()) } returns 1
    assertEquals(1, provisioner.modelState())
    verify(exactly = 2) { delivery.cleanup(any()) }
  }

  @Test fun `revoked status does not clean retained sources`() {
    every { binding.modelState(any()) } returns 1
    every { binding.isUsable() } returns false
    assertEquals(0, provisioner.modelState())
    verify(exactly = 0) { delivery.cleanup(any()) }
  }

  @Test fun `blocked status makes another controller busy without discarding sources`() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val pool = Executors.newFixedThreadPool(2)
    every { binding.modelState(any()) } answers { entered.countDown(); release.await(); 1 }
    val other = ScribeModelProvisioner(binding, delivery)
    try {
      val first = pool.submit<Int> { provisioner.modelState() }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      val second = pool.submit<Boolean> { try { other.modelState(); false } catch (_: IOException) { true } }
      assertTrue(second.get(10, TimeUnit.SECONDS))
      verify(exactly = 0) { delivery.cleanup(any()) }
      release.countDown()
      assertEquals(1, first.get(10, TimeUnit.SECONDS).toInt())
      verify(exactly = 2) { delivery.cleanup(any()) }
    } finally { release.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)) }
  }
}
