/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package im.molly.unifiedpush.recovery

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.flags.CollieFlags

/**
 * Persisted, network-constrained [JobService] for checking pending `until_reconnect`
 * erase commands across process death and transient connectivity failures.
 *
 * Uses two distinct jobs:
 * - [PERIODIC_JOB_ID]: persisted periodic check (15 min minimum interval on Android)
 *   for future process death; only scheduled when not already pending so app starts
 *   never reset or loop it.
 * - [JOB_ID]: one-shot exponential backoff retry after a transient failure.
 *
 * Both are cancelled immediately on revocation, relink, reset, or disabling
 * erase / post-unlink consent. Android JobScheduler cannot wake a force-stopped app
 * until the user launches it again, and exact timing is subject to OS Doze/battery policy.
 */
class RemoteRecoveryReconnectJob : JobService() {

  override fun onStartJob(params: JobParameters): Boolean {
    if (!CollieFlags.remoteRecovery) {
      cancel(this)
      return false
    }
    val appContext = applicationContext
    val isPeriodic = params.jobId == PERIODIC_JOB_ID
    SignalExecutors.BOUNDED_IO.execute {
      val needsReschedule = try {
        when (RemoteRecoveryHandler.checkPendingReconnectDetailed(appContext)) {
          is RemoteRecoveryHandler.ReconnectCheckOutcome.ArmedNoPending -> {
            ensurePeriodicScheduled(appContext)
            false
          }
          is RemoteRecoveryHandler.ReconnectCheckOutcome.ArmedPendingCommitted -> false
          is RemoteRecoveryHandler.ReconnectCheckOutcome.StateChanged -> false
          is RemoteRecoveryHandler.ReconnectCheckOutcome.NotEligible -> {
            cancel(appContext)
            false
          }
          is RemoteRecoveryHandler.ReconnectCheckOutcome.Failed -> {
            if (isPeriodic) {
              schedule(appContext)
              false
            } else {
              true
            }
          }
        }
      } catch (t: Throwable) {
        Log.w(TAG, "Scheduled recovery reconnect job failed safely.", t)
        !isPeriodic
      }
      jobFinished(params, needsReschedule)
    }
    return true
  }

  override fun onStopJob(params: JobParameters): Boolean = params.jobId == JOB_ID

  companion object {
    private val TAG = Log.tag(RemoteRecoveryReconnectJob::class.java)
    const val JOB_ID = 0x5243_0001
    const val PERIODIC_JOB_ID = 0x5243_0002
    const val INITIAL_BACKOFF_MS = 15_000L
    const val PERIODIC_INTERVAL_MS = 15 * 60_000L

    /** Ensures the persisted periodic job exists without replacing an already scheduled one. */
    @JvmStatic
    fun ensurePeriodicScheduled(context: Context) {
      if (!CollieFlags.remoteRecovery) return
      val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
      if (scheduler.getPendingJob(PERIODIC_JOB_ID) != null) return
      val component = ComponentName(context, RemoteRecoveryReconnectJob::class.java)
      val info = JobInfo.Builder(PERIODIC_JOB_ID, component)
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        .setPeriodic(PERIODIC_INTERVAL_MS)
        .setPersisted(true)
        .build()
      try {
        scheduler.schedule(info)
      } catch (t: Throwable) {
        Log.w(TAG, "Unable to schedule periodic recovery reconnect job.", t)
      }
    }

    /** Schedules a one-shot retry job with exponential backoff and ensures periodic coverage. */
    @JvmStatic
    fun schedule(context: Context) {
      if (!CollieFlags.remoteRecovery) return
      ensurePeriodicScheduled(context)
      val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
      val component = ComponentName(context, RemoteRecoveryReconnectJob::class.java)
      val info = JobInfo.Builder(JOB_ID, component)
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        .setBackoffCriteria(INITIAL_BACKOFF_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
        .setPersisted(true)
        .build()
      try {
        scheduler.schedule(info)
      } catch (t: Throwable) {
        Log.w(TAG, "Unable to schedule recovery reconnect retry job.", t)
      }
    }

    @JvmStatic
    fun cancel(context: Context) {
      val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
      try {
        scheduler.cancel(JOB_ID)
        scheduler.cancel(PERIODIC_JOB_ID)
      } catch (t: Throwable) {
        Log.w(TAG, "Unable to cancel recovery reconnect jobs.", t)
      }
    }
  }
}
