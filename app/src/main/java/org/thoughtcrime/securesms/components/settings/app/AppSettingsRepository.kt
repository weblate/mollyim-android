/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.rx3.asFlow
import kotlinx.coroutines.withContext
import org.signal.appsettings.home.AppSettingsState
import org.signal.appsettings.home.BackupFailureState
import org.signal.core.util.Util
import org.signal.core.util.concurrent.SignalDispatchers
import org.signal.remoteconfig.RemoteConfig
import org.thoughtcrime.securesms.backup.v2.BackupRepository
import org.thoughtcrime.securesms.components.settings.app.subscription.InAppPaymentsRepository
import org.thoughtcrime.securesms.database.model.InAppPaymentSubscriberRecord
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob
import org.thoughtcrime.securesms.keyvalue.CollieBarkupValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.apkupdate.CollieUpdateProfile
import org.thoughtcrime.securesms.util.SignalE164Util

/**
 * All of the storage, network and platform access behind [AppSettingsViewModel].
 */
object AppSettingsRepository {

  fun observeSelf(): Flow<Recipient> {
    return Recipient.self().live().observable().asFlow()
  }

  fun observeProfile(): Flow<AppSettingsState.Profile> {
    return observeSelf().map { self ->
      AppSettingsState.Profile(
        name = self.profileName.toString(),
        formattedPhoneNumber = self.e164.map { SignalE164Util.prettyPrint(it) }.orElse(""),
        username = self.username.orElse(""),
        about = self.combinedAboutAndEmoji
      )
    }
  }

  fun observeUnreadPaymentsCount(): Flow<Int> = kotlinx.coroutines.flow.flowOf(0)

  fun isPrimaryDevice(): Boolean = SignalStore.account.isPrimaryDevice

  fun isUserUnregistered(): Boolean = SignalStore.account.isUnauthorizedReceived || !SignalStore.account.isRegistered

  fun isClientDeprecated(): Boolean = SignalStore.misc.isClientDeprecated

  fun isOnDeviceBackupsEnabled(): Boolean = SignalStore.backup.newLocalBackupsEnabled

  fun hasExpiredGiftBadge(): Boolean = false

  fun showInternalPreferences(): Boolean = RemoteConfig.internalUser

  fun showPayments(): Boolean = false

  fun showAppUpdates(): Boolean = BuildConfig.MANAGE_COLLIE_UPDATES && CollieUpdateProfile.forApplicationId(BuildConfig.APPLICATION_ID) != null

  fun getBackupFailureState(): BackupFailureState {
    return when {
      !SignalStore.account.isRegistered || !SignalStore.backup.areBackupsEnabled -> BackupFailureState.NONE
      SignalStore.backup.isNotEnoughRemoteStorageSpace -> BackupFailureState.OUT_OF_STORAGE_SPACE
      SignalStore.backup.hasBackupCreationError -> BackupFailureState.COULD_NOT_COMPLETE_BACKUP
      SignalStore.backup.subscriptionStateMismatchDetected -> BackupFailureState.SUBSCRIPTION_STATE_MISMATCH
      SignalStore.backup.hasBackupAlreadyRedeemedError -> BackupFailureState.ALREADY_REDEEMED
      else -> BackupFailureState.NONE
    }
  }

  /**
   * True when at least one backup method is enabled, its last completed backup succeeded,
   * and no enabled backup method is currently reporting a failure.
   */
  fun isLastBackupSuccessful(): Boolean {
    val remoteEnabled = SignalStore.account.isRegistered && SignalStore.backup.areBackupsEnabled
    val localV2Enabled = SignalStore.backup.newLocalBackupsEnabled
    val barkupSummary = if (CollieFlags.barkupRemoteBackup) {
      CollieRemoteArchiveJob.account()?.let { SignalStore.collieBarkup.summary(it) }
    } else {
      null
    }

    return evaluateLastBackupSuccessful(
      backupFailureState = getBackupFailureState(),
      remoteEnabled = remoteEnabled,
      remoteInvalidVersion = SignalStore.backup.hasInvalidBackupVersion,
      remoteLastBackupTime = SignalStore.backup.lastBackupTime,
      localV2Enabled = localV2Enabled,
      localV2LastBackupFailed = SignalStore.backup.newLocalBackupsLastBackupFailed,
      localV2LastBackupTime = SignalStore.backup.newLocalBackupsLastBackupTime,
      barkupStatus = barkupSummary?.status,
      barkupLastSuccess = barkupSummary?.lastSuccess ?: 0L
    )
  }

  internal fun evaluateLastBackupSuccessful(
    backupFailureState: BackupFailureState,
    remoteEnabled: Boolean,
    remoteInvalidVersion: Boolean,
    remoteLastBackupTime: Long,
    localV2Enabled: Boolean,
    localV2LastBackupFailed: Boolean,
    localV2LastBackupTime: Long,
    barkupStatus: CollieBarkupValues.Status?,
    barkupLastSuccess: Long
  ): Boolean {
    if (backupFailureState != BackupFailureState.NONE) {
      return false
    }
    if (remoteEnabled && remoteInvalidVersion) {
      return false
    }
    if (localV2Enabled && localV2LastBackupFailed) {
      return false
    }
    if (barkupStatus == CollieBarkupValues.Status.FAILED || barkupStatus == CollieBarkupValues.Status.MISSING_MEDIA) {
      return false
    }

    val remoteGood = remoteEnabled && remoteLastBackupTime > 0L
    val localV2Good = localV2Enabled && localV2LastBackupTime > 0L
    val barkupGood = barkupStatus != null && barkupLastSuccess > 0L

    return remoteGood || localV2Good || barkupGood
  }

  fun markBackupFailedIndicatorClicked() {
    BackupRepository.markBackupFailedIndicatorClicked()
  }

  fun markBackupAlreadyRedeemedIndicatorClicked() {
    BackupRepository.markBackupAlreadyRedeemedIndicatorClicked()
  }

  /** Copies the subscriber id for [type] to the clipboard. Returns false if the user has no such subscriber. */
  suspend fun copySubscriberIdToClipboard(type: InAppPaymentSubscriberRecord.Type): Boolean {
    val subscriber = withContext(SignalDispatchers.Default) {
      InAppPaymentsRepository.getSubscriber(type)
    } ?: return false

    Util.copyToClipboard(AppDependencies.application, subscriber.subscriberId.serialize())
    return true
  }
}
