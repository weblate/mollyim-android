/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.components.settings.app.backups.local

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.ui.compose.Rows
import org.signal.qr.QrScannerView
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupHttpException
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupOffer
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupPairing
import org.thoughtcrime.securesms.backup.v2.barkup.offer.BackupOffers
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob.ManualEnqueueResult
import org.thoughtcrime.securesms.keyvalue.CollieBarkupValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.io.IOException

/** Shared by the row, which sits in a lazy list, and the sheet, which must also open while that row is off screen. */
internal class BarkupSheetState(visible: Boolean) {
  var visible by mutableStateOf(visible)
  var summary by mutableStateOf(currentSummary())
  var error by mutableStateOf<Int?>(null)
  var confirmingDisconnect by mutableStateOf(false)

  fun open() {
    summary = currentSummary()
    error = null
    confirmingDisconnect = false
    visible = true
  }
}

@Composable
internal fun rememberBarkupSheetState(): BarkupSheetState = remember { BarkupSheetState(visible = BackupOffers.takeShowBarkup()) }

@Composable
internal fun BarkupSettingsRow(sheet: BarkupSheetState) {
  Rows.TextRow(
    text = stringResource(R.string.BarkupSettings__title).asCollieSettingTitle(),
    label = AnnotatedString(sheet.summary?.host ?: stringResource(R.string.BarkupSettings__not_connected)),
    onClick = sheet::open
  )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BarkupSettingsSheet(
  sheet: BarkupSheetState,
  canPair: Boolean,
  onEnrollmentChanged: () -> Unit,
  viewRecoveryKey: () -> Unit
) {
  if (!CollieFlags.barkupRemoteBackup) return

  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var offerText by remember { mutableStateOf("") }
  var busy by remember { mutableStateOf(false) }
  val offer = remember(offerText) {
    if (offerText.isEmpty()) null else try {
      BarkupOffer.parse(offerText)
    } catch (_: IOException) {
      null
    }
  }

  var selectionEnrollmentId by rememberSaveable { mutableStateOf<String?>(null) }
  var selectionError by rememberSaveable { mutableStateOf<Int?>(null) }
  var submittingBackup by remember { mutableStateOf(false) }
  selectionEnrollmentId?.let { enrollmentId ->
    BackupMediaSelectionDialog(
      onDismiss = {
        if (!submittingBackup) {
          selectionEnrollmentId = null
          if (selectionError == R.string.BackupMediaSelection__connection_changed) {
            sheet.summary = currentSummary()
            onEnrollmentChanged()
          }
        }
      },
      submitting = submittingBackup,
      canConfirm = selectionError != R.string.BackupMediaSelection__connection_changed,
      errorMessage = selectionError,
      onConfirm = { selection ->
        if (!submittingBackup) {
          submittingBackup = true
          selectionError = null
          scope.launch {
            try {
              when (CollieRemoteArchiveJob.enqueueManual(selection, enrollmentId)) {
                ManualEnqueueResult.ENQUEUED -> selectionEnrollmentId = null
                ManualEnqueueResult.ROTATION_IN_PROGRESS -> selectionError = R.string.BackupMediaSelection__rotation_in_progress
                ManualEnqueueResult.FAILED -> selectionError = R.string.BackupMediaSelection__queue_failed
                ManualEnqueueResult.ENROLLMENT_CHANGED -> selectionError = R.string.BackupMediaSelection__connection_changed
              }
            } finally {
              submittingBackup = false
            }
          }
        }
      }
    )
  }

  if (!sheet.visible) return

  LaunchedEffect(Unit) {
    while (true) {
      sheet.summary = currentSummary()
      delay(1000)
    }
  }

  var scanning by remember { mutableStateOf(false) }
  val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
    scanning = allowed
    if (!allowed) sheet.error = R.string.BarkupQr__camera
  }
  val current = sheet.summary
  val dismiss = {
    scanning = false
    offerText = ""
    sheet.error = null
    sheet.confirmingDisconnect = false
    sheet.visible = false
  }
  val sheetState = rememberModalBottomSheetState(
    skipPartiallyExpanded = true,
    confirmValueChange = { it != SheetValue.Hidden || !busy }
  )

  ModalBottomSheet(
    onDismissRequest = { if (!busy) dismiss() },
    sheetState = sheetState,
    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    dragHandle = { BottomSheetDefaults.DragHandle() }
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .imePadding()
        .navigationBarsPadding()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 24.dp)
        .padding(bottom = 24.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
      Text(
        text = stringResource(R.string.BarkupSettings__title),
        style = MaterialTheme.typography.titleLarge
      )

      if (current == null) {
        Text(
          text = stringResource(R.string.BarkupQr__instructions),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (scanning && canPair) {
          Surface(shape = RoundedCornerShape(16.dp)) {
            BarkupScanner { value ->
              scanning = false
              offerText = value.takeIf { it.length <= 4096 }.orEmpty()
              if (offerText.isEmpty()) sheet.error = R.string.BarkupSettings__invalid_offer
            }
          }
        }

        FilledTonalButton(
          enabled = canPair && !busy,
          modifier = Modifier.fillMaxWidth(),
          onClick = {
            sheet.error = null
            offerText = ""
            if (scanning) scanning = false else permission.launch(Manifest.permission.CAMERA)
          }
        ) {
          Text(stringResource(if (scanning) R.string.BarkupQr__stop else R.string.BarkupQr__scan))
        }

        OutlinedTextField(
          value = offerText,
          onValueChange = { if (it.length <= 4096) offerText = it },
          label = { Text(stringResource(R.string.BarkupSettings__pairing_offer)) },
          modifier = Modifier.fillMaxWidth(),
          enabled = canPair && !busy && !scanning,
          isError = offerText.isNotBlank() && offer == null,
          supportingText = if (offerText.isNotBlank() && offer == null) {
            { Text(stringResource(R.string.BarkupSettings__invalid_offer)) }
          } else {
            null
          },
          singleLine = true,
          visualTransformation = PasswordVisualTransformation(),
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
        )

        if (offer != null) {
          OutlinedCard(
            modifier = Modifier.fillMaxWidth(),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
          ) {
            Column(
              modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
              verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
              Text(
                text = stringResource(R.string.BarkupSettings__connect_to, offer.api.host),
                style = MaterialTheme.typography.titleSmall
              )
              offer.privateRoutes?.tunnel?.let {
                Text(
                  text = stringResource(R.string.BarkupQr__tunnel, it.host),
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant
                )
              }
            }
          }
        }

        sheet.error?.let {
          Text(
            text = stringResource(it),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error
          )
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
          verticalAlignment = Alignment.CenterVertically
        ) {
          TextButton(enabled = !busy, onClick = dismiss) {
            Text(stringResource(android.R.string.cancel))
          }
          Button(
            enabled = offer != null && !busy && canPair,
            onClick = {
              val code = offer ?: return@Button
              val account = CollieRemoteArchiveJob.account() ?: return@Button
              val attempt = SignalStore.collieBarkup.beginPairing(account)
              scope.launch {
                busy = true
                offerText = ""
                sheet.error = null
                try {
                  BarkupPairing.connect(context, code, attempt)
                  sheet.summary = currentSummary()
                  onEnrollmentChanged()
                } catch (failure: IOException) {
                  sheet.error = if (failure is BarkupHttpException && failure.status == 403) {
                    R.string.BarkupSettings__offer_unavailable
                  } else {
                    R.string.BarkupSettings__pairing_failed
                  }
                } finally {
                  busy = false
                }
              }
            }
          ) {
            Text(stringResource(if (busy) R.string.BarkupSettings__connecting else R.string.BarkupSettings__pair_and_enable))
          }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        AllowRequests()
      } else {
        BarkupProgressPanel(
          current = current,
          busy = busy,
          onBackupNow = {
            dismiss()
            selectionError = null
            selectionEnrollmentId = current.enrollmentId
          }
        )

        if (current.lastSuccess == 0L) {
          OutlinedCard(
            modifier = Modifier.fillMaxWidth(),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
          ) {
            Column(
              modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
              verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
              Text(
                text = stringResource(R.string.MessageBackupsKeyEducationScreen__store_your_recovery),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
              )
            }
          }
        }
        TextButton(onClick = { dismiss(); viewRecoveryKey() }) {
          Text(stringResource(R.string.UnifiedOnDeviceBackupsSettingsScreen__view_recovery_key))
        }

        BarkupScheduleSettings(current.enrollmentId)

        AllowRequests()

        sheet.error?.let {
          Text(
            text = stringResource(it),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error
          )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          TextButton(
            enabled = !busy,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            onClick = { sheet.confirmingDisconnect = true }
          ) {
            Text(stringResource(R.string.BarkupSettings__disconnect))
          }
          TextButton(enabled = !busy, onClick = dismiss) {
            Text(stringResource(android.R.string.ok))
          }
        }
      }
    }
  }

  if (sheet.confirmingDisconnect) {
    AlertDialog(
      onDismissRequest = { if (!busy) sheet.confirmingDisconnect = false },
      title = { Text(stringResource(R.string.BarkupSettings__disconnect_title)) },
      text = { Text(stringResource(R.string.BarkupSettings__disconnect_info)) },
      confirmButton = {
        TextButton(
          enabled = !busy,
          colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
          onClick = {
            scope.launch {
              busy = true
              try {
                if (withContext(Dispatchers.IO) { CollieRemoteArchiveJob.disconnect() }) {
                  sheet.summary = null
                  onEnrollmentChanged()
                  dismiss()
                } else {
                  sheet.confirmingDisconnect = false
                  sheet.error = R.string.BarkupSettings__disconnect_failed
                }
              } finally {
                busy = false
              }
            }
          }
        ) {
          Text(stringResource(R.string.BarkupSettings__disconnect))
        }
      },
      dismissButton = {
        TextButton(enabled = !busy, onClick = { sheet.confirmingDisconnect = false }) {
          Text(stringResource(android.R.string.cancel))
        }
      }
    )
  }
}

@Composable
private fun AllowRequests() {
  var allowed by remember { mutableStateOf(SignalStore.collieBarkup.offersAllowed) }
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .heightIn(min = 48.dp)
      .toggleable(value = allowed, role = Role.Switch) {
        allowed = it
        BackupOffers.setAllowed(it)
      },
    horizontalArrangement = Arrangement.spacedBy(12.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Column(modifier = Modifier.weight(1f)) {
      Text(text = stringResource(R.string.BarkupOffer__allow), style = MaterialTheme.typography.bodyMedium)
      Text(
        text = stringResource(R.string.BarkupOffer__allow_info),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )
    }
    Switch(checked = allowed, onCheckedChange = null)
  }
}

private fun currentSummary(): CollieBarkupValues.Summary? {
  return CollieRemoteArchiveJob.account()?.let { SignalStore.collieBarkup.summary(it) }
}

// Scope CameraX to the scanner itself so closing the sheet always releases the camera.
@Composable
internal fun BarkupScanner(onCode: (String) -> Unit) {
  val parent = LocalLifecycleOwner.current
  val context = LocalContext.current
  val scanner = remember(context, parent) { QrScannerView(context) }
  AndroidView(factory = { scanner }, modifier = Modifier.fillMaxWidth().height(260.dp))
  DisposableEffect(scanner) {
    val owner = object : LifecycleOwner {
      override val lifecycle = LifecycleRegistry(this)
    }
    val observer = LifecycleEventObserver { _, event -> owner.lifecycle.handleLifecycleEvent(event) }
    parent.lifecycle.addObserver(observer)
    val subscription = scanner.qrData.take(1).observeOn(AndroidSchedulers.mainThread()).subscribe { onCode(it) }
    scanner.start(owner)
    onDispose {
      subscription.dispose()
      parent.lifecycle.removeObserver(observer)
      owner.lifecycle.currentState = Lifecycle.State.DESTROYED
    }
  }
}
