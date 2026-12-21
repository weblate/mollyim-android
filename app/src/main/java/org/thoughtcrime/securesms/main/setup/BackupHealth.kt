/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.main.setup

import androidx.annotation.WorkerThread
import org.signal.appsettings.home.BackupFailureState
import org.thoughtcrime.securesms.components.settings.app.AppSettingsRepository
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob
import org.thoughtcrime.securesms.keyvalue.CollieBarkupValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import kotlin.time.Duration.Companion.days

/** Whether the backups the person turned on are working, whichever kind they use. */
object BackupHealth {

  /** One missed backup is normal. Say something only once there has been no good one for this long. */
  val GRACE_MS = 3.days.inWholeMilliseconds

  /**
   * One kind of backup that is turned on.
   *
   * @property failed the last attempt gave up.
   * @property tryingSinceMs when the current attempt began, or 0 when none is running. A server that cannot be reached
   *   is retried without ever giving up, so a very long attempt counts as a failure too.
   * @property lastSuccessMs when it last worked, or 0 for never.
   */
  data class Method(val failed: Boolean, val lastSuccessMs: Long, val tryingSinceMs: Long = 0)

  /** Each kind counts on its own: someone who turned on two wants to know when either stops. */
  fun isFailing(methods: List<Method>, nowMs: Long): Boolean = methods.any { method ->
    val stuck = method.tryingSinceMs > 0 && nowMs - method.tryingSinceMs >= GRACE_MS
    (method.failed || stuck) && nowMs - method.lastSuccessMs >= GRACE_MS
  }

  @WorkerThread
  fun enabledMethods(): List<Method> = buildList {
    val backup = SignalStore.backup
    if (backup.newLocalBackupsEnabled) {
      add(Method(failed = backup.newLocalBackupsLastBackupFailed, lastSuccessMs = backup.newLocalBackupsLastBackupTime))
    }
    if (SignalStore.account.isRegistered && backup.areBackupsEnabled) {
      val failure = AppSettingsRepository.getBackupFailureState()
      add(
        Method(
          failed = failure == BackupFailureState.COULD_NOT_COMPLETE_BACKUP || failure == BackupFailureState.OUT_OF_STORAGE_SPACE,
          lastSuccessMs = backup.lastBackupTime
        )
      )
    }
    CollieRemoteArchiveJob.account()?.let { SignalStore.collieBarkup.summary(it) }?.let { barkup ->
      add(
        Method(
          failed = barkup.status == CollieBarkupValues.Status.FAILED || barkup.status == CollieBarkupValues.Status.MISSING_MEDIA,
          lastSuccessMs = barkup.lastSuccess,
          tryingSinceMs = if (barkup.status == CollieBarkupValues.Status.WORKING) barkup.workingSince else 0
        )
      )
    }
  }
}
