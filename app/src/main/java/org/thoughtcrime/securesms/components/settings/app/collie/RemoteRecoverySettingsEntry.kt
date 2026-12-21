/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.collie

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import im.molly.unifiedpush.recovery.RemoteRecoveryHandler
import im.molly.unifiedpush.recovery.RemoteRecoveryProtocol
import im.molly.unifiedpush.recovery.RemoteRecoveryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.signal.appsettings.collie.RemoteRecoverySettingsEvent
import org.signal.appsettings.collie.RemoteRecoverySettingsScreen
import org.signal.appsettings.collie.RemoteRecoverySettingsState
import org.signal.appsettings.routes.AppSettingsNavigationEvent
import org.signal.appsettings.routes.navigateBack
import org.thoughtcrime.securesms.flags.CollieFlags
import org.signal.appsettings.R as AppSettingsR

@Composable
fun RemoteRecoverySettingsEntry(parentEventEmitter: (AppSettingsNavigationEvent) -> Unit) {
  if (!CollieFlags.remoteRecovery) {
    LaunchedEffect(Unit) { parentEventEmitter.navigateBack() }
    return
  }

  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val authenticate = rememberBackupKeyPhoneAuthentication(stringResource(AppSettingsR.string.RemoteRecoverySettings__auth_prompt))
  var uiState by remember { mutableStateOf(RemoteRecoverySettingsState()) }
  var checkEpoch by remember { mutableStateOf(0L) }

  val invalidKeyError = stringResource(AppSettingsR.string.RemoteRecoverySettings__pair_dialog_invalid_key)
  val passphraseRequiredError = stringResource(AppSettingsR.string.RemoteRecoverySettings__error_passphrase_required)
  val controllerRequiredError = stringResource(AppSettingsR.string.RemoteRecoverySettings__error_controller_required)
  val eraseRequiredError = stringResource(AppSettingsR.string.RemoteRecoverySettings__error_erase_required)
  val eraseFailedLockedError = stringResource(AppSettingsR.string.RemoteRecoverySettings__error_erase_failed_locked)
  val unlinkedEraseOnlyError = stringResource(AppSettingsR.string.RemoteRecoverySettings__error_unlinked_erase_only)
  val saveFailedError = stringResource(AppSettingsR.string.RemoteRecoverySettings__error_save_failed)

  fun mapSnapshot(snap: RemoteRecoveryStore.Snapshot, error: String? = null): RemoteRecoverySettingsState {
    val passphraseReady = RemoteRecoveryHandler.isPassphraseLockReady(context)
    return when (snap) {
      is RemoteRecoveryStore.Snapshot.Corrupt -> RemoteRecoverySettingsState(
        isLoading = false,
        isCorrupt = true,
        passphraseLockReady = passphraseReady,
        product = RemoteRecoveryProtocol.expectedProduct(),
        errorMessage = error,
      )
      is RemoteRecoveryStore.Snapshot.Uninitialized -> RemoteRecoverySettingsState(
        isLoading = false,
        isCorrupt = false,
        passphraseLockReady = passphraseReady,
        product = RemoteRecoveryProtocol.expectedProduct(),
        errorMessage = error,
      )
      is RemoteRecoveryStore.Snapshot.Loaded -> {
        val s = snap.state
        RemoteRecoverySettingsState(
          isLoading = false,
          isCorrupt = false,
          lockEnabled = s.lockEnabled,
          eraseEnabled = s.eraseEnabled,
          eraseAfterUnlinkConsented = s.eraseAfterUnlinkConsented,
          unlinkedEraseOnly = s.unlinkedEraseOnly,
          eraseFailedLocked = s.eraseFailedLocked,
          passphraseLockReady = passphraseReady,
          product = s.product,
          installationId = s.installationId,
          enrollmentGeneration = s.enrollmentGeneration,
          hasControllerKey = s.controllerPublicKey != null,
          controllerLabel = s.controllerLabel,
          controllerKeyFingerprint = s.controllerFingerprint(),
          deviceKeyFingerprint = RemoteRecoveryStore.restoreDeviceIdentity(s)?.fingerprint,
          exportedReceiptJson = null,
          reachabilityStatus = null,
          errorMessage = error,
        )
      }
    }
  }

  fun translateError(reason: String): String = when (reason) {
    "invalid_controller_key" -> invalidKeyError
    "passphrase_required" -> passphraseRequiredError
    "controller_key_required" -> controllerRequiredError
    "erase_required" -> eraseRequiredError
    "erase_failed_locked" -> eraseFailedLockedError
    "unlinked_erase_only" -> unlinkedEraseOnlyError
    else -> saveFailedError
  }

  LaunchedEffect(Unit) {
    val initial = withContext(Dispatchers.IO) {
      RemoteRecoveryStore.ensureInitialized(context)
    }
    uiState = mapSnapshot(initial)
  }

  fun runAuthenticatedMutation(mutation: () -> RemoteRecoveryStore.MutationResult) {
    authenticate {
      checkEpoch += 1L
      scope.launch {
        val result = withContext(Dispatchers.IO) { mutation() }
        uiState = when (result) {
          is RemoteRecoveryStore.MutationResult.Updated -> mapSnapshot(RemoteRecoveryStore.Snapshot.Loaded(result.state))
          is RemoteRecoveryStore.MutationResult.Failed -> {
            val refreshed = withContext(Dispatchers.IO) { RemoteRecoveryStore.snapshot(context) }
            mapSnapshot(refreshed, error = translateError(result.reason))
          }
        }
      }
    }
  }

  RemoteRecoverySettingsScreen(
    state = uiState,
    validatePublicKey = { RemoteRecoveryProtocol.parseCanonicalPublicKey(it) != null },
    onEvent = { event ->
      when (event) {
        RemoteRecoverySettingsEvent.NavigateBackClicked -> parentEventEmitter.navigateBack()
        RemoteRecoverySettingsEvent.DismissError -> uiState = uiState.copy(errorMessage = null)
        is RemoteRecoverySettingsEvent.PairControllerSubmitted -> {
          runAuthenticatedMutation {
            RemoteRecoveryStore.pairControllerKey(context, event.publicKeyB64Url, event.label)
          }
        }
        is RemoteRecoverySettingsEvent.EnrollDeviceIdentitySubmitted -> {
          authenticate {
            scope.launch {
              val enrolled = withContext(Dispatchers.IO) {
                val activeRoute = synchronized(im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle.monitor) {
                  val liveAccountId = org.thoughtcrime.securesms.keyvalue.SignalStore.account.aci?.toString()
                    ?: return@synchronized null
                  im.molly.unifiedpush.control.ReceiverControlState.parse(
                    org.thoughtcrime.securesms.keyvalue.SignalStore.unifiedpush.v4ReceiverState,
                  )?.takeIf { it.confirmed && it.accountId.equals(liveAccountId, ignoreCase = true) }
                } ?: return@withContext null
                RemoteRecoveryStore.enrollDeviceIdentity(
                  context = context,
                  accountId = activeRoute.accountId,
                  receiverId = activeRoute.receiverId,
                  origin = event.origin,
                )
              }
              uiState = if (enrolled != null) {
                mapSnapshot(RemoteRecoveryStore.Snapshot.Loaded(enrolled.second))
              } else {
                uiState.copy(
                  exportedReceiptJson = null,
                  errorMessage = "Confirmed active encrypted push enrollment is required.",
                )
              }
            }
          }
        }
        RemoteRecoverySettingsEvent.CheckNowClicked -> {
          val startedEpoch = checkEpoch
          uiState = uiState.copy(reachabilityStatus = "Checking recovery listener…")
          scope.launch {
            val outcome = withContext(Dispatchers.IO) {
              RemoteRecoveryHandler.checkPendingReconnectDetailed(context)
            }
            if (checkEpoch != startedEpoch) return@launch
            uiState = when (outcome) {
              is RemoteRecoveryHandler.ReconnectCheckOutcome.ArmedNoPending -> uiState.copy(
                reachabilityStatus = "Connected (armed) — nothing pending.",
              )
              is RemoteRecoveryHandler.ReconnectCheckOutcome.ArmedPendingCommitted -> uiState.copy(
                reachabilityStatus = if (outcome.cleared) "Erase command verified and initiated." else "Erase command verified; waiting to retry clear.",
              )
              is RemoteRecoveryHandler.ReconnectCheckOutcome.StateChanged -> uiState.copy(
                reachabilityStatus = "Settings changed during check. Please check again.",
              )
              is RemoteRecoveryHandler.ReconnectCheckOutcome.NotEligible -> uiState.copy(
                reachabilityStatus = "Not ready (${outcome.reason}). Enable erase, post-unlink consent, and device key first.",
              )
              is RemoteRecoveryHandler.ReconnectCheckOutcome.Failed -> uiState.copy(
                reachabilityStatus = "Not reachable yet (${outcome.reason}). Import the signed receipt into Collie Pack first, verify the HTTPS listener, then check again.",
              )
            }
          }
        }
        RemoteRecoverySettingsEvent.ExportReceiptClicked -> {
          authenticate {
            scope.launch {
              val receipt = withContext(Dispatchers.IO) {
                RemoteRecoveryStore.exportSignedReceipt(context)
              }
              uiState = if (receipt != null) {
                uiState.copy(exportedReceiptJson = receipt, errorMessage = null)
              } else {
                uiState.copy(errorMessage = saveFailedError)
              }
            }
          }
        }
        is RemoteRecoverySettingsEvent.LockToggled -> {
          runAuthenticatedMutation {
            val passphraseReady = RemoteRecoveryHandler.isPassphraseLockReady(context)
            RemoteRecoveryStore.setLockEnabled(context, event.enabled, passphraseReady)
          }
        }
        is RemoteRecoverySettingsEvent.EraseToggled -> {
          runAuthenticatedMutation {
            RemoteRecoveryStore.setEraseEnabled(context, event.enabled)
          }
        }
        is RemoteRecoverySettingsEvent.EraseAfterUnlinkConsentedToggled -> {
          runAuthenticatedMutation {
            RemoteRecoveryStore.setEraseAfterUnlinkConsented(context, event.consented)
          }
        }
        RemoteRecoverySettingsEvent.RevokeGrantsConfirmed -> {
          runAuthenticatedMutation {
            RemoteRecoveryStore.revokeGrants(context)
          }
        }
        RemoteRecoverySettingsEvent.ResetCorruptConfirmed -> {
          runAuthenticatedMutation {
            RemoteRecoveryStore.resetCorruptState(context)
          }
        }
      }
    },
  )
}
