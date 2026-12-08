/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.collie

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import org.signal.appsettings.collie.CollieSettingsScreen
import org.signal.appsettings.routes.AppSettingsNavigationEvent
import org.signal.appsettings.routes.AppSettingsRoute
import org.signal.appsettings.routes.navigateTo
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.settings.TextFiltersDialog
import org.thoughtcrime.securesms.components.settings.app.AppSettingsRepository
import org.thoughtcrime.securesms.components.settings.app.labs.LabsSettingsViewModel
import org.thoughtcrime.securesms.conversation.v2.data.ConversationTextFilters
import org.thoughtcrime.securesms.database.CollieDeleteSanitizer
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.pin.RecoveryPinGuard

/** Reuses the existing Labs preferences and toggle handling for Collie's selected features. */
@Composable
fun CollieSettingsEntry(parentEventEmitter: (AppSettingsNavigationEvent) -> Unit) {
  val viewModel: LabsSettingsViewModel = viewModel { LabsSettingsViewModel(parentEventEmitter) }
  val state by viewModel.state.collectAsStateWithLifecycle()
  val context = LocalContext.current
  var swipeToReplyTowardStart by remember { mutableStateOf(SignalStore.settings.swipeToReplyTowardStart) }
  var swipeToArchive by remember { mutableStateOf(SignalStore.settings.swipeToArchive) }
  var recoveryPinGuardEnabled by remember { mutableStateOf(SignalStore.pin.recoveryPinGuardEnabled) }
  var deletedMessageCleanupEnabled by remember { mutableStateOf(CollieFlags.deletedMessageCleanup && SignalStore.settings.deletedMessageCleanupEnabled) }
  var protectBackupKey by remember { mutableStateOf(BackupKeyAuthentication.isEnabled(context)) }
  var keepMusicPlayingWhileRecording by remember { mutableStateOf(SignalStore.voiceNoteRecording.keepMusicPlayingWhileRecording) }
  val authenticate = rememberBackupKeyPhoneAuthentication(stringResource(R.string.RemoteBackupsSettingsFragment__unlock_to_view_backup_key))

  var globalTextFilters by remember { mutableStateOf(SignalStore.settings.globalTextFilters) }
  var editingTextFilters by rememberSaveable { mutableStateOf(false) }
  if (CollieFlags.textFilters && editingTextFilters) {
    TextFiltersDialog(
      initialRules = globalTextFilters,
      onSave = {
        SignalStore.settings.globalTextFilters = it
        globalTextFilters = it
        editingTextFilters = false
      },
      onDismiss = { editingTextFilters = false }
    )
  }

  CollieSettingsScreen(
    state = state,
    onEvent = viewModel::onEvent,
    showSwipeToReplyDirection = CollieFlags.configurableReplySwipe,
    swipeToReplyTowardStart = swipeToReplyTowardStart,
    onSwipeToReplyDirectionChanged = { towardStart ->
      SignalStore.settings.swipeToReplyTowardStart = towardStart
      swipeToReplyTowardStart = towardStart
    },
    showAppUpdates = CollieFlags.appUpdatesInCollieSettings && AppSettingsRepository.showAppUpdates(),
    showGroupPrivacy = CollieFlags.groupAdmission,
    showCalls = CollieFlags.callSafety,
    showHardening = CollieFlags.hardeningSettings,
    showUsbLock = CollieFlags.usbLock,
    showDeletedMessageCleanup = CollieFlags.deletedMessageCleanup,
    deletedMessageCleanupEnabled = deletedMessageCleanupEnabled,
    onDeletedMessageCleanupChanged = { enabled ->
      if (CollieFlags.deletedMessageCleanup) {
        SignalStore.settings.deletedMessageCleanupEnabled = enabled
        deletedMessageCleanupEnabled = enabled
        CollieDeleteSanitizer.onPreferenceChanged(enabled)
      }
    },
    onTextFiltersClick = if (CollieFlags.textFilters) ({ editingTextFilters = true }) else null,
    textFiltersActiveCount = if (CollieFlags.textFilters) ConversationTextFilters.ruleCount(globalTextFilters) else 0,
    onAppUpdatesClick = { parentEventEmitter.navigateTo(AppSettingsRoute.AppUpdates) },
    showSwipeToArchive = CollieFlags.disableSwipeToArchive,
    swipeToArchive = swipeToArchive,
    onSwipeToArchiveChanged = { desired ->
      SignalStore.settings.swipeToArchive = desired
      swipeToArchive = desired
    },
    onGroupPrivacyClicked = { parentEventEmitter.navigateTo(AppSettingsRoute.CollieRoute.GroupPrivacy) },
    onCallsClicked = { parentEventEmitter.navigateTo(AppSettingsRoute.CollieCalls) },
    recoveryPinGuardEnabled = recoveryPinGuardEnabled,
    onRecoveryPinGuardChanged = { desired ->
      RecoveryPinGuard.verify(context) {
        SignalStore.pin.recoveryPinGuardEnabled = desired
        recoveryPinGuardEnabled = desired
      }
    },
    onUsbLockClicked = { parentEventEmitter.navigateTo(AppSettingsRoute.CollieRoute.UsbLock) },
    protectBackupKey = protectBackupKey,
    onProtectBackupKeyChanged = { desired ->
      authenticate {
        BackupKeyAuthentication.setEnabled(context, desired)
        protectBackupKey = desired
      }
    },
    showVoiceNoteAudioFocus = CollieFlags.voiceNoteAudioFocus,
    keepMusicPlayingWhileRecording = keepMusicPlayingWhileRecording,
    onKeepMusicPlayingWhileRecordingChanged = { enabled ->
      SignalStore.voiceNoteRecording.keepMusicPlayingWhileRecording = enabled
      keepMusicPlayingWhileRecording = enabled
    },
    showBluetoothVoiceNoteInput = CollieFlags.bluetoothVoiceNoteInput
  )
}
