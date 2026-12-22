package im.molly.unifiedpush.components.settings.app.notifications

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.signal.camera.CameraCaptureMode
import org.signal.camera.CameraScreen
import org.signal.camera.CameraScreenEvents
import org.signal.camera.CameraScreenState
import org.signal.core.ui.compose.Buttons
import org.signal.core.ui.compose.Dialogs
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R
import org.signal.core.ui.R as CoreUiR
import org.signal.appsettings.R as AppSettingsR
import org.thoughtcrime.securesms.qr.QrCrosshair
import org.signal.mediasend.R as MediaSendR

/**
 * A screen that allows you to scan a QR code to start a chat.
 */
@Composable
fun MollySocketQrScanScreen(
  qrScanResult: QrScanResult?,
  cameraState: CameraScreenState,
  cameraEmitter: (CameraScreenEvents) -> Unit,
  onQrResultHandled: () -> Unit,
  onOpenCameraClicked: () -> Unit,
  onOpenGalleryClicked: () -> Unit,
  onDataFound: (String) -> Unit,
  onManualEntryStarted: () -> Unit,
  onManualEntryDismissed: () -> Unit,
  onManualDataSubmitted: (String) -> Unit,
  manualLookupError: QrScanResult?,
  manualLookupInProgress: Boolean,
  hasCameraPermission: Boolean,
  modifier: Modifier = Modifier,
  remoteControlKey: Boolean = false,
  onManualInputChanged: () -> Unit = {}
) {
  var showManualEntry by rememberSaveable { mutableStateOf(false) }
  var manualLink by rememberSaveable { mutableStateOf("") }
  val clipboardManager = LocalClipboardManager.current

  when (qrScanResult) {
    QrScanResult.InvalidData -> {
      QrScanResultDialog(message = stringResource(AppSettingsR.string.UsernameLinkSettings_qr_result_invalid), onDismiss = onQrResultHandled)
    }

    QrScanResult.InvalidPairingDestination -> {
      QrScanResultDialog(message = stringResource(R.string.PairingV1__invalid_submit_url), onDismiss = onQrResultHandled)
    }

    QrScanResult.ExpiredPairingOffer -> {
      QrScanResultDialog(message = stringResource(R.string.PairingV1__offer_expired), onDismiss = onQrResultHandled)
    }

    QrScanResult.NetworkError -> {
      QrScanResultDialog(message = stringResource(R.string.MollySocketLink_experienced_a_network_error_please_try_again), onDismiss = onQrResultHandled)
    }

    QrScanResult.QrNotFound -> {
      QrScanResultDialog(
        title = stringResource(AppSettingsR.string.UsernameLinkSettings_qr_code_not_found),
        message = stringResource(
          if (remoteControlKey) AppSettingsR.string.RemoteRecoverySettings__scan_instructions else R.string.MollySocketLink_try_scanning_another_image_containing_a_mollysocket_qr_code
        ),
        onDismiss = onQrResultHandled
      )
    }

    is QrScanResult.NotFound -> {
      QrScanResultDialog(message = stringResource(R.string.MollySocketLink_mollysocket_server_not_found_at_s, qrScanResult.data), onDismiss = onQrResultHandled)
    }

    is QrScanResult.Success -> {
      onDataFound(qrScanResult.data)
    }

    null -> {}
  }

  Column(
    modifier = modifier
      .fillMaxWidth()
      .fillMaxHeight()
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .weight(1f, true)
        .background(Color.Black)
    ) {
      if (hasCameraPermission) {
        CameraScreen(
          state = cameraState,
          emitter = cameraEmitter,
          enableQrScanning = !showManualEntry,
          captureMode = CameraCaptureMode.ImageOnly,
          roundCorners = false,
          fillViewport = true,
          modifier = Modifier.fillMaxSize()
        ) {
          QrCrosshair(modifier = Modifier.fillMaxSize())

          Text(
            text = stringResource(if (remoteControlKey) AppSettingsR.string.RemoteRecoverySettings__scan_instructions else R.string.PairingV1__scan_instructions),
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White,
            textAlign = TextAlign.Center,
            modifier = Modifier
              .align(Alignment.TopCenter)
              .padding(top = 24.dp)
              .background(color = Color.Black.copy(alpha = 0.5f), shape = CircleShape)
              .padding(horizontal = 16.dp, vertical = 8.dp)
          )
        }
      } else {
        Column(
          verticalArrangement = Arrangement.Center,
          horizontalAlignment = Alignment.CenterHorizontally,
          modifier = Modifier
            .align(Alignment.Center)
            .padding(48.dp)
        ) {
          Text(
            text = stringResource(MediaSendR.string.CameraXFragment_to_scan_qr_code_allow_camera),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge,
            color = Color.White
          )
          Buttons.MediumTonal(
            colors = ButtonDefaults.filledTonalButtonColors(),
            onClick = onOpenCameraClicked
          ) {
            Text(stringResource(MediaSendR.string.CameraXFragment_allow_access))
          }
        }
      }
      Row(
        modifier = Modifier
          .align(Alignment.BottomCenter)
          .padding(bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        // The remote lock and erase screen has its own field for the key.
        if (!remoteControlKey) {
          TextButton(onClick = {
            manualLink = ""
            onManualEntryStarted()
            showManualEntry = true
          }) {
            Text(stringResource(R.string.MollySocketQrScan__enter_link), color = Color.White)
          }
        }
        FloatingActionButton(
          shape = CircleShape,
          containerColor = SignalTheme.colors.colorSurface1,
          onClick = onOpenGalleryClicked
        ) {
          Image(
            painter = painterResource(id = CoreUiR.drawable.symbol_album_24),
            contentDescription = null,
            colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onSurface)
          )
        }
      }
    }
  }

  if (showManualEntry) {
    LaunchedEffect(Unit) { onManualEntryStarted() }
    val dismissManualEntry = {
      showManualEntry = false
      onManualEntryDismissed()
    }
    AlertDialog(
      modifier = Modifier.imePadding(),
      onDismissRequest = dismissManualEntry,
      title = { Text(stringResource(R.string.MollySocketQrScan__manual_link_title)) },
      text = {
        Column(
          verticalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier.verticalScroll(rememberScrollState()),
        ) {
          OutlinedTextField(
            value = manualLink,
            onValueChange = {
              manualLink = it
              onManualInputChanged()
            },
            label = { Text(stringResource(R.string.MollySocketQrScan__manual_link_hint)) },
            minLines = 2,
            maxLines = 3,
            isError = manualLookupError != null,
            enabled = !manualLookupInProgress,
            keyboardOptions = KeyboardOptions(
              keyboardType = KeyboardType.Text,
              autoCorrectEnabled = false,
            ),
            modifier = Modifier.fillMaxWidth()
          )
          TextButton(
            enabled = !manualLookupInProgress,
            onClick = {
              clipboardManager.getText()?.text?.let { pasted ->
                manualLink = pasted
                onManualInputChanged()
              }
            },
            modifier = Modifier.align(Alignment.End)
          ) {
            Text(stringResource(R.string.MollySocketQrScan__paste))
          }
          manualLookupError?.let { error ->
            val message = when (error) {
              QrScanResult.InvalidData -> stringResource(R.string.MollySocketQrScan__invalid_manual_link)
              QrScanResult.InvalidPairingDestination -> stringResource(R.string.PairingV1__invalid_submit_url)
              QrScanResult.ExpiredPairingOffer -> stringResource(R.string.MollySocketQrScan__expired_manual_offer)
              QrScanResult.NetworkError -> stringResource(R.string.MollySocketLink_experienced_a_network_error_please_try_again)
              QrScanResult.QrNotFound -> stringResource(R.string.MollySocketLink_try_scanning_another_image_containing_a_mollysocket_qr_code)
              is QrScanResult.NotFound -> stringResource(R.string.MollySocketLink_mollysocket_server_not_found_at_s, error.data)
              is QrScanResult.Success -> null
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
          }
        }
      },
      confirmButton = {
        TextButton(
          enabled = manualLink.isNotBlank() && !manualLookupInProgress,
          onClick = { onManualDataSubmitted(manualLink.trim()) }
        ) { Text(stringResource(R.string.MollySocketQrScan__submit_link)) }
      },
      dismissButton = {
        TextButton(onClick = dismissManualEntry) {
          Text(stringResource(android.R.string.cancel))
        }
      }
    )
  }
}

@Composable
private fun QrScanResultDialog(title: String? = null, message: String, onDismiss: () -> Unit) {
  Dialogs.SimpleMessageDialog(
    title = title,
    message = message,
    dismiss = stringResource(id = android.R.string.ok),
    onDismiss = onDismiss
  )
}
