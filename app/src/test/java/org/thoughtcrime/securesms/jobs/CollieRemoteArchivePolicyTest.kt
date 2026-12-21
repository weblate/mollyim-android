/* Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.jobs

import android.app.Application
import im.molly.app.base.ApplicationInstance
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.core.models.AccountEntropyPool
import org.signal.core.models.ServiceId
import org.signal.core.models.backup.MessageBackupKey
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupArchive
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupClient
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupHttpException
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupInactive
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupPruneResult
import org.thoughtcrime.securesms.backup.v2.barkup.barkupApi
import org.thoughtcrime.securesms.backup.v2.drainBackupQueues
import org.thoughtcrime.securesms.components.settings.app.backups.local.LocalBackupsSettingsState
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.keyvalue.AccountValues
import org.thoughtcrime.securesms.keyvalue.BackupValues
import org.thoughtcrime.securesms.keyvalue.CollieBarkupValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.service.KeyCachingService
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CollieRemoteArchivePolicyTest {
  @Test
  fun manualAdmissionWaitsForRotationAndScheduledReplay() {
    val gate = BarkupQueueGate()
    assertTrue(gate.acceptsManualRequests())

    val emptyBarrier = gate.beginBarrier()
    assertFalse(gate.acceptsManualRequests())
    assertEquals(null, gate.endBarrier(emptyBarrier))
    assertTrue(gate.acceptsManualRequests())

    val scheduledBarrier = gate.beginBarrier()
    assertFalse(gate.acceptsManualRequests())
    assertEquals(null, gate.beginExternalRequest())
    val replay = checkNotNull(gate.endBarrier(scheduledBarrier))
    assertFalse(gate.acceptsManualRequests())
    var scheduled = 0
    assertTrue(gate.schedule(replay, replay = true) { scheduled++ })
    assertEquals(1, scheduled)
    assertTrue(gate.acceptsManualRequests())
  }

  @Test
  fun retiringTransferDoesNotSuppressTheNextPhase() {
    val transfer = "Tenrollment#2".toByteArray()
    assertFalse(CollieRemoteArchiveJob.coversRequest("enrollment", transfer, running = true, handoff = true))
    assertTrue(CollieRemoteArchiveJob.coversRequest("enrollment", transfer, running = false, handoff = true))
    assertTrue(CollieRemoteArchiveJob.coversRequest("enrollment", transfer, running = true, handoff = false))
    assertFalse(CollieRemoteArchiveJob.coversRequest("other", transfer, running = false, handoff = true))
  }

  @Test
  fun selectiveJobPreservesItsPolicyAcrossPersistenceAndLegacyJobsStayFull() {
    val factory = CollieRemoteArchiveJob.Factory()
    val parameters = Job.Parameters.Builder().build()
    for (state in listOf("Eold-enrollment", "Told-enrollment", "Eselected-enrollment:0", "Eselected-enrollment:5", "Eselected-enrollment:15", "Eselected-enrollment:15#2", "Told-enrollment#1")) {
      val restored = factory.create(parameters, state.toByteArray(Charsets.US_ASCII))
      assertEquals(state, restored.serialize().toString(Charsets.US_ASCII))
    }
    val localFactory = LocalArchiveJob.Factory()
    assertEquals(15, localFactory.create(parameters, null).serialize()!!.single().toInt())
    assertEquals(0, localFactory.create(parameters, byteArrayOf(0)).serialize()!!.single().toInt())
    assertEquals(5, localFactory.create(parameters, byteArrayOf(5)).serialize()!!.single().toInt())
  }

  @Test
  fun delayedFreshWorkerDoesNotDuplicateDeferredReplay() {
    val gate = BarkupQueueGate()
    val workers = ArrayDeque<Runnable>()
    var submissions = 0
    fun request() = enqueueFresh(gate, { workers.addLast(it) }, { true }, { submissions++ })

    request()
    val barrier = gate.beginBarrier()
    request()
    request()
    assertEquals(1, workers.size)
    gate.endBarrier(barrier)?.let { enqueueReplay(gate, it, { worker -> workers.addLast(worker) }, { true }, { submissions++ }) }
    while (workers.isNotEmpty()) workers.removeFirst().run()
    assertEquals(1, submissions)
  }

  @Test
  fun revokedEnrollmentPreventsDeferredReplay() {
    val gate = BarkupQueueGate()
    val workers = ArrayDeque<Runnable>()
    var enabled = true
    var submissions = 0
    fun request() = enqueueFresh(gate, { workers.addLast(it) }, { enabled }, { submissions++ })

    val barrier = gate.beginBarrier()
    request()
    enabled = false
    gate.endBarrier(barrier)?.let { enqueueReplay(gate, it, { worker -> workers.addLast(worker) }, { enabled }, { submissions++ }) }
    request()
    while (workers.isNotEmpty()) workers.removeFirst().run()
    assertEquals(0, submissions)
    assertTrue(workers.isEmpty())
  }

  @Test
  fun replaySurvivesSuccessiveRotationsInEitherWorkerOrder() {
    for (reverse in listOf(false, true)) {
      val gate = BarkupQueueGate()
      val workers = ArrayDeque<Runnable>()
      var submissions = 0
      fun request() = enqueueFresh(gate, { workers.addLast(it) }, { true }, { submissions++ })
      fun release(epoch: Long) = gate.endBarrier(epoch)?.let { enqueueReplay(gate, it, { worker -> workers.addLast(worker) }, { true }, { submissions++ }) }
      val first = gate.beginBarrier()
      request()
      release(first)
      release(gate.beginBarrier())
      request() // A fresh request is covered by the pending replay.
      while (workers.isNotEmpty()) (if (reverse) workers.removeLast() else workers.removeFirst()).run()
      assertEquals(1, submissions)
    }
  }

  @Test
  fun ordinarySchedulingDoesNotConsumePendingReplay() {
    val gate = BarkupQueueGate()
    val workers = ArrayDeque<Runnable>()
    var submissions = 0
    val barrier = gate.beginBarrier()
    enqueueFresh(gate, { workers.addLast(it) }, { true }, { submissions++ })
    val replay = checkNotNull(gate.endBarrier(barrier))
    enqueueReplay(gate, replay, { workers.addLast(it) }, { true }, { submissions++ })
    var ordinaryActions = 0
    assertTrue(gate.schedule(replay) { ordinaryActions++ })
    workers.removeFirst().run()
    assertEquals(1, ordinaryActions)
    assertEquals(1, submissions)
  }

  @Test
  fun replaySurvivesThreeRotations() {
    val gate = BarkupQueueGate()
    val workers = ArrayDeque<Runnable>()
    var submissions = 0
    val first = gate.beginBarrier()
    enqueueFresh(gate, { workers.addLast(it) }, { true }, { submissions++ })
    var epoch = first
    repeat(3) {
      gate.endBarrier(epoch)?.let { enqueueReplay(gate, it, { worker -> workers.addLast(worker) }, { true }, { submissions++ }) }
      if (it < 2) epoch = gate.beginBarrier()
    }
    while (workers.isNotEmpty()) workers.removeFirst().run()
    assertEquals(1, submissions)
  }

  @Test
  fun revokedReplayDoesNotSurviveLaterRotation() {
    val gate = BarkupQueueGate()
    val workers = ArrayDeque<Runnable>()
    var enabled = true
    var submissions = 0
    val first = gate.beginBarrier()
    enqueueFresh(gate, { workers.addLast(it) }, { enabled }, { submissions++ })
    gate.endBarrier(first)?.let { enqueueReplay(gate, it, { worker -> workers.addLast(worker) }, { enabled }, { submissions++ }) }
    enabled = false
    workers.removeFirst().run()
    enabled = true
    assertEquals(null, gate.endBarrier(gate.beginBarrier()))
    assertEquals(0, submissions)
  }

  @Test
  fun freshRequestWaitsForDisabledReplayToReleaseGate() {
    val gate = BarkupQueueGate()
    val workers = java.util.concurrent.LinkedBlockingQueue<Runnable>()
    val replayChecked = CountDownLatch(1)
    val releaseReplay = CountDownLatch(1)
    val freshChecked = CountDownLatch(1)
    val executor = Executors.newFixedThreadPool(2)
    val submissions = java.util.concurrent.atomic.AtomicInteger()
    try {
      val barrier = gate.beginBarrier()
      enqueueFresh(gate, { workers.add(it) }, { true }, { submissions.incrementAndGet() })
      val replay = checkNotNull(gate.endBarrier(barrier))
      enqueueReplay(gate, replay, { workers.add(it) }, {
        assertTrue(Thread.holdsLock(gate))
        replayChecked.countDown()
        check(releaseReplay.await(5, TimeUnit.SECONDS))
        false
      }, { submissions.incrementAndGet() })
      val replayWorker = executor.submit { checkNotNull(workers.poll(5, TimeUnit.SECONDS)).run() }
      assertTrue(replayChecked.await(5, TimeUnit.SECONDS))
      val fresh = executor.submit {
        enqueueFresh(gate, { workers.add(it) }, { freshChecked.countDown(); true }, { submissions.incrementAndGet() })
      }
      assertTrue(freshChecked.await(5, TimeUnit.SECONDS))
      releaseReplay.countDown()
      replayWorker.get(5, TimeUnit.SECONDS)
      fresh.get(5, TimeUnit.SECONDS)
      checkNotNull(workers.poll(5, TimeUnit.SECONDS)).run()
      assertEquals(1, submissions.get())
    } finally {
      releaseReplay.countDown()
      executor.shutdownNow()
    }
  }

  @Test
  fun rotationWaitsForAnAdmittedSubmissionBeforeCancelingAndDraining() {
    val gate = BarkupQueueGate()
    val addEntered = CountDownLatch(1)
    val releaseAdd = CountDownLatch(1)
    val rotationStarted = CountDownLatch(1)
    val barrierEntered = CountDownLatch(1)
    val executor = Executors.newFixedThreadPool(2)
    val activeJobs = mutableSetOf<String>()
    val events = mutableListOf<String>()
    try {
      val add = executor.submit {
        gate.schedule {
          addEntered.countDown()
          check(releaseAdd.await(5, TimeUnit.SECONDS))
          activeJobs.add(CollieRemoteArchiveJob.PREPARATION_QUEUE)
        }
      }
      assertTrue(addEntered.await(5, TimeUnit.SECONDS))
      val rotation = executor.submit {
        rotationStarted.countDown()
        val barrier = gate.beginBarrier()
        barrierEntered.countDown()
        try {
          runBlocking {
            drainBackupQueues(
              cancel = { events += "cancel" },
              isEmpty = { queues -> activeJobs.none { it in queues } },
              wait = { events += "drain"; activeJobs.clear() }
            )
          }
          events += "account entropy pool"
          events += "media root key"
        } finally {
          gate.endBarrier(barrier)
        }
      }
      assertTrue(rotationStarted.await(5, TimeUnit.SECONDS))
      assertFalse(barrierEntered.await(100, TimeUnit.MILLISECONDS))
      releaseAdd.countDown()
      add.get(5, TimeUnit.SECONDS)
      rotation.get(5, TimeUnit.SECONDS)
      assertEquals(listOf("cancel", "drain", "account entropy pool", "media root key"), events)
    } finally {
      releaseAdd.countDown()
      executor.shutdownNow()
    }
  }

  @Test
  fun rotationWaitsForAllCanceledBarkupQueuesBeforeWritingKeys() = runBlocking {
    val preparation = CollieRemoteArchiveJob.PREPARATION_QUEUE
    val transfer = CollieRemoteArchiveJob.TRANSFER_QUEUE
    val manual = CollieRemoteArchiveJob.MANUAL_QUEUE
    val activeJobs = linkedSetOf(preparation, transfer, manual)
    val writes = mutableListOf<String>()
    var canceled: Set<String> = emptySet()

    drainBackupQueues(
      cancel = { canceled = it },
      isEmpty = { queues -> activeJobs.none { it in queues } },
      wait = {
        assertTrue(writes.isEmpty())
        activeJobs.remove(activeJobs.first())
      }
    )
    writes += "account entropy pool"
    writes += "media root key"

    assertEquals(setOf(LocalBackupJob.QUEUE, preparation, transfer, manual), canceled)
    assertTrue(activeJobs.isEmpty())
    assertEquals(listOf("account entropy pool", "media root key"), writes)
  }
  @Test
  fun backupTimeIsVisibleForEitherBackup() {
    assertFalse(LocalBackupsSettingsState().showBackupTime)
    assertTrue(LocalBackupsSettingsState(barkupEnabled = true).showBackupTime)
    assertTrue(LocalBackupsSettingsState(backupsEnabled = true).showBackupTime)
  }

  @Test
  fun transientFailuresRetryAndTerminalStatusesFail() {
    assertTrue(CollieRemoteArchiveJob.shouldRetry(null))
    assertTrue(CollieRemoteArchiveJob.shouldRetry(503))
    listOf(400, 401, 403, 507).forEach { assertFalse(CollieRemoteArchiveJob.shouldRetry(it)) }
  }

  @Test
  fun legacyQueueCancellationCannotCancelPreparation() {
    assertNotEquals(LocalBackupJob.QUEUE, CollieRemoteArchiveJob.PREPARATION_QUEUE)
    assertNotEquals(CollieRemoteArchiveJob.TRANSFER_QUEUE, CollieRemoteArchiveJob.PREPARATION_QUEUE)
  }

  @Test
  fun keyRotationBarrierBlocksSchedulingUntilReleased() {
    val gate = BarkupQueueGate()
    val scheduled = mutableListOf<String>()
    val beforeBarrier = checkNotNull(gate.currentEpoch())

    assertTrue(gate.schedule(beforeBarrier) { scheduled += "preparation" })
    val barrier = gate.beginBarrier()

    assertFalse(gate.schedule { scheduled += "external" })
    assertFalse(gate.schedule(beforeBarrier) { scheduled += "stale transfer" })
    assertEquals(listOf("preparation"), scheduled)

    assertEquals(null, gate.endBarrier(barrier))
    val afterBarrier = checkNotNull(gate.currentEpoch())
    assertFalse(gate.schedule(beforeBarrier) { scheduled += "stale transfer" })
    assertTrue(gate.schedule(afterBarrier) { scheduled += "new preparation" })
    assertEquals(listOf("preparation", "new preparation"), scheduled)
  }

  @Test
  fun freshRequestsDuringRotationCoalesceIntoOneReplay() {
    val gate = BarkupQueueGate()
    val barrier = gate.beginBarrier()
    assertFalse(gate.schedule(deferIfBarred = true) { error("Scheduled while barred") })
    assertFalse(gate.schedule(deferIfBarred = true) { error("Scheduled while barred") })
    val replay = checkNotNull(gate.endBarrier(barrier))
    assertEquals(null, gate.endBarrier(barrier))
    assertTrue(gate.schedule(replay, replay = true) { })
    assertEquals(null, gate.endBarrier(gate.beginBarrier()))
  }

  @Test
  fun staleFollowUpDoesNotRequestReplay() {
    val gate = BarkupQueueGate()
    val oldEpoch = checkNotNull(gate.currentEpoch())
    val barrier = gate.beginBarrier()
    assertFalse(gate.schedule(oldEpoch) { error("Scheduled while barred") })
    assertEquals(null, gate.endBarrier(barrier))
    assertFalse(gate.schedule(oldEpoch) { error("Scheduled after rotation") })
  }

  @Test
  fun nestedOrStaleBarrierReleaseCannotReopenScheduling() {
    val gate = BarkupQueueGate()
    val firstBarrier = gate.beginBarrier()
    assertFalse(gate.schedule(deferIfBarred = true) { error("Scheduled while barred") })
    val secondBarrier = gate.beginBarrier()

    assertEquals(null, gate.endBarrier(firstBarrier))

    assertEquals(null, gate.currentEpoch())
    assertFalse(gate.schedule { })

    assertTrue(gate.endBarrier(secondBarrier) != null)
    assertEquals(null, gate.endBarrier(secondBarrier))
    assertTrue(gate.currentEpoch() != null)
  }

  @Test
  fun postFinalizePruneHandlesSuccessConflictAndTransientErrorsNonFatally() {
    assertEquals(
      CollieRemoteArchiveJob.PruneOutcome.Pruned(12_345L),
      CollieRemoteArchiveJob.pruneAfterFinalize { BarkupPruneResult.Pruned(12_345L) }
    )
    assertEquals(
      CollieRemoteArchiveJob.PruneOutcome.Conflict,
      CollieRemoteArchiveJob.pruneAfterFinalize { BarkupPruneResult.Conflict }
    )
    assertEquals(
      CollieRemoteArchiveJob.PruneOutcome.Inactive,
      CollieRemoteArchiveJob.pruneAfterFinalize { throw BarkupInactive() }
    )
    assertEquals(
      CollieRemoteArchiveJob.PruneOutcome.Failed(503),
      CollieRemoteArchiveJob.pruneAfterFinalize { throw BarkupHttpException(503) }
    )
    assertEquals(
      CollieRemoteArchiveJob.PruneOutcome.Failed(401),
      CollieRemoteArchiveJob.pruneAfterFinalize { throw BarkupHttpException(401) }
    )
    assertEquals(
      CollieRemoteArchiveJob.PruneOutcome.Failed(null),
      CollieRemoteArchiveJob.pruneAfterFinalize { throw IOException("connection reset") }
    )
  }

  @Test
  fun transferJobRunKeepsSuccessWhenPruneFilesFails() {
    val aci = ServiceId.ACI.from(UUID.randomUUID())
    val accountKey = "$aci:1"
    val enrollment = CollieBarkupValues.Enrollment("enroll-prune", accountKey, barkupApi("https://backup.example"), "tok-prune")
    val aep = AccountEntropyPool.generate()
    val noBackupDir = Files.createTempDirectory("barkup-job-run-test").toFile()

    val accountValues = mockk<AccountValues>(relaxed = true) {
      every { isRegistered } returns true
      every { isUnauthorizedReceived } returns false
      every { this@mockk.aci } returns aci
      every { requireAci() } returns aci
      every { deviceId } returns 1
      every { accountEntropyPoolOrNull } returns aep
    }
    val backupValues = mockk<BackupValues>(relaxed = true) {
      every { messageBackupKey } returns MessageBackupKey(ByteArray(32) { 7 })
    }
    val collieBarkupValues = mockk<CollieBarkupValues>(relaxed = true) {
      every { enrollment(accountKey) } returns enrollment
    }
    val app = mockk<Application>(relaxed = true) {
      every { noBackupFilesDir } returns noBackupDir
    }

    val previousApp = ApplicationInstance.getOrNull()
    ApplicationInstance.setForTests(app)
    mockkObject(CollieFlags)
    mockkObject(BarkupConditions)
    every { BarkupConditions.check(any(), any(), any(), any()) } returns null
    mockkObject(SignalStore)
    mockkStatic(KeyCachingService::class)
    mockkConstructor(BarkupArchive::class)
    mockkConstructor(BarkupClient::class)
    try {
      every { CollieFlags.barkupRemoteBackup } returns true
      every { SignalStore.isInitialized } returns true
      every { SignalStore.account } returns accountValues
      every { SignalStore.backup } returns backupValues
      every { SignalStore.collieBarkup } returns collieBarkupValues
      every { KeyCachingService.isLocked() } returns false
      every { anyConstructed<BarkupArchive>().hasPending(any()) } returns true
      every { anyConstructed<BarkupArchive>().publish(any(), any(), any()) } just Runs
      every { anyConstructed<BarkupArchive>().clear() } just Runs
      every { anyConstructed<BarkupArchive>().completedAt(any()) } returns null
      every { anyConstructed<BarkupArchive>().markCompleted(any(), any(), any()) } just Runs

      val parameters = Job.Parameters.Builder().setQueue(CollieRemoteArchiveJob.TRANSFER_QUEUE).build()
      val serialized = "T${enrollment.id}".toByteArray(Charsets.US_ASCII)

      // 503 from pruneFiles() must not turn a finalized backup into retry/failure.
      every { anyConstructed<BarkupClient>().pruneFiles() } throws BarkupHttpException(503)
      val result503 = CollieRemoteArchiveJob.Factory().create(parameters, serialized).run()
      assertTrue(result503.isSuccess)

      // Connection IOException from pruneFiles() must also keep Result.success().
      every { anyConstructed<BarkupClient>().pruneFiles() } throws IOException("connection reset")
      val resultIo = CollieRemoteArchiveJob.Factory().create(parameters, serialized).run()
      assertTrue(resultIo.isSuccess)

      // 409 Conflict from pruneFiles() must also keep Result.success().
      every { anyConstructed<BarkupClient>().pruneFiles() } returns BarkupPruneResult.Conflict
      val resultConflict = CollieRemoteArchiveJob.Factory().create(parameters, serialized).run()
      assertTrue(resultConflict.isSuccess)

      verify(exactly = 3) { anyConstructed<BarkupArchive>().publish(any(), any(), any()) }
      verify(exactly = 3) { anyConstructed<BarkupArchive>().clear() }
      verify(exactly = 3) { collieBarkupValues.setStatus(enrollment, CollieBarkupValues.Status.READY, any()) }
      verify(exactly = 3) { anyConstructed<BarkupClient>().pruneFiles() }
    } finally {
      unmockkConstructor(BarkupClient::class)
      unmockkConstructor(BarkupArchive::class)
      unmockkStatic(KeyCachingService::class)
      unmockkObject(SignalStore)
      unmockkObject(CollieFlags)
      unmockkObject(BarkupConditions)
      if (previousApp != null) {
        ApplicationInstance.setForTests(previousApp)
      } else {
        ApplicationInstance.clearForTests()
      }
      noBackupDir.deleteRecursively()
    }
  }
}
