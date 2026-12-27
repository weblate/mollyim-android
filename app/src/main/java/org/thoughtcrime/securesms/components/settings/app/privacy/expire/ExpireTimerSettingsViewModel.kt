/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.privacy.expire

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.signal.appsettings.expiretimer.ExpireTimerSettingsAction
import org.signal.appsettings.expiretimer.ExpireTimerSettingsEvent
import org.signal.appsettings.expiretimer.ExpireTimerSettingsState
import org.signal.appsettings.routes.AppSettingsNavigationEvent
import org.signal.appsettings.routes.navigateBack
import org.signal.core.models.recipients.RecipientId
import org.signal.core.ui.compose.EventDrivenViewModel
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.flags.CollieFlags
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Drives [org.signal.appsettings.expiretimer.ExpireTimerSettingsScreen].
 */
class ExpireTimerSettingsViewModel(
  private val config: Config,
  private val parentEventEmitter: (AppSettingsNavigationEvent) -> Unit
) : EventDrivenViewModel<ExpireTimerSettingsEvent>(TAG) {

  companion object {
    private val TAG = Log.tag(ExpireTimerSettingsViewModel::class)
  }

  private val showLocalTimer = CollieFlags.localDisappearingMessages && config.mode == ExpireTimerSettingsState.Mode.RECIPIENT

  private val _state = MutableStateFlow(
    ExpireTimerSettingsState(
      mode = config.mode,
      initialTimer = if (config.recipientId == null) (config.initialValue ?: ExpireTimerSettingsRepository.getUniversalExpireTimer()).seconds else 0.seconds,
      canEditSharedTimer = !(showLocalTimer && config.recipientId != null),
      showLocalTimerSection = showLocalTimer,
      initialLocalTimer = if (showLocalTimer && config.recipientId != null) {
        ExpireTimerSettingsRepository.getLocalExpiration(config.recipientId).seconds
      } else {
        Duration.ZERO
      }
    )
  )
  private val _actions = Channel<ExpireTimerSettingsAction>(Channel.BUFFERED)

  val state: StateFlow<ExpireTimerSettingsState> = _state.asStateFlow()
  val actions: Flow<ExpireTimerSettingsAction> = _actions.receiveAsFlow()

  init {
    if (config.recipientId != null) {
      ExpireTimerSettingsRepository.observeExpiration(config.recipientId)
        .onEach { seconds -> _state.update { it.copy(initialTimer = seconds.seconds) } }
        .launchIn(viewModelScope)

      if (showLocalTimer) {
        viewModelScope.launch {
          val canEditShared = ExpireTimerSettingsRepository.canEditSharedExpiration(config.recipientId)
          _state.update { it.copy(canEditSharedTimer = canEditShared) }
        }
      }
    }
  }

  override suspend fun processEvent(event: ExpireTimerSettingsEvent) {
    when (event) {
      ExpireTimerSettingsEvent.NavigateBackClicked -> parentEventEmitter.navigateBack()
      is ExpireTimerSettingsEvent.TimerSelected -> {
        if (_state.value.canEditSharedTimer) {
          _state.update { it.copy(selectedTimer = event.timer) }
        }
      }
      ExpireTimerSettingsEvent.CustomTimeClicked -> {
        if (_state.value.canEditSharedTimer) {
          _state.update { it.copy(dialog = ExpireTimerSettingsState.Dialog.CustomTimer) }
        }
      }
      is ExpireTimerSettingsEvent.CustomTimerSelected -> {
        if (_state.value.canEditSharedTimer) {
          _state.update { it.copy(selectedTimer = event.timer, dialog = ExpireTimerSettingsState.Dialog.None) }
        }
      }
      ExpireTimerSettingsEvent.LocalTimeClicked -> {
        if (_state.value.showLocalTimerSection) {
          _state.update { it.copy(dialog = ExpireTimerSettingsState.Dialog.LocalTimer) }
        }
      }
      ExpireTimerSettingsEvent.LocalCustomTimeClicked -> {
        if (_state.value.showLocalTimerSection) {
          _state.update { it.copy(dialog = ExpireTimerSettingsState.Dialog.LocalCustomTimer) }
        }
      }
      is ExpireTimerSettingsEvent.LocalTimerSelected -> {
        if (_state.value.showLocalTimerSection) {
          _state.update { it.copy(selectedLocalTimer = event.timer, dialog = ExpireTimerSettingsState.Dialog.None) }
        }
      }
      ExpireTimerSettingsEvent.DialogDismissed -> _state.update { it.copy(dialog = ExpireTimerSettingsState.Dialog.None) }
      ExpireTimerSettingsEvent.SaveClicked -> save()
      ExpireTimerSettingsEvent.SnackbarDismissed -> _state.update { it.copy(snackbar = ExpireTimerSettingsState.Snackbar.None) }
    }
  }

  private suspend fun save() {
    val state = _state.value
    val timer = state.currentTimer
    val localTimer = state.currentLocalTimer

    if (config.mode == ExpireTimerSettingsState.Mode.GROUP_CREATE) {
      _actions.send(ExpireTimerSettingsAction.ReturnResult(timer))
      return
    }

    val canEditShared = if (state.showLocalTimerSection && config.recipientId != null) {
      ExpireTimerSettingsRepository.canEditSharedExpiration(config.recipientId)
    } else {
      state.canEditSharedTimer
    }
    if (canEditShared != state.canEditSharedTimer) {
      _state.update { it.copy(canEditSharedTimer = canEditShared) }
    }

    val sharedChanged = canEditShared && timer != state.initialTimer
    val localChanged = state.showLocalTimerSection && localTimer != state.initialLocalTimer

    if (!sharedChanged && !localChanged) {
      parentEventEmitter.navigateBack()
      return
    }

    _state.update { it.copy(isSaving = true) }
    val seconds = timer.inWholeSeconds.toInt()
    val localSeconds = localTimer.inWholeSeconds.toInt()

    if (config.recipientId != null) {
      if (localChanged) {
        ExpireTimerSettingsRepository.setLocalExpiration(config.recipientId, localSeconds)
      }
      if (sharedChanged) {
        when (val result = ExpireTimerSettingsRepository.setExpiration(config.recipientId, seconds)) {
          ExpireTimerSettingsRepository.SetExpirationResult.Success -> parentEventEmitter.navigateBack()
          is ExpireTimerSettingsRepository.SetExpirationResult.Failure -> {
            _state.update {
              it.copy(
                isSaving = false,
                initialLocalTimer = if (localChanged) localTimer else it.initialLocalTimer,
                selectedLocalTimer = if (localChanged) null else it.selectedLocalTimer,
                snackbar = ExpireTimerSettingsState.Snackbar.SaveFailed(result.message)
              )
            }
          }
        }
      } else {
        parentEventEmitter.navigateBack()
      }
    } else {
      ExpireTimerSettingsRepository.setUniversalExpireTimer(seconds)
      parentEventEmitter.navigateBack()
    }
  }

  /**
   * What the timer is for: the default for new chats when [recipientId] is null and [forResultMode] is false, one chat
   * when [recipientId] is set, or a group being created when [forResultMode] is true, starting from [initialValue].
   */
  data class Config(
    val recipientId: RecipientId? = null,
    val forResultMode: Boolean = false,
    val initialValue: Int? = null
  ) {
    val mode: ExpireTimerSettingsState.Mode
      get() = when {
        recipientId != null -> ExpireTimerSettingsState.Mode.RECIPIENT
        forResultMode -> ExpireTimerSettingsState.Mode.GROUP_CREATE
        else -> ExpireTimerSettingsState.Mode.UNIVERSAL
      }
  }
}
