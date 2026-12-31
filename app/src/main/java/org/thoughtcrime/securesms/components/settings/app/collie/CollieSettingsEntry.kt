/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.collie

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.signal.appsettings.collie.CollieSettingsScreen
import org.signal.appsettings.routes.AppSettingsNavigationEvent
import org.signal.appsettings.routes.AppSettingsRoute
import org.signal.appsettings.routes.navigateTo
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.settings.TextFiltersDialog
import org.thoughtcrime.securesms.components.settings.app.AppSettingsRepository
import org.thoughtcrime.securesms.components.settings.app.labs.LabsSettingsViewModel
import org.thoughtcrime.securesms.conversation.transcription.SPEECHDOG_RELEASES_URL
import org.thoughtcrime.securesms.conversation.transcription.SpeechDogIdentity
import org.thoughtcrime.securesms.conversation.transcription.SpeechDogPolicy
import org.thoughtcrime.securesms.conversation.transcription.SpeechDogSetupDialog
import org.thoughtcrime.securesms.conversation.transcription.openSpeechDogIntent
import org.thoughtcrime.securesms.conversation.transcription.rememberSpeechDogStatus
import org.thoughtcrime.securesms.conversation.transcription.speechDogStatusLabel
import org.thoughtcrime.securesms.conversation.translation.CollieglotIdentity
import org.thoughtcrime.securesms.conversation.translation.CollieglotSetupDialog
import org.thoughtcrime.securesms.conversation.translation.binderCall
import org.thoughtcrime.securesms.conversation.translation.collieglotStatusLabel
import org.thoughtcrime.securesms.conversation.translation.rememberCollieglotChoices
import org.thoughtcrime.securesms.conversation.v2.data.ConversationTextFilters
import org.thoughtcrime.securesms.database.CollieDeleteSanitizer
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.glide.isolated.IsolatedThumbnailDecoder
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.pin.RecoveryPinGuard
import org.thoughtcrime.securesms.util.CommunicationActions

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
  var isolateMediaDecodingEnabled by remember { mutableStateOf(CollieFlags.isolatedImageThumbnails && SignalStore.settings.isolateMediaDecodingEnabled) }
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

  val showOfflineTranslation = CollieFlags.inlineTranslation && CollieglotIdentity.configured
  var showCollieglotDialog by rememberSaveable { mutableStateOf(false) }
  var collieglotRefresh by remember { mutableIntStateOf(0) }
  val collieglotIdentity = remember(context) { CollieglotIdentity(context) }
  val collieglotChoices = if (showOfflineTranslation) rememberCollieglotChoices(collieglotIdentity, collieglotRefresh) else null
  val collieglotStatus = if (showOfflineTranslation) collieglotStatusLabel(collieglotChoices) else null
  val collieglotScope = rememberCoroutineScope()
  val collieglotOnboarding = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { collieglotRefresh++ }
  if (showOfflineTranslation && showCollieglotDialog) {
    CollieglotSetupDialog(
      choices = collieglotChoices,
      onLaunchOnboarding = {
        collieglotScope.launch {
          val intent = withContext(Dispatchers.IO) { collieglotIdentity.onboardingIntent() }
          if (intent != null) {
            binderCall { collieglotOnboarding.launch(intent) }
          } else {
            collieglotRefresh++
          }
        }
      },
      onRetry = { collieglotRefresh++ },
      onDismiss = { showCollieglotDialog = false }
    )
  }

  val speechDogPolicy = remember { SpeechDogPolicy.configured() }
  val showOfflineTranscription = CollieFlags.voiceTranscription && speechDogPolicy.isConfigured()
  var showSpeechDogDialog by rememberSaveable { mutableStateOf(false) }
  var speechDogRefresh by remember { mutableIntStateOf(0) }
  val speechDogIdentity = remember(context, speechDogPolicy) { SpeechDogIdentity(context, speechDogPolicy) }
  val speechDogStatus = if (showOfflineTranscription) rememberSpeechDogStatus(speechDogIdentity, speechDogRefresh) else null
  val speechDogStatusLabel = if (showOfflineTranscription) speechDogStatusLabel(speechDogStatus) else null
  if (showOfflineTranscription && showSpeechDogDialog) {
    SpeechDogSetupDialog(
      status = speechDogStatus,
      expectedSignerSha256 = speechDogPolicy.signer,
      onOpenSpeechDog = {
        collieglotScope.launch {
          val intent = withContext(Dispatchers.IO) { speechDogIdentity.launchIntent() }
          if (!openSpeechDogIntent(context, intent)) {
            speechDogRefresh++
          }
        }
      },
      onOpenReleases = {
        CommunicationActions.openBrowserLink(context, SPEECHDOG_RELEASES_URL)
      },
      onDismiss = { showSpeechDogDialog = false }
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
    showAndroidAuto = CollieFlags.androidAuto,
    showHardening = CollieFlags.hardeningSettings,
    showUsbLock = CollieFlags.usbLock,
    showRemoteRecovery = CollieFlags.remoteRecovery,
    showDeletedMessageCleanup = CollieFlags.deletedMessageCleanup,
    deletedMessageCleanupEnabled = deletedMessageCleanupEnabled,
    onDeletedMessageCleanupChanged = { enabled ->
      if (CollieFlags.deletedMessageCleanup) {
        SignalStore.settings.deletedMessageCleanupEnabled = enabled
        deletedMessageCleanupEnabled = enabled
        CollieDeleteSanitizer.onPreferenceChanged(enabled)
      }
    },
    showIsolateMediaDecoding = CollieFlags.isolatedImageThumbnails,
    isolateMediaDecodingEnabled = isolateMediaDecodingEnabled,
    onIsolateMediaDecodingChanged = { enabled ->
      if (CollieFlags.isolatedImageThumbnails) {
        SignalStore.settings.isolateMediaDecodingEnabled = enabled
        isolateMediaDecodingEnabled = enabled
        IsolatedThumbnailDecoder.onPreferenceChanged(context, enabled)
      }
    },
    onTextFiltersClick = if (CollieFlags.textFilters) ({ editingTextFilters = true }) else null,
    textFiltersActiveCount = if (CollieFlags.textFilters) ConversationTextFilters.ruleCount(globalTextFilters) else 0,
    offlineTranslationStatus = collieglotStatus,
    onOfflineTranslationClick = if (showOfflineTranslation) ({ showCollieglotDialog = true }) else null,
    showOfflineTranscription = showOfflineTranscription,
    offlineTranscriptionStatus = speechDogStatusLabel,
    onOfflineTranscriptionClick = { showSpeechDogDialog = true },
    onAppUpdatesClick = { parentEventEmitter.navigateTo(AppSettingsRoute.AppUpdates) },
    showSwipeToArchive = CollieFlags.disableSwipeToArchive,
    swipeToArchive = swipeToArchive,
    onSwipeToArchiveChanged = { desired ->
      SignalStore.settings.swipeToArchive = desired
      swipeToArchive = desired
    },
    onGroupPrivacyClicked = { parentEventEmitter.navigateTo(AppSettingsRoute.CollieRoute.GroupPrivacy) },
    onCallsClicked = { parentEventEmitter.navigateTo(AppSettingsRoute.CollieCalls) },
    onAndroidAutoClicked = { parentEventEmitter.navigateTo(AppSettingsRoute.CollieRoute.AndroidAuto) },
    recoveryPinGuardEnabled = recoveryPinGuardEnabled,
    onRecoveryPinGuardChanged = { desired ->
      RecoveryPinGuard.verify(context) {
        SignalStore.pin.recoveryPinGuardEnabled = desired
        recoveryPinGuardEnabled = desired
      }
    },
    onUsbLockClicked = { parentEventEmitter.navigateTo(AppSettingsRoute.CollieRoute.UsbLock) },
    onRemoteRecoveryClicked = { parentEventEmitter.navigateTo(AppSettingsRoute.CollieRoute.RemoteRecovery) },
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
