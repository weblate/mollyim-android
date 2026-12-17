/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.account.signallogin

import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import org.signal.appsettings.routes.AppSettingsNavigationEvent
import org.signal.core.ui.compose.CollectActions
import org.signal.core.ui.compose.Snackbars
import org.signal.core.ui.navigation.ResultEffect
import org.signal.core.util.Result
import org.signal.core.util.Util
import org.signal.passwordmanager.SignalCredentialManager
import org.signal.signallogin.pdf.SignalLoginPdfRenderer
import org.signal.signallogin.viewdetails.SignalLoginViewDetailsScreen
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.ui.subscription.BackupKeySaveErrorDialog
import org.thoughtcrime.securesms.backup.v2.ui.subscription.DownloadMediaDialog
import org.thoughtcrime.securesms.backup.v2.ui.subscription.KeyLimitExceededDialog
import org.thoughtcrime.securesms.components.TemporaryScreenshotSecurity
import org.thoughtcrime.securesms.components.settings.app.backups.remote.BackupKeyRotated
import org.thoughtcrime.securesms.components.settings.app.backups.remote.BackupKeySaveState
import org.thoughtcrime.securesms.components.settings.app.collie.BackupKeyAuthenticationGate
import org.thoughtcrime.securesms.util.CommunicationActions
import org.signal.signallogin.R as SignalLoginR

/**
 * The account and recovery keys that make up the user's Signal Login, as reached from account settings, wired to the
 * password manager, PDF export and recovery key reset. A finished reset comes back as a [BackupKeyRotated] result.
 */
@Composable
fun SettingsSignalLoginDetailsEntry(parentEventEmitter: (AppSettingsNavigationEvent) -> Unit) {
  val context = LocalContext.current
  val viewModel: SettingsSignalLoginDetailsViewModel = viewModel {
    SettingsSignalLoginDetailsViewModel(
      parentEventEmitter = parentEventEmitter,
      showResetRecoveryKeyButton = true,
      isPasswordManagerAvailable = SignalCredentialManager.isSupported(context),
      isGooglePasswordManagerDefault = SignalCredentialManager.isGooglePasswordManagerDefault(context)
    )
  }

  TemporaryScreenshotSecurity.bind()

  // A rotation finishes on the backup key screen, which has its own gate, so its result must not wait for this one.
  ResultEffect<BackupKeyRotated> {
    viewModel.onEvent(SettingsSignalLoginDetailsEvent.RecoveryKeyRotated)
  }

  // The PDF launcher lives inside the gate, so an export result is only delivered to an authorized composition.
  BackupKeyAuthenticationGate { SettingsSignalLoginDetailsContent(viewModel) }
}

@Composable
private fun SettingsSignalLoginDetailsContent(viewModel: SettingsSignalLoginDetailsViewModel) {
  val context = LocalContext.current
  val activity = requireNotNull(LocalActivity.current)
  val scope = rememberCoroutineScope()
  val supportUrl = stringResource(R.string.recovery_key_phishing_support_url)
  val state by viewModel.state.collectAsStateWithLifecycle()
  val resetRecoveryKeyState by viewModel.resetRecoveryKeyState.collectAsStateWithLifecycle()
  val snackbar by viewModel.snackbar.collectAsStateWithLifecycle()
  val passwordManagerSaveError by viewModel.passwordManagerSaveError.collectAsStateWithLifecycle()

  val savePdfLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
    if (uri != null) {
      val appContext = context.applicationContext
      scope.launch {
        val result = SignalLoginPdfRenderer.renderTo(appContext, uri, viewModel.state.value.accountKey, viewModel.state.value.recoveryKeyGroups)
        if (result is Result.Failure) {
          viewModel.onEvent(SettingsSignalLoginDetailsEvent.SaveAsPdfFailed(result.failure.userMessageRes))
        }
      }
    }
  }

  CollectActions(viewModel.actions) { action ->
    when (action) {
      SignalLoginViewDetailsAction.LaunchSaveToPasswordManager -> scope.launch {
        val result = SignalCredentialManager.saveCredential(
          activityContext = activity,
          username = viewModel.state.value.accountKey,
          password = viewModel.state.value.recoveryKey
        )
        viewModel.onEvent(SettingsSignalLoginDetailsEvent.SaveToPasswordManagerCompleted(result))
      }
      SignalLoginViewDetailsAction.LaunchSaveAsPdf -> savePdfLauncher.launch(SignalLoginPdfRenderer.suggestedFileName(context))
      SignalLoginViewDetailsAction.OpenDoNotShareLearnMoreArticle -> CommunicationActions.openBrowserLink(context, supportUrl)
      is SignalLoginViewDetailsAction.CopyTextToClipboard -> Util.copyToClipboardSensitive(context, action.text)
      SignalLoginViewDetailsAction.NavigateBack,
      SignalLoginViewDetailsAction.ShowNoPasswordManagerAvailable,
      SignalLoginViewDetailsAction.ShowPasswordManagerSaveFailed -> error("Handled by the view model, never sent as an action: $action")
    }
  }

  SignalLoginViewDetailsScreen(
    state = state,
    onEvent = { viewModel.onEvent(SettingsSignalLoginDetailsEvent.Screen(it)) },
    snackbarHost = {
      Snackbars.Host(
        message = snackbar.message(),
        onDismissed = { viewModel.onEvent(SettingsSignalLoginDetailsEvent.SnackbarDismissed) },
        duration = Snackbars.Duration.LONG
      )
    }
  )

  when (resetRecoveryKeyState.dialog) {
    ResetRecoveryKeyState.Dialog.NONE -> Unit

    ResetRecoveryKeyState.Dialog.CONFIRMATION -> {
      ResetRecoveryKeyBottomSheet(
        onContinueClick = { viewModel.onEvent(SettingsSignalLoginDetailsEvent.ResetRecoveryKeyConfirmed) },
        onDismissRequest = { viewModel.onEvent(SettingsSignalLoginDetailsEvent.ResetRecoveryKeyDismissed) }
      )
    }

    ResetRecoveryKeyState.Dialog.DOWNLOAD_MEDIA -> {
      DownloadMediaDialog(
        onTurnOffAndDownloadClick = { viewModel.onEvent(SettingsSignalLoginDetailsEvent.TurnOffOptimizedStorageClicked) },
        onCancelClick = { viewModel.onEvent(SettingsSignalLoginDetailsEvent.ResetRecoveryKeyDismissed) }
      )
    }

    ResetRecoveryKeyState.Dialog.KEY_LIMIT_REACHED -> {
      KeyLimitExceededDialog(
        areBackupsEnabled = resetRecoveryKeyState.areBackupsEnabled,
        onClick = { viewModel.onEvent(SettingsSignalLoginDetailsEvent.ResetRecoveryKeyDismissed) }
      )
    }
  }

  passwordManagerSaveError?.let { error ->
    val passwordManagerSettingsIntent = SignalCredentialManager.getSettingsIntent(context)
    BackupKeySaveErrorDialog(
      error = BackupKeySaveState.Error(error),
      showPasswordManagerSettingsButton = passwordManagerSettingsIntent != null,
      onGoToPasswordManagerSettingsClick = {
        viewModel.onEvent(SettingsSignalLoginDetailsEvent.PasswordManagerSaveErrorDismissed)
        passwordManagerSettingsIntent?.let { context.startActivity(it) }
      },
      onDismiss = { viewModel.onEvent(SettingsSignalLoginDetailsEvent.PasswordManagerSaveErrorDismissed) }
    )
  }
}

@Composable
private fun SettingsSignalLoginDetailsSnackbar.message(): String? {
  return when (this) {
    SettingsSignalLoginDetailsSnackbar.None -> null
    SettingsSignalLoginDetailsSnackbar.NoPasswordManagerAvailable -> stringResource(SignalLoginR.string.SignalLoginViewDetailsScreen__no_password_manager_available)
    is SettingsSignalLoginDetailsSnackbar.SaveAsPdfFailed -> stringResource(messageRes)
    SettingsSignalLoginDetailsSnackbar.PasswordManagerSaveFailed -> stringResource(R.string.MessageBackupsKeyRecordScreen__cant_save_to_password_manager_title)
  }
}
