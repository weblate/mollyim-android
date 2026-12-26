/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.collie

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import im.molly.unifiedpush.components.settings.app.notifications.MollySocketQrScannerActivity
import im.molly.unifiedpush.recovery.InstallationRecovery
import im.molly.unifiedpush.recovery.RemoteErase
import im.molly.unifiedpush.recovery.RemoteErasePairing
import im.molly.unifiedpush.recovery.RemoteRecoveryProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.signal.appsettings.collie.RemoteRecoverySettingsEvent
import org.signal.appsettings.collie.RemoteRecoverySettingsScreen
import org.signal.appsettings.collie.RemoteRecoverySettingsState
import org.signal.appsettings.collie.RemoteRecoveryStatus
import org.signal.appsettings.routes.AppSettingsNavigationEvent
import org.signal.appsettings.routes.navigateBack
import org.thoughtcrime.securesms.flags.CollieFlags
import kotlin.time.Duration.Companion.seconds
import org.signal.appsettings.R as AppSettingsR

@Composable
fun RemoteRecoverySettingsEntry(parentEventEmitter: (AppSettingsNavigationEvent) -> Unit) {
  if (!CollieFlags.remoteRecovery) {
    LaunchedEffect(Unit) { parentEventEmitter.navigateBack() }
    return
  }

  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val authenticate = rememberBackupKeyPhoneAuthentication(stringResource(AppSettingsR.string.RemoteRecoverySettings__auth_prompt))
  var uiState by remember { mutableStateOf(RemoteRecoverySettingsState()) }

  suspend fun refresh(error: Int? = null) {
    val loaded = withContext(Dispatchers.IO) { loadRemoteRecoverySettings(context) }
    uiState = loaded.copy(errorMessage = error?.let(context::getString) ?: uiState.errorMessage)
  }

  // The address, the approval and the passphrase setting all change outside this screen.
  LaunchedEffect(lifecycle) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      while (true) {
        refresh()
        delay(2.seconds)
      }
    }
  }

  /** [change] returns the message to show when it fails. */
  fun change(change: () -> Int?) {
    authenticate {
      scope.launch { refresh(withContext(Dispatchers.IO) { change() }) }
    }
  }

  fun pair(key: String) = change {
    when (RemoteErase.pair(context, key)) {
      RemoteErase.PairResult.PAIRED -> null
      RemoteErase.PairResult.INVALID_KEY -> AppSettingsR.string.RemoteRecoverySettings__invalid_key
      RemoteErase.PairResult.NO_ACCOUNT -> AppSettingsR.string.RemoteRecoverySettings__error_no_account
      RemoteErase.PairResult.NO_PUSH -> AppSettingsR.string.RemoteRecoverySettings__error_no_push
      RemoteErase.PairResult.NOT_SAVED -> AppSettingsR.string.RemoteRecoverySettings__error_save_failed
    }
  }

  fun allow(lock: Boolean? = null, erase: Boolean? = null) = change {
    if (RemoteErase.setAllowed(context, lock, erase)) null else AppSettingsR.string.RemoteRecoverySettings__error_save_failed
  }

  val scanner = rememberLauncherForActivityResult(MollySocketQrScannerActivity.RemoteControlKeyContract()) { data ->
    if (data != null) pair(data)
  }

  RemoteRecoverySettingsScreen(
    state = uiState,
    validateKey = { RemoteRecoveryProtocol.parseCanonicalPublicKey(it) != null },
    onEvent = { event ->
      when (event) {
        RemoteRecoverySettingsEvent.NavigateBackClicked -> parentEventEmitter.navigateBack()
        RemoteRecoverySettingsEvent.ScanClicked -> scanner.launch(Unit)
        is RemoteRecoverySettingsEvent.KeySubmitted -> pair(event.key)
        is RemoteRecoverySettingsEvent.LockToggled -> allow(lock = event.enabled)
        is RemoteRecoverySettingsEvent.EraseToggled -> allow(erase = event.enabled)
        RemoteRecoverySettingsEvent.CopyDetailsClicked -> authenticate {
          scope.launch {
            withContext(Dispatchers.IO) { RemoteErase.reconciledPairingForCopy(context)?.signedOffer() }?.let { copyPrivately(context, it) }
          }
        }
        RemoteRecoverySettingsEvent.RemoveConfirmed -> change {
          if (InstallationRecovery.removeAfterAuthentication(context)) null else AppSettingsR.string.RemoteRecoverySettings__error_save_failed
        }
        RemoteRecoverySettingsEvent.DismissError -> uiState = uiState.copy(errorMessage = null)
      }
    },
  )
}

internal fun loadRemoteRecoverySettings(
  context: Context,
  inspection: InstallationRecovery.Inspection = InstallationRecovery.inspect(context),
): RemoteRecoverySettingsState {
  val issue = when {
    !inspection.canRemove -> RemoteRecoveryStatus.UNAVAILABLE
    inspection.status == InstallationRecovery.RecoveryStatus.RECOVERY_REQUIRED -> RemoteRecoveryStatus.REPAIR_REQUIRED
    inspection.status == InstallationRecovery.RecoveryStatus.PENDING -> RemoteRecoveryStatus.PENDING
    else -> null
  }
  if (issue != null) return RemoteRecoverySettingsState(isLoading = false, status = issue)
  val pairing = inspection.pairing
  val earlierPairing = inspection.earlierPairing
  val passphraseReady = RemoteErase.host.isPassphraseReady(context)
  if (pairing == null) {
    val status = if (earlierPairing) RemoteRecoveryStatus.OLD_PAIRING else RemoteRecoveryStatus.NOT_PAIRED
    return RemoteRecoverySettingsState(isLoading = false, status = status, passphraseLockReady = passphraseReady)
  }
  return RemoteRecoverySettingsState(
    isLoading = false,
    status = pairing.status(),
    earlierPairing = earlierPairing,
    lockAllowed = pairing.lockAllowed,
    eraseAllowed = pairing.eraseAllowed,
    passphraseLockReady = passphraseReady,
    phoneFingerprint = pairing.deviceFingerprint(),
    computerFingerprint = pairing.controllerFingerprint(),
  )
}

private fun RemoteErasePairing.status(): RemoteRecoveryStatus = when {
  !lockAllowed && !eraseAllowed -> RemoteRecoveryStatus.NOTHING_ALLOWED
  !hasAddress -> RemoteRecoveryStatus.NO_ADDRESS
  isConfirmed -> RemoteRecoveryStatus.READY
  else -> RemoteRecoveryStatus.NEEDS_APPROVAL
}

/** The details contain the pairing's secret, so keyboards and clipboard previews should not show them. */
private fun copyPrivately(context: Context, text: String) {
  val clip = ClipData.newPlainText(context.getString(AppSettingsR.string.RemoteRecoverySettings__title), text)
  clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
  context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
  Toast.makeText(context, AppSettingsR.string.RemoteRecoverySettings__copied, Toast.LENGTH_SHORT).show()
}
