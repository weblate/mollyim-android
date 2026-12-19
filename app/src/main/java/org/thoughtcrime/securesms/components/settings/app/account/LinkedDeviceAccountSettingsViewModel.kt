/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.account

import androidx.annotation.VisibleForTesting
import im.molly.unifiedpush.lifecycle.UnifiedPushAccountTransition
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.signal.core.ui.compose.EventDrivenViewModel
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.components.settings.app.account.LinkedDeviceAccountSettingsState.OneTimeEvent
import org.thoughtcrime.securesms.linkdevice.LinkDeviceRepository
import org.whispersystems.signalservice.api.push.SignalServiceAddress

/**
 * Drives the account settings screen shown on a linked (non-primary) device. Owns the screen state
 * and, on delete, makes a best-effort attempt to unlink this device from the server before the
 * fragment wipes local data.
 */
class LinkedDeviceAccountSettingsViewModel(
  private val currentTarget: () -> LinkedDeviceDeletionTarget? = ::readDeletionTarget,
  private val removeDevice: suspend (LinkedDeviceDeletionTarget) -> Unit = ::unlinkDeletionTarget,
  private val wipeIfCurrent: (LinkedDeviceDeletionTarget, () -> Boolean) -> Boolean = ::wipeDeletionTarget
) : EventDrivenViewModel<LinkedDeviceAccountSettingsEvent>(TAG, shouldLogEvents = true) {

  companion object {
    private val TAG = Log.tag(LinkedDeviceAccountSettingsViewModel::class)
  }

  private val _state = MutableStateFlow(LinkedDeviceAccountSettingsState())
  val state: StateFlow<LinkedDeviceAccountSettingsState> = _state.asStateFlow()

  override suspend fun processEvent(event: LinkedDeviceAccountSettingsEvent) {
    applyEvent(_state.value, event) { _state.value = it }
  }

  fun wipeData(target: LinkedDeviceDeletionTarget, wipe: () -> Boolean): Boolean = wipeIfCurrent(target, wipe)

  @VisibleForTesting
  suspend fun applyEvent(state: LinkedDeviceAccountSettingsState, event: LinkedDeviceAccountSettingsEvent, stateEmitter: (LinkedDeviceAccountSettingsState) -> Unit) {
    when (event) {
      LinkedDeviceAccountSettingsEvent.LearnMoreClicked -> stateEmitter(state.copy(oneTimeEvent = OneTimeEvent.OpenLearnMore))
      LinkedDeviceAccountSettingsEvent.NavigateBackClicked -> stateEmitter(state.copy(oneTimeEvent = OneTimeEvent.NavigateBack))
      LinkedDeviceAccountSettingsEvent.DeleteAppDataClicked -> {
        val target = currentTarget()
        stateEmitter(state.copy(showDeleteConfirmationDialog = target != null, deletionTarget = target, oneTimeEvent = if (target == null) OneTimeEvent.DeleteFailed else null))
      }
      LinkedDeviceAccountSettingsEvent.DeleteDismissed -> stateEmitter(state.copy(showDeleteConfirmationDialog = false, deletionTarget = null))
      LinkedDeviceAccountSettingsEvent.DeleteConfirmed -> {
        if (!state.showDeleteConfirmationDialog) return
        val target = state.deletionTarget
        val dismissed = state.copy(showDeleteConfirmationDialog = false, deletionTarget = null)
        if (target == null || target != currentTarget()) {
          stateEmitter(dismissed.copy(oneTimeEvent = OneTimeEvent.DeleteFailed))
          return
        }

        val deletingState = dismissed.copy(deleting = true, oneTimeEvent = null)
        stateEmitter(deletingState)
        try {
          withContext(Dispatchers.IO) { removeDevice(target) }
        } catch (_: StaleDeletionTarget) {
          stateEmitter(dismissed.copy(oneTimeEvent = OneTimeEvent.DeleteFailed))
          return
        }
        stateEmitter(
          if (wipeIfCurrent(target) { true }) deletingState.copy(oneTimeEvent = OneTimeEvent.WipeData(target))
          else dismissed.copy(oneTimeEvent = OneTimeEvent.DeleteFailed)
        )
      }
      LinkedDeviceAccountSettingsEvent.DataWipeFailed -> stateEmitter(state.copy(deleting = false, oneTimeEvent = OneTimeEvent.DeleteFailed))
      LinkedDeviceAccountSettingsEvent.ConsumeOneTimeEvent -> stateEmitter(state.copy(oneTimeEvent = null))
    }
  }
}

private class StaleDeletionTarget : IllegalStateException()

private fun readDeletionTarget(): LinkedDeviceDeletionTarget? = synchronized(UnifiedPushLifecycle.monitor) {
  if (!UnifiedPushLifecycle.isReadyLocked()) return@synchronized null
  val account = UnifiedPushAccountTransition.captureContextLocked() ?: return@synchronized null
  if (account.localDeviceId <= SignalServiceAddress.DEFAULT_DEVICE_ID) return@synchronized null
  LinkedDeviceDeletionTarget(account.accountId, account.localDeviceId, UnifiedPushLifecycle.currentGeneration(), UnifiedPushLifecycle.currentAccountGeneration())
}

private suspend fun unlinkDeletionTarget(target: LinkedDeviceDeletionTarget) {
  val lease = UnifiedPushLifecycle.acquireLease(target.generation) { readDeletionTarget()?.takeIf { it == target } }
    ?: throw StaleDeletionTarget()
  lease.use {
    LinkDeviceRepository.removeSelfDevice(target.deviceId, beforeSend = {
      if (readDeletionTarget() != target) throw StaleDeletionTarget()
    })
  }
}

private fun wipeDeletionTarget(target: LinkedDeviceDeletionTarget, wipe: () -> Boolean): Boolean {
  return synchronized(UnifiedPushLifecycle.monitor) {
    if (UnifiedPushLifecycle.currentAccountGeneration() != target.accountGeneration) return@synchronized false
    val current = UnifiedPushAccountTransition.captureContextLocked() ?: return@synchronized false
    current.accountId == target.accountId && current.localDeviceId == target.deviceId && wipe()
  }
}
