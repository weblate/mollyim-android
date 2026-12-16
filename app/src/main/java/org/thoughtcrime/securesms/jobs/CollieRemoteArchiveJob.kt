/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.jobs

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupArchive
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupClient
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupHttpException
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupInactive
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupMissingMedia
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupPruneResult
import org.thoughtcrime.securesms.backup.v2.local.BackupMediaSelection
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobmanager.Job
import org.thoughtcrime.securesms.jobmanager.impl.NetworkConstraint
import org.thoughtcrime.securesms.keyvalue.CollieBarkupValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.service.KeyCachingService
import java.io.File
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Serializes queue additions with backup key rotation and rejects work from an older epoch. */
internal class BarkupQueueGate {
  private var epoch = 0L
  private var barred = false
  private var deferredRequest = false
  private var pendingReplayEpoch: Long? = null

  @Synchronized
  fun currentEpoch(): Long? = if (barred) null else epoch

  @Synchronized
  fun isCurrent(expectedEpoch: Long): Boolean = !barred && epoch == expectedEpoch

  @Synchronized
  fun acceptsManualRequests(): Boolean = !barred && pendingReplayEpoch == null

  @Synchronized
  fun beginExternalRequest(): Long? {
    if (barred) {
      deferredRequest = true
      return null
    }
    return if (pendingReplayEpoch == epoch) null else epoch
  }

  @Synchronized
  fun schedule(expectedEpoch: Long? = null, deferIfBarred: Boolean = false, replay: Boolean = false, action: () -> Unit): Boolean {
    if (barred) {
      if (deferIfBarred) deferredRequest = true
      return false
    }
    if (expectedEpoch != null && epoch != expectedEpoch) return false
    if (replay) {
      if (pendingReplayEpoch != expectedEpoch) return false
      pendingReplayEpoch = null
    }
    action()
    return true
  }

  @Synchronized
  fun beginBarrier(): Long {
    if (pendingReplayEpoch != null) {
      deferredRequest = true
      pendingReplayEpoch = null
    }
    epoch += 1
    barred = true
    return epoch
  }

  @Synchronized
  fun endBarrier(barrierEpoch: Long): Long? {
    if (!barred || epoch != barrierEpoch) return null
    barred = false
    if (!deferredRequest) return null
    deferredRequest = false
    pendingReplayEpoch = epoch
    return epoch
  }
}

internal fun enqueueFresh(
  gate: BarkupQueueGate,
  executor: (Runnable) -> Unit,
  isEnabled: () -> Boolean,
  submit: () -> Unit
) {
  if (!isEnabled()) return
  val requestEpoch = gate.beginExternalRequest() ?: return
  executor(
    Runnable {
      if (!isEnabled()) return@Runnable
      gate.schedule(expectedEpoch = requestEpoch, deferIfBarred = true) { submit() }
    }
  )
}

internal fun enqueueReplay(
  gate: BarkupQueueGate,
  replayEpoch: Long,
  executor: (Runnable) -> Unit,
  isEnabled: () -> Boolean,
  submit: () -> Unit
) {
  executor(
    Runnable {
      gate.schedule(expectedEpoch = replayEpoch, replay = true) {
        if (isEnabled()) submit()
      }
    }
  )
}

/**
 * Serializes V2 database exports with on-device backup. Preparation and transfer use
 * separate queues so retries cannot block scheduled on-device backups.
 */
class CollieRemoteArchiveJob private constructor(
  parameters: Parameters,
  private val enrollmentId: String,
  private val transfer: Boolean,
  private val manualSelection: BackupMediaSelection?,
  private val onEnqueued: (() -> Unit)? = null
) : Job(parameters) {
  enum class ManualEnqueueResult {
    ENQUEUED,
    ROTATION_IN_PROGRESS,
    ENROLLMENT_CHANGED,
    FAILED
  }

  @Volatile
  private var runningClient: BarkupClient? = null

  companion object {
    const val KEY = "CollieRemoteArchiveJob"
    const val PREPARATION_QUEUE = "__BARKUP_PREPARATION__"
    const val TRANSFER_QUEUE = "__BARKUP_TRANSFER__"
    const val MANUAL_QUEUE = "__BARKUP_MANUAL__"
    internal fun shouldRetry(status: Int?): Boolean = status == null || status == 408 || status == 429 || (status in 500..599 && status != 507)

    private val TAG = Log.tag(CollieRemoteArchiveJob::class)
    private val archiveLock = ReentrantLock()
    private val queueGate = BarkupQueueGate()

    @Volatile
    private var archiveOwner: String? = null

    internal fun account(): String? {
      if (!CollieFlags.barkupRemoteBackup || !SignalStore.isInitialized || KeyCachingService.isLocked()) return null
      val account = SignalStore.account
      if (!account.isRegistered || account.isUnauthorizedReceived) return null
      return account.aci?.let { "${it.toString()}:${account.deviceId}" }
    }

    private fun activeEnrollment(): CollieBarkupValues.Enrollment? = account()?.let(SignalStore.collieBarkup::enrollment)

    @JvmStatic
    fun isEnabled(): Boolean = account()?.let { SignalStore.collieBarkup.enrollment(it) } != null

    @JvmStatic
    fun enqueue() {
      enqueueFresh(
        gate = queueGate,
        executor = SignalExecutors.BOUNDED_IO::execute,
        isEnabled = { CollieFlags.barkupRemoteBackup && activeEnrollment() != null },
        submit = { activeEnrollment()?.let { addJob(it.id, false) } }
      )
    }

    suspend fun enqueueManual(selection: BackupMediaSelection, expectedEnrollmentId: String): ManualEnqueueResult = withContext(Dispatchers.IO) {
      val persisted = CompletableDeferred<Unit>()
      val rejected = synchronized(queueGate) {
        val enrollment = activeEnrollment()?.takeIf { it.id == expectedEnrollmentId }
        when {
          enrollment == null -> ManualEnqueueResult.ENROLLMENT_CHANGED
          !queueGate.acceptsManualRequests() -> ManualEnqueueResult.ROTATION_IN_PROGRESS
          else -> {
            try {
              // JobManager submits inline off the main thread. Keep admission and
              // insertion together so a rotation cannot drain between them.
              addJob(enrollment.id, false, selection) { persisted.complete(Unit) }
              null
            } catch (e: RuntimeException) {
              Log.w(TAG, "Failed to queue manual Barkup backup", e)
              ManualEnqueueResult.FAILED
            }
          }
        }
      }
      rejected ?: if (withTimeoutOrNull(5_000) { persisted.await() } != null) {
        ManualEnqueueResult.ENQUEUED
      } else {
        ManualEnqueueResult.FAILED
      }
    }

    private fun addJob(
      id: String,
      transfer: Boolean,
      selection: BackupMediaSelection? = null,
      onEnqueued: (() -> Unit)? = null
    ) {
      val manual = selection != null
      val parameters = Parameters.Builder()
        .setQueue(when {
          manual -> MANUAL_QUEUE
          transfer -> TRANSFER_QUEUE
          else -> PREPARATION_QUEUE
        })
        .setMaxAttempts(if (transfer || manual) 5 else Parameters.UNLIMITED)
      // Allow one replacement to wait while a revoked enrollment's job leaves the queue.
      if (!manual) parameters.setMaxInstancesForQueue(2)
      if (transfer || manual) parameters.addConstraint(NetworkConstraint.KEY)
      AppDependencies.jobManager.add(CollieRemoteArchiveJob(parameters.build(), id, transfer, selection, onEnqueued))
    }

    private fun enqueue(id: String, transfer: Boolean, expectedEpoch: Long) {
      SignalExecutors.BOUNDED_IO.execute {
        queueGate.schedule(expectedEpoch) {
          addJob(id, transfer)
        }
      }
    }

    /** Closes Barkup scheduling before callers cancel and drain its queues. */
    internal fun beginKeyRotationBarrier(): Long = queueGate.beginBarrier()

    /** Reopens Barkup scheduling after the key rotation has completed. */
    internal fun endKeyRotationBarrier(epoch: Long) {
      val replayEpoch = queueGate.endBarrier(epoch) ?: return
      enqueueReplay(
        gate = queueGate,
        replayEpoch = replayEpoch,
        executor = SignalExecutors.BOUNDED_IO::execute,
        isEnabled = { CollieFlags.barkupRemoteBackup && activeEnrollment() != null },
        submit = { activeEnrollment()?.let { addJob(it.id, false) } }
      )
    }

    @JvmStatic
    fun disconnect(): Boolean {
      if (!CollieFlags.barkupRemoteBackup || !SignalStore.isInitialized) return true
      return try {
        SignalStore.collieBarkup.disable { revoked ->
          val jobs = AppDependencies.jobManager
          jobs.cancelInQueue(LocalBackupJob.QUEUE, KEY)
          jobs.cancelAllInQueue(PREPARATION_QUEUE)
          jobs.cancelAllInQueue(TRANSFER_QUEUE)
          jobs.cancelAllInQueue(MANUAL_QUEUE)
          SignalExecutors.BOUNDED_IO.execute {
            archiveLock.withLock {
              try {
                archive(manual = false).discardEnrollment(revoked)
                archive(manual = true).discardEnrollment(revoked)
              } catch (_: IOException) {
                Log.w(TAG, "Unable to discard staged Barkup files")
              }
            }
          }
        }
        true
      } catch (_: IOException) {
        Log.w(TAG, "Unable to remove Barkup enrollment")
        false
      }
    }

    internal fun pruneAfterFinalize(prune: () -> BarkupPruneResult): PruneOutcome {
      return try {
        when (val result = prune()) {
          is BarkupPruneResult.Pruned -> {
            Log.i(TAG, "Barkup pruned ${result.removedBytes} unreferenced bytes")
            PruneOutcome.Pruned(result.removedBytes)
          }
          BarkupPruneResult.Conflict -> {
            Log.i(TAG, "Barkup prune skipped while another upload or snapshot stage is active")
            PruneOutcome.Conflict
          }
        }
      } catch (_: BarkupInactive) {
        PruneOutcome.Inactive
      } catch (error: IOException) {
        val status = (error as? BarkupHttpException)?.status
        Log.w(TAG, if (status != null) "Barkup prune failed with HTTP $status after snapshot finalization" else "Barkup prune failed after snapshot finalization")
        PruneOutcome.Failed(status)
      }
    }

    private fun archive(manual: Boolean): BarkupArchive {
      val path = if (manual) "barkup-manual" else "barkup"
      return BarkupArchive(File(AppDependencies.application.noBackupFilesDir, path))
    }

  }

  internal sealed interface PruneOutcome {
    data class Pruned(val removedBytes: Long) : PruneOutcome
    data object Conflict : PruneOutcome
    data object Inactive : PruneOutcome
    data class Failed(val status: Int?) : PruneOutcome
  }

  private fun scope(enrollment: CollieBarkupValues.Enrollment): String {
    val backupId = SignalStore.backup.messageBackupKey.deriveBackupId(SignalStore.account.requireAci())
    val fullScope = "${enrollment.id}:${backupId.value.toByteString().hex()}"
    val identity = manualSelection?.let { "$fullScope:$id:${it.mask}" } ?: fullScope
    return identity.encodeUtf8().sha256().hex()
  }

  override fun onAdded() {
    onEnqueued?.invoke()
  }

  override fun getFactoryKey(): String = KEY

  override fun serialize(): ByteArray {
    val policy = manualSelection?.let { ":${it.mask}" }.orEmpty()
    return "${if (transfer) "T" else "E"}$enrollmentId$policy".toByteArray(Charsets.US_ASCII)
  }

  override fun run(): Result {
    if (!CollieFlags.barkupRemoteBackup) return Result.success()
    val queueEpoch = queueGate.currentEpoch() ?: return Result.success()
    val enrollment = activeEnrollment()?.takeIf { it.id == enrollmentId } ?: return Result.success()
    if (!transfer && parameters.queue == LocalBackupJob.QUEUE) {
      enqueue(enrollment.id, false, queueEpoch)
      return Result.success()
    }
    val archiveScope = scope(enrollment)
    val manual = manualSelection != null
    val archive = archive(manual)
    if (!archiveLock.tryLock()) {
      // A request for the archive already being uploaded is covered by that backup.
      if (!manual && !transfer && archiveOwner == archiveScope) return Result.success()
      return Result.retry(if (transfer || manual) defaultBackoff() else 1000)
    }

    try {
      archiveOwner = archiveScope
      val entropyPool = SignalStore.account.accountEntropyPoolOrNull?.value ?: return Result.failure()
      val checkActive = {
        if (isCanceled || !queueGate.isCurrent(queueEpoch) || activeEnrollment()?.id != enrollment.id || SignalStore.account.accountEntropyPoolOrNull?.value != entropyPool) throw BarkupInactive()
      }
      checkActive()
      if (manual) {
        archive.completedAt(archiveScope)?.let { completedAt ->
          archive.clearStaging()
          SignalStore.collieBarkup.setStatus(enrollment, CollieBarkupValues.Status.READY, completedAt)
          return Result.success()
        }
      }
      val client = BarkupClient(enrollment.api, enrollment.token, checkActive = checkActive)
      runningClient = client
      if (!transfer && !archive.hasPending(archiveScope)) {
        SignalStore.collieBarkup.setStatus(enrollment, CollieBarkupValues.Status.WORKING)
        val inventory = client.mediaInventory()
        LocalArchiveJob.exportLock.withLock {
          checkActive()
          archive.prepare(archiveScope, enrollment.id, inventory, manualSelection ?: BackupMediaSelection.ALL, checkActive)
        }
      }
      checkActive()
      if (transfer || manual) {
        if (!archive.hasPending(archiveScope)) return Result.success()
        archive.publish(archiveScope, client, checkActive)
        checkActive()
        val completedAt = System.currentTimeMillis()
        if (manual) {
          archive.markCompleted(archiveScope, enrollment.id, completedAt)
          archive.clearStaging()
        } else {
          archive.clear()
        }
        SignalStore.collieBarkup.setStatus(enrollment, CollieBarkupValues.Status.READY, completedAt)
        pruneAfterFinalize { client.pruneFiles() }
      } else {
        enqueue(enrollment.id, true, queueEpoch)
      }
      return Result.success()
    } catch (_: BarkupInactive) {
      return Result.success()
    } catch (_: BarkupMissingMedia) {
      archive.clear()
      if (manual) return Result.retry(defaultBackoff())
      enqueue(enrollment.id, false, queueEpoch)
      return Result.success()
    } catch (error: IOException) {
      val status = (error as? BarkupHttpException)?.status
      Log.w(TAG, if (status != null) "Barkup request failed with HTTP $status" else "Barkup backup failed")
      return if (shouldRetry(status) || (manual && status == 409)) Result.retry(defaultBackoff()) else Result.failure()
    } finally {
      runningClient = null
      archiveOwner = null
      archiveLock.unlock()
    }
  }

  override fun onCanceled() {
    runningClient?.cancel()
  }

  override fun onFailure() {
    if (!CollieFlags.barkupRemoteBackup || isCanceled) return
    val enrollment = activeEnrollment()?.takeIf { it.id == enrollmentId } ?: return
    SignalStore.collieBarkup.setStatus(enrollment, CollieBarkupValues.Status.FAILED)
  }

  class Factory : Job.Factory<CollieRemoteArchiveJob> {
    override fun create(parameters: Parameters, serializedData: ByteArray?): CollieRemoteArchiveJob {
      val state = serializedData?.toString(Charsets.US_ASCII).orEmpty()
      val parts = state.drop(1).split(':', limit = 2)
      val selection = parts.getOrNull(1)?.let { BackupMediaSelection.fromMask(it.toInt()) }
      return CollieRemoteArchiveJob(parameters, parts[0], state.firstOrNull() == 'T', selection)
    }
  }
}
