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
import org.signal.core.ui.compose.Texts
import org.signal.core.ui.compose.horizontalGutters
import androidx.compose.ui.tooling.preview.PreviewWrapper

data class RemoteRecoverySettingsState(
  val isLoading: Boolean = true,
  val isCorrupt: Boolean = false,
  val lockEnabled: Boolean = false,
  val eraseEnabled: Boolean = false,
  val eraseAfterUnlinkConsented: Boolean = false,
  val unlinkedEraseOnly: Boolean = false,
  val eraseFailedLocked: Boolean = false,
  val passphraseLockReady: Boolean = false,
  val product: String = "",
  val installationId: String = "",
  val enrollmentGeneration: Long = 1L,
  val hasControllerKey: Boolean = false,
  val controllerLabel: String? = null,
  val controllerKeyFingerprint: String? = null,
  val deviceKeyFingerprint: String? = null,
  val exportedReceiptJson: String? = null,
  val reachabilityStatus: String? = null,
  val errorMessage: String? = null,
)

sealed interface RemoteRecoverySettingsEvent {
  data object NavigateBackClicked : RemoteRecoverySettingsEvent
  data class PairControllerSubmitted(val publicKeyB64Url: String, val label: String) : RemoteRecoverySettingsEvent
  data class EnrollDeviceIdentitySubmitted(val origin: String) : RemoteRecoverySettingsEvent
  data object ExportReceiptClicked : RemoteRecoverySettingsEvent
  data object CheckNowClicked : RemoteRecoverySettingsEvent
  data class LockToggled(val enabled: Boolean) : RemoteRecoverySettingsEvent
  data class EraseToggled(val enabled: Boolean) : RemoteRecoverySettingsEvent
  data class EraseAfterUnlinkConsentedToggled(val consented: Boolean) : RemoteRecoverySettingsEvent
  data object RevokeGrantsConfirmed : RemoteRecoverySettingsEvent
  data object ResetCorruptConfirmed : RemoteRecoverySettingsEvent
  data object DismissError : RemoteRecoverySettingsEvent
}

object RemoteRecoverySettingsTestTags {
  const val SCROLLER = "collie-remote-recovery-scroller"
  const val ROW_PAIR_KEY = "collie-remote-recovery-pair-key"
  const val ROW_REVOKE_GRANTS = "collie-remote-recovery-revoke-grants"
  const val ROW_LOCK_TOGGLE = "collie-remote-recovery-lock-toggle"
  const val ROW_ERASE_TOGGLE = "collie-remote-recovery-erase-toggle"
  const val ROW_ERASE_AFTER_UNLINK_TOGGLE = "collie-remote-recovery-erase-after-unlink-toggle"
  const val ROW_PRODUCT = "collie-remote-recovery-product"
  const val ROW_INSTALLATION_ID = "collie-remote-recovery-installation-id"
  const val ROW_GENERATION = "collie-remote-recovery-generation"
  const val ROW_FINGERPRINT = "collie-remote-recovery-fingerprint"
  const val ROW_DEVICE_FINGERPRINT = "collie-remote-recovery-device-fingerprint"
  const val ROW_ENROLL_DEVICE = "collie-remote-recovery-enroll-device"
  const val ROW_EXPORT_RECEIPT = "collie-remote-recovery-export-receipt"
  const val ROW_CHECK_NOW = "collie-remote-recovery-check-now"
  const val ROW_RESET_CORRUPT = "collie-remote-recovery-reset-corrupt"
}

@Composable
fun RemoteRecoverySettingsScreen(
  state: RemoteRecoverySettingsState,
  onEvent: (RemoteRecoverySettingsEvent) -> Unit,
  validatePublicKey: (String) -> Boolean = { true },
  modifier: Modifier = Modifier,
) {
  var showPairDialog by remember { mutableStateOf(false) }
  var showEnrollDeviceDialog by remember { mutableStateOf(false) }
  var showEraseConfirmDialog by remember { mutableStateOf(false) }
  var showEraseAfterUnlinkConfirmDialog by remember { mutableStateOf(false) }
  var showRevokeConfirmDialog by remember { mutableStateOf(false) }

  if (showPairDialog) {
    PairControllerKeyDialog(
      initialLabel = state.controllerLabel.orEmpty(),
      validatePublicKey = validatePublicKey,
      onConfirm = { key, label ->
        showPairDialog = false
        onEvent(RemoteRecoverySettingsEvent.PairControllerSubmitted(key, label))
      },
      onDismiss = { showPairDialog = false },
    )
  }

  if (showEnrollDeviceDialog) {
    EnrollDeviceIdentityDialog(
      onConfirm = { origin ->
        showEnrollDeviceDialog = false
        onEvent(RemoteRecoverySettingsEvent.EnrollDeviceIdentitySubmitted(origin))
      },
      onDismiss = { showEnrollDeviceDialog = false },
    )
  }

  if (showEraseConfirmDialog) {
    Dialogs.SimpleAlertDialog(
      title = stringResource(R.string.RemoteRecoverySettings__erase_confirm_title),
      body = stringResource(R.string.RemoteRecoverySettings__erase_confirm_body),
      confirm = stringResource(R.string.RemoteRecoverySettings__erase_confirm_action),
      dismiss = stringResource(android.R.string.cancel),
      onConfirm = {
        showEraseConfirmDialog = false
        onEvent(RemoteRecoverySettingsEvent.EraseToggled(true))
      },
      onDismiss = { showEraseConfirmDialog = false },
    )
  }

  if (showEraseAfterUnlinkConfirmDialog) {
    Dialogs.SimpleAlertDialog(
      title = stringResource(R.string.RemoteRecoverySettings__erase_after_unlink_confirm_title),
      body = stringResource(R.string.RemoteRecoverySettings__erase_after_unlink_confirm_body),
      confirm = stringResource(R.string.RemoteRecoverySettings__erase_after_unlink_confirm_action),
      dismiss = stringResource(android.R.string.cancel),
      onConfirm = {
        showEraseAfterUnlinkConfirmDialog = false
        onEvent(RemoteRecoverySettingsEvent.EraseAfterUnlinkConsentedToggled(true))
      },
      onDismiss = { showEraseAfterUnlinkConfirmDialog = false },
    )
  }

  if (showRevokeConfirmDialog) {
    Dialogs.SimpleAlertDialog(
      title = stringResource(R.string.RemoteRecoverySettings__revoke_confirm_title),
      body = stringResource(R.string.RemoteRecoverySettings__revoke_confirm_body),
      confirm = stringResource(R.string.RemoteRecoverySettings__revoke_confirm_action),
      dismiss = stringResource(android.R.string.cancel),
      onConfirm = {
        showRevokeConfirmDialog = false
        onEvent(RemoteRecoverySettingsEvent.RevokeGrantsConfirmed)
      },
      onDismiss = { showRevokeConfirmDialog = false },
    )
  }

  state.errorMessage?.let { msg ->
    Dialogs.SimpleMessageDialog(
      message = msg,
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
      item {
        Text(
          text = stringResource(R.string.RemoteRecoverySettings__description),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.horizontalGutters().padding(vertical = 8.dp),
        )
      }

      if (state.isCorrupt) {
        item {
          Text(
            text = stringResource(R.string.RemoteRecoverySettings__corrupt_banner),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.horizontalGutters().padding(vertical = 8.dp),
          )
        }
        item {
          Rows.TextRow(
            text = stringResource(R.string.RemoteRecoverySettings__reset_corrupt),
            onClick = { onEvent(RemoteRecoverySettingsEvent.ResetCorruptConfirmed) },
            modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_RESET_CORRUPT),
          )
        }
        return@AppSettingsLazyColumn
      }

      if (state.eraseFailedLocked) {
        item {
          Text(
            text = stringResource(R.string.RemoteRecoverySettings__error_erase_failed_locked),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.horizontalGutters().padding(vertical = 8.dp),
          )
        }
      }

      item { Dividers.Default() }
      item { Texts.SectionHeader(text = stringResource(R.string.RemoteRecoverySettings__section_controller)) }

      item {
        val pairTitle = if (state.hasControllerKey) {
          stringResource(R.string.RemoteRecoverySettings__rotate_key)
        } else {
          stringResource(R.string.RemoteRecoverySettings__pair_key)
        }
        val pairLabel = when {
          !state.hasControllerKey -> stringResource(R.string.RemoteRecoverySettings__not_paired)
          !state.controllerLabel.isNullOrBlank() -> stringResource(R.string.RemoteRecoverySettings__paired_with_label, state.controllerLabel)
          else -> stringResource(R.string.RemoteRecoverySettings__paired_no_label)
        }
        Rows.TextRow(
          text = pairTitle,
          label = pairLabel,
          enabled = !state.isLoading && !state.eraseFailedLocked,
          onClick = { showPairDialog = true },
          modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_PAIR_KEY),
        )
      }

      if (state.hasControllerKey || state.lockEnabled || state.eraseEnabled || state.eraseFailedLocked) {
        item {
          Rows.TextRow(
            text = stringResource(R.string.RemoteRecoverySettings__revoke_grants),
            label = stringResource(R.string.RemoteRecoverySettings__revoke_grants_summary),
            enabled = !state.isLoading,
            onClick = { showRevokeConfirmDialog = true },
            modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_REVOKE_GRANTS),
          )
        }
      }

      item { Dividers.Default() }
      item { Texts.SectionHeader(text = stringResource(R.string.RemoteRecoverySettings__section_commands)) }

      item {
        Rows.ToggleRow(
          checked = state.lockEnabled,
          enabled = !state.isLoading && !state.eraseFailedLocked && !state.unlinkedEraseOnly &&
            state.hasControllerKey && (state.lockEnabled || state.passphraseLockReady),
          text = stringResource(R.string.RemoteRecoverySettings__lock_title),
          label = stringResource(R.string.RemoteRecoverySettings__lock_summary),
          onCheckChanged = { onEvent(RemoteRecoverySettingsEvent.LockToggled(it)) },
          modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_LOCK_TOGGLE),
        )
      }

      if (!state.passphraseLockReady) {
        item {
          Text(
            text = stringResource(R.string.RemoteRecoverySettings__lock_requires_passphrase),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.horizontalGutters().padding(bottom = 8.dp),
          )
        }
      }

      item {
        Rows.ToggleRow(
          checked = state.eraseEnabled,
          enabled = !state.isLoading && !state.eraseFailedLocked && state.hasControllerKey,
          text = stringResource(R.string.RemoteRecoverySettings__erase_title),
          label = stringResource(R.string.RemoteRecoverySettings__erase_summary),
          onCheckChanged = { desired ->
            if (desired) {
              showEraseConfirmDialog = true
            } else {
              onEvent(RemoteRecoverySettingsEvent.EraseToggled(false))
            }
          },
          modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_ERASE_TOGGLE),
        )
      }

      item {
        Rows.ToggleRow(
          checked = state.eraseEnabled && state.eraseAfterUnlinkConsented,
          enabled = !state.isLoading && !state.eraseFailedLocked && state.hasControllerKey && state.eraseEnabled,
          text = stringResource(R.string.RemoteRecoverySettings__erase_after_unlink_title),
          label = stringResource(R.string.RemoteRecoverySettings__erase_after_unlink_summary),
          onCheckChanged = { desired ->
            if (desired) {
              showEraseAfterUnlinkConfirmDialog = true
            } else {
              onEvent(RemoteRecoverySettingsEvent.EraseAfterUnlinkConsentedToggled(false))
            }
          },
          modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_ERASE_AFTER_UNLINK_TOGGLE),
        )
      }

      item { Dividers.Default() }
      item { Texts.SectionHeader(text = stringResource(R.string.RemoteRecoverySettings__section_identity)) }

      item {
        MonospaceIdentityRow(
          title = stringResource(R.string.RemoteRecoverySettings__product_label),
          value = state.product.ifEmpty { "—" },
          testTag = RemoteRecoverySettingsTestTags.ROW_PRODUCT,
        )
      }

      item {
        MonospaceIdentityRow(
          title = stringResource(R.string.RemoteRecoverySettings__installation_id_label),
          value = state.installationId.ifEmpty { "—" },
          testTag = RemoteRecoverySettingsTestTags.ROW_INSTALLATION_ID,
        )
      }

      item {
        MonospaceIdentityRow(
          title = stringResource(R.string.RemoteRecoverySettings__generation_label),
          value = state.enrollmentGeneration.toString(),
          testTag = RemoteRecoverySettingsTestTags.ROW_GENERATION,
        )
      }

      item {
        MonospaceIdentityRow(
          title = stringResource(R.string.RemoteRecoverySettings__fingerprint_label),
          value = state.controllerKeyFingerprint ?: stringResource(R.string.RemoteRecoverySettings__not_paired),
          testTag = RemoteRecoverySettingsTestTags.ROW_FINGERPRINT,
        )
      }

      item {
        MonospaceIdentityRow(
          title = "Device key fingerprint",
          value = state.deviceKeyFingerprint ?: "Not enrolled",
          testTag = RemoteRecoverySettingsTestTags.ROW_DEVICE_FINGERPRINT,
        )
      }

      if (state.hasControllerKey && !state.eraseFailedLocked) {
        item {
          Rows.TextRow(
            text = "Enroll device recovery key",
            onClick = { showEnrollDeviceDialog = true },
            modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_ENROLL_DEVICE),
          )
        }
      }

      if (state.deviceKeyFingerprint != null && (state.lockEnabled || state.eraseEnabled)) {
        item {
          Rows.TextRow(
            text = "Export signed recovery receipt",
            onClick = { onEvent(RemoteRecoverySettingsEvent.ExportReceiptClicked) },
            modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_EXPORT_RECEIPT),
          )
        }
      }

      if (state.deviceKeyFingerprint != null && state.eraseEnabled && state.eraseAfterUnlinkConsented) {
        item {
          Text(
            text = "Step 1: Export and import this signed receipt into Collie Pack (compare fingerprints). Step 2: Tap Check recovery connection now to verify reachability.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.horizontalGutters().padding(vertical = 4.dp),
          )
        }
        item {
          Rows.TextRow(
            text = "Check recovery connection now",
            onClick = { onEvent(RemoteRecoverySettingsEvent.CheckNowClicked) },
            modifier = Modifier.testTag(RemoteRecoverySettingsTestTags.ROW_CHECK_NOW),
          )
        }
        state.reachabilityStatus?.let { statusText ->
          item {
            MonospaceIdentityRow(
              title = "Last reachability check",
              value = statusText,
              testTag = "collie-remote-recovery-reachability-status",
            )
          }
        }
      }

      state.exportedReceiptJson?.let { receipt ->
        item {
          MonospaceIdentityRow(
            title = "Signed public receipt (import into Collie Pack)",
            value = receipt,
            testTag = "collie-remote-recovery-exported-receipt",
          )
        }
      }

      item {
        Text(
          text = stringResource(R.string.RemoteRecoverySettings__delivery_note),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.horizontalGutters().padding(vertical = 8.dp),
        )
      }
    }
  }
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
private fun EnrollDeviceIdentityDialog(
  onConfirm: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  var origin by remember { mutableStateOf("") }
  val valid = origin.trim().startsWith("https://")
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Enroll device recovery key") },
    text = {
      Column {
        Text(
          text = "Uses this phone's confirmed active encrypted push enrollment. Enter the HTTPS recovery origin configured in Collie Pack.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
          value = origin,
          onValueChange = { origin = it },
          label = { Text("Recovery HTTPS origin") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
      }
    },
    confirmButton = {
      TextButton(
        enabled = valid,
        onClick = { onConfirm(origin.trim()) },
      ) { Text(stringResource(android.R.string.ok)) }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
    },
  )
}

@Composable
private fun PairControllerKeyDialog(
  initialLabel: String,
  validatePublicKey: (String) -> Boolean,
  onConfirm: (String, String) -> Unit,
  onDismiss: () -> Unit,
) {
  var keyInput by remember { mutableStateOf("") }
  var labelInput by remember { mutableStateOf(initialLabel) }
  var keyError by remember { mutableStateOf(false) }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.RemoteRecoverySettings__pair_dialog_title)) },
    text = {
      Column {
        Text(
          text = stringResource(R.string.RemoteRecoverySettings__pair_dialog_hint),
          style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(modifier = Modifier.height(12.dp))
        OutlinedTextField(
          value = keyInput,
          onValueChange = {
            keyInput = it
            keyError = false
          },
          label = { Text(stringResource(R.string.RemoteRecoverySettings__pair_dialog_key_label)) },
          isError = keyError,
          supportingText = if (keyError) {
            { Text(stringResource(R.string.RemoteRecoverySettings__pair_dialog_invalid_key)) }
          } else null,
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
          value = labelInput,
          onValueChange = { labelInput = it },
          label = { Text(stringResource(R.string.RemoteRecoverySettings__pair_dialog_label_label)) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
      }
    },
    confirmButton = {
      TextButton(
        onClick = {
          val trimmed = keyInput.trim()
          if (validatePublicKey(trimmed)) {
            onConfirm(trimmed, labelInput.trim())
          } else {
            keyError = true
          }
        },
      ) {
        Text(stringResource(R.string.RemoteRecoverySettings__pair_dialog_save))
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) {
        Text(stringResource(android.R.string.cancel))
      }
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
      lockEnabled = true,
      eraseEnabled = false,
      passphraseLockReady = true,
      product = "collieim-android-trailblazer",
      installationId = "11111111-2222-4333-8444-555555555555",
      enrollmentGeneration = 2L,
      hasControllerKey = true,
      controllerLabel = "Workstation",
      controllerKeyFingerprint = "79B5 562E 8FE6 54F9 4078 B112 E8A9 8BA7",
    ),
    onEvent = {},
  )
}
