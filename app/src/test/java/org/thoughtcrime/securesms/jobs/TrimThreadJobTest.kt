/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.jobs

import android.app.Application
import assertk.assertThat
import assertk.assertions.isBetween
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.storage.KeepMessagesDuration
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.ThreadTable
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.JsonJobData
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class TrimThreadJobTest {

  @get:Rule
  val signalStore = MockSignalStoreRule()

  private val threads = mockk<ThreadTable>(relaxUnitFun = true)

  @Before
  fun setUp() {
    mockkObject(SignalDatabase.Companion)
    every { SignalDatabase.threads } returns threads
    every { signalStore.settings.isTrimByLengthEnabled } returns false
    every { signalStore.settings.syncThreadTrimDeletes } returns false
  }

  @After
  fun tearDown() {
    unmockkObject(SignalDatabase.Companion)
  }

  @Test
  fun `onRun clamps large custom retention trimBeforeDate to non-negative`() {
    every { signalStore.settings.keepMessagesDuration } returns KeepMessagesDuration.Custom(KeepMessagesDuration.MAX_CUSTOM_DAYS)
    val trimBeforeDate = slot<Long>()

    createJob(threadId = 42L).onRun()

    verify { threads.trimThread(42L, false, ThreadTable.NO_TRIM_MESSAGE_COUNT_SET, capture(trimBeforeDate), false) }
    assertThat(trimBeforeDate.captured).isGreaterThanOrEqualTo(0L)
    assertThat(trimBeforeDate.captured).isEqualTo(ThreadTable.NO_TRIM_BEFORE_DATE_SET)
  }

  @Test
  fun `onRun computes trimBeforeDate for standard duration`() {
    every { signalStore.settings.keepMessagesDuration } returns KeepMessagesDuration.THIRTY_DAYS
    val trimBeforeDate = slot<Long>()

    val before = System.currentTimeMillis()
    createJob(threadId = 42L).onRun()
    val after = System.currentTimeMillis()

    verify { threads.trimThread(42L, false, ThreadTable.NO_TRIM_MESSAGE_COUNT_SET, capture(trimBeforeDate), false) }
    assertThat(trimBeforeDate.captured).isBetween(
      before - KeepMessagesDuration.THIRTY_DAYS.duration,
      after - KeepMessagesDuration.THIRTY_DAYS.duration
    )
  }

  private fun createJob(threadId: Long): TrimThreadJob {
    val serialized = JsonJobData.Builder().putLong("thread_id", threadId).serialize()
    return TrimThreadJob.Factory().create(Job.Parameters.Builder().build(), serialized)
  }
}
