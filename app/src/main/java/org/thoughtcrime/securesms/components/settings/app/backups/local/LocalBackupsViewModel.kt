/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.backups.local

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.signal.core.ui.util.StorageUtil
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.LocalExportProgress
import org.thoughtcrime.securesms.backup.v2.local.ArchiveFileSystem
import org.thoughtcrime.securesms.components.settings.app.backups.remote.BackupKeyCredentialManagerHandler
import org.thoughtcrime.securesms.components.settings.app.backups.remote.BackupKeySaveState
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob
import org.thoughtcrime.securesms.jobs.LocalArchiveJob
import org.thoughtcrime.securesms.jobs.LocalBackupJob
import org.thoughtcrime.securesms.jobs.LocalBackupJobApi29
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.keyvalue.protos.LocalBackupCreationProgress
import org.thoughtcrime.securesms.preferences.RoundSyncBackupSettings
import org.thoughtcrime.securesms.util.BackupUtil
import org.thoughtcrime.securesms.util.DateUtils
import org.thoughtcrime.securesms.util.formatHours
import java.time.LocalTime
import java.util.Locale

/**
 * Unified data model backups. Shares the same schema and file breakout as remote backups/.
 */
class LocalBackupsViewModel : ViewModel(), BackupKeyCredentialManagerHandler {

  companion object {
    private val TAG = Log.tag(LocalBackupsViewModel::class)
  }

  private val internalSettingsState = MutableStateFlow(
    LocalBackupsSettingsState(
      backupsEnabled = SignalStore.backup.newLocalBackupsEnabled,
      folderDisplayName = getDisplayName(AppDependencies.application, SignalStore.backup.newLocalBackupsDirectory)
    )
  )

  private val internalBackupState = MutableStateFlow(LocalBackupsKeyState())
  private val folderChangeLock = Mutex()

  val settingsState = internalSettingsState
  val backupState = internalBackupState

  init {
    val applicationContext = AppDependencies.application

    viewModelScope.launch {
      SignalStore.backup.newLocalBackupsEnabledFlow.collect { enabled ->
        internalSettingsState.update { it.copy(backupsEnabled = enabled) }
      }
    }

    viewModelScope.launch {
      SignalStore.backup.newLocalBackupsDirectoryFlow.collect { directory ->
        internalSettingsState.update { it.copy(folderDisplayName = getDisplayName(applicationContext, directory)) }
      }
    }

    viewModelScope.launch {
      SignalStore.backup.newLocalBackupsLastBackupTimeFlow.collect { lastBackupTime ->
        internalSettingsState.update { it.copy(lastBackupLabel = calculateLastBackupTimeString(applicationContext, lastBackupTime)) }
      }
    }

    viewModelScope.launch {
      LocalExportProgress.encryptedProgress.collect { progress ->
        internalSettingsState.update { it.copy(progress = progress) }
      }
    }
  }

  /**
   * Keeps access to [uri], the folder the user picked for on-device backups, and makes it the backup location. A null
   * [uri] means the picker was cancelled.
   */
  fun onBackupDirectorySelected(context: Context, uri: Uri?) {
    if (uri == null) {
      Log.w(TAG, "Unified backup location selection cancelled or failed")
      return
    }

    Log.i(TAG, "Backup location selected: $uri")
    val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    context.contentResolver.takePersistableUriPermission(uri, takeFlags)
    SignalStore.backup.newLocalBackupsDirectory = uri.toString()
  }

  /**
   * Moves the backup location to [uri] while backups stay on. Existing backups are not moved. Keeps the current folder
   * when Collie can't write to [uri], because losing access to the backup folder turns backups off. Changes run one at a
   * time, so the folder picked last wins.
   */
  suspend fun changeBackupDirectory(context: Context, uri: Uri): BackupFolderChangeResult = folderChangeLock.withLock {
    withContext(Dispatchers.IO) {
      if (uri.toString() == SignalStore.backup.newLocalBackupsDirectory) {
        return@withContext BackupFolderChangeResult.UNCHANGED
      }

      val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
      try {
        context.contentResolver.takePersistableUriPermission(uri, flags)
      } catch (e: SecurityException) {
        Log.w(TAG, "Unable to keep access to the new backup folder", e)
        return@withContext BackupFolderChangeResult.FAILED
      }

      // Open the folder the way a backup does, because a folder can look writable and still refuse new files.
      if (ArchiveFileSystem.fromUri(context, uri) == null) {
        Log.w(TAG, "Unable to write to the new backup folder")
        context.contentResolver.releasePersistableUriPermission(uri, flags)
        return@withContext BackupFolderChangeResult.FAILED
      }

      SignalStore.backup.newLocalBackupsDirectory = uri.toString()
      BackupFolderChangeResult.CHANGED
    }
  }

  fun refreshSettingsState() {
    val context = AppDependencies.application
    val roundSyncSummary = RoundSyncBackupSettings.summary(context)
    val backupTime = LocalTime.of(SignalStore.settings.backupHour, SignalStore.settings.backupMinute).formatHours(context)

    val userUnregistered = SignalStore.account.isUnauthorizedReceived || !SignalStore.account.isRegistered
    val clientDeprecated = SignalStore.misc.isClientDeprecated
    val legacyLocalBackupsEnabled = SignalStore.settings.isBackupEnabled && BackupUtil.canUserAccessBackupDirectory(context)
    val canTurnOn = !userUnregistered && (legacyLocalBackupsEnabled || !clientDeprecated)

    if (SignalStore.backup.newLocalBackupsEnabled) {
      if (!BackupUtil.canUserAccessUnifiedBackupDirectory(context)) {
        Log.w(TAG, "Lost access to backup directory, disabling backups")
        SignalStore.backup.newLocalBackupsEnabled = false
        SignalStore.backup.resetNewLocalBackupsStatus()
        cancelOnDeviceBackups()
      }
    } else {
      cancelOnDeviceBackups()
    }

    internalSettingsState.update {
      it.copy(
        canTurnOn = canTurnOn,
        barkupEnabled = CollieRemoteArchiveJob.isEnabled(),
        canViewKey = !userUnregistered,
        scheduleTimeLabel = backupTime,
        roundSyncSummary = roundSyncSummary,
        optimizeStorageEnabled = SignalStore.backup.optimizeStorage
      )
    }
  }

  fun refreshRoundSyncSummary() {
    val summary = RoundSyncBackupSettings.summary(AppDependencies.application)
    internalSettingsState.update { it.copy(roundSyncSummary = summary) }
  }

  fun onBackupStarted() {
    LocalExportProgress.setEncryptedProgress(LocalBackupCreationProgress(exporting = LocalBackupCreationProgress.Exporting(phase = LocalBackupCreationProgress.ExportPhase.NONE)))
  }

  fun turnOffAndDelete(context: Context) {
    internalSettingsState.update { it.copy(isDeleting = true, deleteCompleted = 0, deleteTotal = 0) }

    viewModelScope.launch {
      withContext(Dispatchers.IO) {
        SignalStore.backup.newLocalBackupsEnabled = false
        SignalStore.backup.resetNewLocalBackupsStatus()
        val path = SignalStore.backup.newLocalBackupsDirectory
        SignalStore.backup.newLocalBackupsDirectory = null
        cancelOnDeviceBackups()
        BackupUtil.deleteUnifiedBackups(context, path) { completed, total ->
          internalSettingsState.update { it.copy(deleteCompleted = completed, deleteTotal = total) }
        }
      }

      internalSettingsState.update { it.copy(isDeleting = false, deleteCompleted = 0, deleteTotal = 0) }
    }
  }

  override fun updateBackupKeySaveState(newState: BackupKeySaveState?) {
    internalBackupState.update { it.copy(keySaveState = newState) }
  }

  suspend fun handleUpgrade(context: Context) {
    if (SignalStore.settings.isBackupEnabled) {
      withContext(Dispatchers.IO) {
        cancelOnDeviceBackups()
        AppDependencies.jobManager.flush()

        SignalStore.backup.newLocalBackupsDirectory = SignalStore.settings.signalBackupDirectory?.toString()

        SignalStore.backup.v1BackupPassphrase = null
        SignalStore.settings.isBackupEnabled = false
        BackupUtil.deleteAllBackups()
      }
    }

    SignalStore.backup.resetNewLocalBackupsStatus()
    SignalStore.backup.newLocalBackupsEnabled = true
    LocalBackupJob.enqueueArchive(false)
  }
}

enum class BackupFolderChangeResult { CHANGED, UNCHANGED, FAILED }

private fun getDisplayName(context: Context, directoryUri: String?): String? {
  if (directoryUri == null) {
    return null
  }
  return StorageUtil.getDisplayPath(context, Uri.parse(directoryUri))
}

private fun calculateLastBackupTimeString(context: Context, lastBackupTimestamp: Long): String {
  return if (lastBackupTimestamp > 0) {
    val relativeTime = DateUtils.getDatelessRelativeTimeSpanFormattedDate(
      context,
      Locale.getDefault(),
      lastBackupTimestamp
    )

    if (relativeTime.isRelative) {
      relativeTime.value
    } else {
      val day = DateUtils.getDayPrecisionTimeString(context, Locale.getDefault(), lastBackupTimestamp)
      val time = relativeTime.value

      context.getString(R.string.RemoteBackupsSettingsFragment__s_at_s, day, time)
    }
  } else {
    context.getString(R.string.RemoteBackupsSettingsFragment__never)
  }
}

private fun cancelOnDeviceBackups() {
  AppDependencies.jobManager.cancelInQueue(LocalBackupJob.QUEUE, LocalBackupJob.KEY, LocalBackupJobApi29.KEY, LocalArchiveJob.KEY)
}
