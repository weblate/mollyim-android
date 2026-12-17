/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.v2.ui.subscription

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import org.signal.core.ui.compose.EventDrivenViewModel
import org.signal.core.util.logging.Log
import org.signal.passwordmanager.CredentialManagerError
import org.signal.passwordmanager.CredentialManagerResult
import org.signal.signallogin.viewdetails.SignalLoginViewDetailsScreen
import org.signal.signallogin.viewdetails.SignalLoginViewDetailsScreenEvents
import org.signal.signallogin.viewdetails.SignalLoginViewDetailsState
import org.thoughtcrime.securesms.components.settings.app.account.signallogin.SignalLoginViewDetailsAction
import org.thoughtcrime.securesms.components.settings.app.account.signallogin.SignalLoginViewDetailsRepository

/**
 * Backs [SignalLoginViewDetailsScreen] within the backup setup flow, where the credentials are only ever shown and
 * saved. Resets belong to account settings.
 */
class MessageBackupsSignalLoginDetailsViewModel(
  repository: SignalLoginViewDetailsRepository = SignalLoginViewDetailsRepository(),
  isPasswordManagerAvailable: Boolean = true,
  isGooglePasswordManagerDefault: Boolean = false
) : EventDrivenViewModel<SignalLoginViewDetailsScreenEvents>(TAG, shouldLogEvents = true) {

  companion object {
    private val TAG = Log.tag(MessageBackupsSignalLoginDetailsViewModel::class)
  }

  private val _state = MutableStateFlow(
    SignalLoginViewDetailsState(
      accountKey = repository.getAci()?.toString()?.uppercase().orEmpty(),
      recoveryKey = repository.getAccountEntropyPool()?.displayValue.orEmpty(),
      isPasswordManagerAvailable = isPasswordManagerAvailable,
      isGooglePasswordManagerDefault = isGooglePasswordManagerDefault
    )
  )
  private val _passwordManagerSaveError = MutableStateFlow<CredentialManagerError?>(null)
  private val _actions = Channel<SignalLoginViewDetailsAction>(Channel.BUFFERED)
  private var didRetryPasswordManagerSave = false

  val state: StateFlow<SignalLoginViewDetailsState> = _state.asStateFlow()
  val passwordManagerSaveError: StateFlow<CredentialManagerError?> = _passwordManagerSaveError.asStateFlow()
  val actions: Flow<SignalLoginViewDetailsAction> = _actions.receiveAsFlow()

  override suspend fun processEvent(event: SignalLoginViewDetailsScreenEvents) {
    when (event) {
      SignalLoginViewDetailsScreenEvents.BackClicked -> {
        _actions.send(SignalLoginViewDetailsAction.NavigateBack)
      }
      SignalLoginViewDetailsScreenEvents.SaveToPasswordManagerClicked -> {
        if (_state.value.isPasswordManagerAvailable) {
          _state.update { it.copy(showSaveToPasswordManagerConfirmation = true) }
        } else {
          _actions.send(SignalLoginViewDetailsAction.ShowNoPasswordManagerAvailable)
        }
      }
      SignalLoginViewDetailsScreenEvents.SaveToPasswordManagerConfirmed -> {
        didRetryPasswordManagerSave = false
        _state.update { it.copy(showSaveToPasswordManagerConfirmation = false) }
        _actions.send(SignalLoginViewDetailsAction.LaunchSaveToPasswordManager)
      }
      SignalLoginViewDetailsScreenEvents.SaveToPasswordManagerConfirmationDismissed -> {
        _state.update { it.copy(showSaveToPasswordManagerConfirmation = false) }
      }
      SignalLoginViewDetailsScreenEvents.SaveAsPdfClicked -> {
        _state.update { it.copy(doNotShareWarningAction = SignalLoginViewDetailsState.DoNotShareWarningAction.SAVE_AS_PDF) }
      }
      SignalLoginViewDetailsScreenEvents.ResetRecoveryKeyClicked -> {
        Log.w(TAG, "Recovery key resets aren't offered during backup setup.")
      }
      SignalLoginViewDetailsScreenEvents.CopyAccountIdClicked -> {
        _state.update { it.copy(doNotShareWarningAction = SignalLoginViewDetailsState.DoNotShareWarningAction.COPY_ACCOUNT_ID) }
      }
      SignalLoginViewDetailsScreenEvents.CopyRecoveryKeyClicked -> {
        _state.update { it.copy(doNotShareWarningAction = SignalLoginViewDetailsState.DoNotShareWarningAction.COPY_RECOVERY_KEY) }
      }
      SignalLoginViewDetailsScreenEvents.DoNotShareWarningGotItClicked -> {
        val state = _state.value
        _state.update { it.copy(doNotShareWarningAction = null) }
        when (state.doNotShareWarningAction) {
          SignalLoginViewDetailsState.DoNotShareWarningAction.COPY_ACCOUNT_ID -> {
            _actions.send(SignalLoginViewDetailsAction.CopyTextToClipboard(state.accountKey))
          }
          SignalLoginViewDetailsState.DoNotShareWarningAction.COPY_RECOVERY_KEY -> {
            _actions.send(SignalLoginViewDetailsAction.CopyTextToClipboard(state.recoveryKey))
          }
          SignalLoginViewDetailsState.DoNotShareWarningAction.SAVE_AS_PDF -> {
            _actions.send(SignalLoginViewDetailsAction.LaunchSaveAsPdf)
          }
          null -> {
            Log.w(TAG, "Do-not-share warning acknowledged with nothing waiting behind it. Ignoring.")
          }
        }
      }
      SignalLoginViewDetailsScreenEvents.DoNotShareWarningLearnMoreClicked -> {
        _state.update { it.copy(doNotShareWarningAction = null) }
        _actions.send(SignalLoginViewDetailsAction.OpenDoNotShareLearnMoreArticle)
      }
      SignalLoginViewDetailsScreenEvents.DoNotShareWarningDismissed -> {
        _state.update { it.copy(doNotShareWarningAction = null) }
      }
    }
  }

  fun onSaveToPasswordManagerCompleted(result: CredentialManagerResult) {
    when (result) {
      is CredentialManagerResult.Success -> {
        didRetryPasswordManagerSave = false
        Log.d(TAG, "Successfully saved login credentials to password manager.")
      }
      is CredentialManagerResult.UserCanceled -> {
        didRetryPasswordManagerSave = false
        Log.d(TAG, "User canceled saving login credentials to password manager.")
      }
      is CredentialManagerResult.Interrupted -> {
        if (didRetryPasswordManagerSave) {
          didRetryPasswordManagerSave = false
          Log.w(TAG, "Interrupted again while saving login credentials to password manager.", result.exception)
          _actions.trySend(SignalLoginViewDetailsAction.ShowPasswordManagerSaveFailed)
        } else {
          didRetryPasswordManagerSave = true
          Log.i(TAG, "Retrying password manager save after interruption.", result.exception)
          _actions.trySend(SignalLoginViewDetailsAction.LaunchSaveToPasswordManager)
        }
      }
      is CredentialManagerError.MissingCredentialManager -> {
        didRetryPasswordManagerSave = false
        Log.w(TAG, "No password manager configured for saving login credentials.", result.exception)
        _passwordManagerSaveError.value = result
      }
      is CredentialManagerError.SavePromptDisabled -> {
        didRetryPasswordManagerSave = false
        Log.w(TAG, "Password manager save prompt disabled for login credentials.", result.exception)
        _passwordManagerSaveError.value = result
      }
      is CredentialManagerError.Unexpected -> {
        didRetryPasswordManagerSave = false
        Log.w(TAG, "Unexpected error saving login credentials to password manager.", result.exception)
        _actions.trySend(SignalLoginViewDetailsAction.ShowPasswordManagerSaveFailed)
      }
    }
  }

  fun onSaveToPasswordManagerErrorDismissed() {
    _passwordManagerSaveError.value = null
  }
}
