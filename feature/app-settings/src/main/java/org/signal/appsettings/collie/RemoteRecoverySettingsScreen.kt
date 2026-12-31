/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import org.signal.appsettings.AppSettingsLazyColumn
import org.signal.appsettings.R
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Dialogs
import org.signal.core.ui.compose.Dividers
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.SignalPreviewWrapper
import org.signal.core.ui.compose.horizontalGutters
import androidx.compose.ui.tooling.preview.PreviewWrapper

enum class RemoteRecoveryStatus {
  NOT_PAIRED,

  /** Only the earlier `remote-control/v1` setup is active. */
  OLD_PAIRING,
  REPAIR_REQUIRED,
  UNAVAILABLE,
  PENDING,
  NOTHING_ALLOWED,
  NO_ADDRESS,
  NEEDS_APPROVAL,
  READY,
}

data class RemoteRecoverySettingsState(
  val isLoading: Boolean = true,
  val status: RemoteRecoveryStatus = RemoteRecoveryStatus.NOT_PAIRED,
  val earlierPairing: Boolean = false,
  val lockAllowed: Boolean = false,
  val eraseAllowed: Boolean = false,
  val passphraseLockReady: Boolean = false,
  val phoneFingerprint: String = "",
  val computerFingerprint: String = "",
  val errorMessage: String? = null,
) {
  val isPaired: Boolean
    get() = when (status) {
      RemoteRecoveryStatus.NOTHING_ALLOWED, RemoteRecoveryStatus.NO_ADDRESS,
      RemoteRecoveryStatus.NEEDS_APPROVAL, RemoteRecoveryStatus.READY -> true
      else -> false
    }

  val canRemove: Boolean
    get() = !isLoading && status != RemoteRecoveryStatus.NOT_PAIRED && status != RemoteRecoveryStatus.UNAVAILABLE
}

sealed interface RemoteRecoverySettingsEvent {
  data object NavigateBackClicked : RemoteRecoverySettingsEvent
  data object ScanClicked : RemoteRecoverySettingsEvent
  data class KeySubmitted(val key: String) : RemoteRecoverySettingsEvent
  data class LockToggled(val enabled: Boolean) : RemoteRecoverySettingsEvent
  data class EraseToggled(val enabled: Boolean) : RemoteRecoverySettingsEvent
  data object CopyDetailsClicked : RemoteRecoverySettingsEvent
  data object RemoveConfirmed : RemoteRecoverySettingsEvent
  data object DismissError : RemoteRecoverySettingsEvent
}

object RemoteRecoverySettingsTestTags {
  const val SCROLLER = "collie-remote-recovery-scroller"
  const val ROW_SCAN = "collie-remote-recovery-scan"
  const val ROW_ENTER_KEY = "collie-remote-recovery-enter-key"
  const val ROW_STATUS = "collie-remote-recovery-status"
  const val ROW_LOCK_TOGGLE = "collie-remote-recovery-lock-toggle"
  const val ROW_ERASE_TOGGLE = "collie-remote-recovery-erase-toggle"
  const val ROW_PHONE_CODE = "collie-remote-recovery-phone-code"
  const val ROW_COMPUTER_CODE = "collie-remote-recovery-computer-code"
  const val ROW_COPY_DETAILS = "collie-remote-recovery-copy-details"
  const val ROW_REMOVE = "collie-remote-recovery-remove"
}

@Composable
fun RemoteRecoverySettingsScreen(
  state: RemoteRecoverySettingsState,
  onEvent: (RemoteRecoverySettingsEvent) -> Unit,
  validateKey: (String) -> Boolean = { true },
  modifier: Modifier = Modifier,
) {
  var showKeyDialog by remember { mutableStateOf(false) }
  var showEraseDialog by remember { mutableStateOf(false) }
  var showRemoveDialog by remember { mutableStateOf(false) }

  if (showKeyDialog) {
    KeyDialog(
      validateKey = validateKey,
      onConfirm = { key ->
        showKeyDialog = false
        onEvent(RemoteRecoverySettingsEvent.KeySubmitted(key))
      },
      onDismiss = { showKeyDialog = false },
    )
  }

  if (showEraseDialog) {
    Dialogs.SimpleAlertDialog(
      title = stringResource(R.string.RemoteRecoverySettings__erase_confirm_title),
      body = stringResource(R.string.RemoteRecoverySettings__erase_confirm_body),
      confirm = stringResource(R.string.RemoteRecoverySettings__erase_confirm_action),
      dismiss = stringResource(android.R.string.cancel),
      onConfirm = {
        showEraseDialog = false
        onEvent(RemoteRecoverySettingsEvent.EraseToggled(true))
      },
      onDismiss = { showEraseDialog = false },
    )
  }

  if (showRemoveDialog && state.canRemove) {
    Dialogs.SimpleAlertDialog(
      title = stringResource(R.string.RemoteRecoverySettings__remove_confirm_title),
      body = stringResource(
        if (state.earlierPairing || !state.isPaired) {
          R.string.RemoteRecoverySettings__remove_all_confirm_body
        } else {
          R.string.RemoteRecoverySettings__remove_confirm_body
        },
      ),
      confirm = stringResource(R.string.RemoteRecoverySettings__remove_confirm_action),
      dismiss = stringResource(android.R.string.cancel),
      onConfirm = {
        showRemoveDialog = false
        onEvent(RemoteRecoverySettingsEvent.RemoveConfirmed)
      },
      onDismiss = { showRemoveDialog = false },
    )
  }

  state.errorMessage?.let { message ->
    Dialogs.SimpleMessageDialog(
      message = message,
      dismiss = stringResource(android.R.string.ok),
      onDismiss = { onEvent(RemoteRecoverySettingsEvent.DismissError) },
    )
  }

  Scaffolds.Settings(
    title = stringResource(R.string.RemoteRecoverySettings__title),
    navigationContentDescription = stringResource(R.string.AppSettingsScreen__go_back),
    navigationIcon = SignalIcons.ArrowStart.imageVector,
    onNavigationClick = { onEvent(RemoteRecoverySettingsEvent.NavigateBackClicked) },
    modifier = modifier,
    expandableTitle = true,
  ) { contentPadding ->
    AppSettingsLazyColumn(
      scaffoldPadding = contentPadding,
      modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.SCROLLER),
    ) {
      item { Note(stringResource(R.string.RemoteRecoverySettings__description)) }
      if (state.isLoading) return@AppSettingsLazyColumn

      if (state.status == RemoteRecoveryStatus.UNAVAILABLE) {
        item { Note(stringResource(R.string.RemoteRecoverySettings__unavailable)) }
      } else if (state.status == RemoteRecoveryStatus.PENDING) {
        item { Note(stringResource(R.string.RemoteRecoverySettings__pending)) }
      } else if (state.status == RemoteRecoveryStatus.REPAIR_REQUIRED) {
        item { Note(stringResource(R.string.RemoteRecoverySettings__repair_required)) }
      } else if (!state.isPaired) {
        if (state.status == RemoteRecoveryStatus.OLD_PAIRING) {
          item { Note(stringResource(R.string.RemoteRecoverySettings__old_pairing)) }
        }
        item {
          Rows.TextRow(
            text = stringResource(R.string.RemoteRecoverySettings__scan),
            label = stringResource(R.string.RemoteRecoverySettings__scan_summary),
            onClick = { onEvent(RemoteRecoverySettingsEvent.ScanClicked) },
            modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_SCAN),
          )
        }
        item {
          Rows.TextRow(
            text = stringResource(R.string.RemoteRecoverySettings__enter_key),
            onClick = { showKeyDialog = true },
            modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_ENTER_KEY),
          )
        }
      } else {
        item {
          Rows.TextRow(
            text = stringResource(R.string.RemoteRecoverySettings__status_title),
            label = stringResource(
              if (state.earlierPairing && state.status == RemoteRecoveryStatus.READY) {
                R.string.RemoteRecoverySettings__new_pairing_ready
              } else {
                state.status.description()
              },
            ),
            modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_STATUS),
          )
        }
        if (state.earlierPairing) {
          item { Note(stringResource(R.string.RemoteRecoverySettings__earlier_pairing_remains)) }
        }
        if (state.status == RemoteRecoveryStatus.NEEDS_APPROVAL) {
          item { PhoneCode(state) }
        }

        item { Dividers.Default() }
        item {
          Rows.ToggleRow(
            checked = state.lockAllowed,
            enabled = state.lockAllowed || state.passphraseLockReady,
            text = stringResource(R.string.RemoteRecoverySettings__lock_title),
            label = stringResource(
              if (state.passphraseLockReady) {
                R.string.RemoteRecoverySettings__lock_summary
              } else {
                R.string.RemoteRecoverySettings__lock_requires_passphrase
              },
            ),
            onCheckChanged = { onEvent(RemoteRecoverySettingsEvent.LockToggled(it)) },
            modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_LOCK_TOGGLE),
          )
        }
        item {
          Rows.ToggleRow(
            checked = state.eraseAllowed,
            text = stringResource(R.string.RemoteRecoverySettings__erase_title),
            label = stringResource(R.string.RemoteRecoverySettings__erase_summary),
            onCheckChanged = { allowed ->
              if (allowed) showEraseDialog = true else onEvent(RemoteRecoverySettingsEvent.EraseToggled(false))
            },
            modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_ERASE_TOGGLE),
          )
        }
        item { Note(stringResource(R.string.RemoteRecoverySettings__delivery_note)) }

        item { Dividers.Default() }
        if (state.status != RemoteRecoveryStatus.NEEDS_APPROVAL) {
          item { PhoneCode(state) }
        }
        item {
          MonospaceIdentityRow(
            title = stringResource(R.string.RemoteRecoverySettings__computer_code),
            value = state.computerFingerprint,
            testTag = RemoteRecoverySettingsTestTags.ROW_COMPUTER_CODE,
          )
        }
        if (state.status == RemoteRecoveryStatus.NEEDS_APPROVAL) {
          item {
            Rows.TextRow(
              text = stringResource(R.string.RemoteRecoverySettings__copy_details),
              label = stringResource(R.string.RemoteRecoverySettings__copy_details_summary),
              onClick = { onEvent(RemoteRecoverySettingsEvent.CopyDetailsClicked) },
              modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_COPY_DETAILS),
            )
          }
        }
      }

      if (state.canRemove) {
        item {
          Rows.TextRow(
            text = stringResource(R.string.RemoteRecoverySettings__remove),
            onClick = { showRemoveDialog = true },
            modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_REMOVE),
          )
        }
      }
    }
  }
}

private fun RemoteRecoveryStatus.description(): Int = when (this) {
  RemoteRecoveryStatus.NO_ADDRESS -> R.string.RemoteRecoverySettings__status_address
  RemoteRecoveryStatus.NEEDS_APPROVAL -> R.string.RemoteRecoverySettings__status_approve
  RemoteRecoveryStatus.READY -> R.string.RemoteRecoverySettings__status_ready
  else -> R.string.RemoteRecoverySettings__status_choose
}

@Composable
private fun Note(text: String) {
  Text(
    text = text,
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.horizontalGutters().padding(vertical = 8.dp),
  )
}

@Composable
private fun PhoneCode(state: RemoteRecoverySettingsState) {
  MonospaceIdentityRow(
    title = stringResource(R.string.RemoteRecoverySettings__phone_code),
    value = state.phoneFingerprint,
    testTag = RemoteRecoverySettingsTestTags.ROW_PHONE_CODE,
  )
}

@Composable
private fun MonospaceIdentityRow(
  title: String,
  value: String,
  testTag: String,
) {
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .horizontalGutters()
      .padding(vertical = 10.dp)
      .testTag(testTag),
  ) {
    Text(
      text = title,
      style = MaterialTheme.typography.bodyLarge,
    )
    Spacer(modifier = Modifier.height(2.dp))
    SelectionContainer {
      Text(
        text = value,
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun KeyDialog(
  validateKey: (String) -> Boolean,
  onConfirm: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  var key by remember { mutableStateOf("") }
  var invalid by remember { mutableStateOf(false) }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.RemoteRecoverySettings__key_dialog_title)) },
    text = {
      OutlinedTextField(
        value = key,
        onValueChange = {
          key = it
          invalid = false
        },
        label = { Text(stringResource(R.string.RemoteRecoverySettings__key_dialog_label)) },
        isError = invalid,
        supportingText = if (invalid) {
          { Text(stringResource(R.string.RemoteRecoverySettings__invalid_key)) }
        } else {
          null
        },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
      )
    },
    confirmButton = {
      TextButton(onClick = { if (validateKey(key.trim())) onConfirm(key.trim()) else invalid = true }) {
        Text(stringResource(R.string.RemoteRecoverySettings__key_dialog_action))
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
    },
  )
}

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun RemoteRecoverySettingsScreenPreview() {
  RemoteRecoverySettingsScreen(
    state = RemoteRecoverySettingsState(
      isLoading = false,
      status = RemoteRecoveryStatus.NEEDS_APPROVAL,
      eraseAllowed = true,
      passphraseLockReady = true,
      phoneFingerprint = "79B5 562E 8FE6 54F9 4078 B112 E8A9 8BA7",
      computerFingerprint = "0123 4567 89AB CDEF 0123 4567 89AB CDEF",
    ),
    onEvent = {},
  )
}
