/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.signal.registration.screens.linkaccount

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import org.signal.camera.CameraCaptureMode
import org.signal.camera.CameraScreen
import org.signal.camera.CameraScreenEvents
import org.signal.camera.CameraScreenViewModel
import org.signal.camera.rememberWindowRotation
import org.signal.core.ui.compose.Buttons
import org.signal.registration.R

@Composable
internal fun LinkingMirrorButton(url: String?) {
  // Provisioning rotates every 45 seconds and keeps the previous socket alive for another 45.
  // Keep the receipt tied to the URL actually sent, even if a new QR arrives in the meantime.
  var receipt by remember(url != null) { mutableStateOf<String?>(null) }
  var scanning by remember(url != null) { mutableStateOf(false) }
  var pending by remember(url != null) { mutableStateOf<LinkingMirror?>(null) }
  var status by remember(url != null) { mutableStateOf<Int?>(null) }
  val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
    scanning = allowed
    status = if (allowed) null else R.string.LinkAccountScreen__mirror_permission
  }

  Buttons.MediumTonal(
    enabled = url != null && pending == null,
    onClick = {
      receipt = null
      status = null
      permission.launch(Manifest.permission.CAMERA)
    }
  ) {
    Text(stringResource(R.string.LinkAccountScreen__mirror))
  }

  if (url == null) return

  if (scanning) {
    MirrorScanner(
      onCancel = { scanning = false },
      onScan = {
        scanning = false
        pending = LinkingMirror.parse(it)
        status = if (pending == null) R.string.LinkAccountScreen__mirror_failed else R.string.LinkAccountScreen__mirror_sending
      }
    )
  }

  pending?.let { destination ->
    LaunchedEffect(destination) {
      if (destination.send(url)) {
        receipt = LinkingMirror.matchCode(url)
        status = R.string.LinkAccountScreen__mirror_sent
      } else {
        status = R.string.LinkAccountScreen__mirror_failed
      }
      pending = null
    }
  }

  receipt?.let {
    LaunchedEffect(it) {
      delay(40_000)
      receipt = null
      status = null
    }
  }

  status?.let {
    Text(
      text = stringResource(it, receipt.orEmpty()),
      textAlign = TextAlign.Center,
      modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    )
  }
}

@Composable
private fun MirrorScanner(onCancel: () -> Unit, onScan: (String) -> Unit) {
  AlertDialog(
    onDismissRequest = onCancel,
    confirmButton = {
      TextButton(onClick = onCancel) { Text(stringResource(android.R.string.cancel)) }
    },
    text = {
      val camera: CameraScreenViewModel = viewModel { CameraScreenViewModel() }
      val rotation = rememberWindowRotation()
      LaunchedEffect(rotation) {
        camera.onEvent(CameraScreenEvents.SetDeviceRotation(rotation = rotation, isSmallScreen = false))
      }
      DisposableEffect(camera) {
        onDispose { camera.onEvent(CameraScreenEvents.UnbindCamera) }
      }
      LaunchedEffect(camera) { onScan(camera.qrCodeDetected.first()) }
      Column {
        Text(stringResource(R.string.LinkAccountScreen__mirror_scan))
        CameraScreen(
          state = camera.state.value,
          emitter = camera::onEvent,
          enableQrScanning = true,
          captureMode = CameraCaptureMode.ImageOnly,
          fillViewport = true,
          modifier = Modifier.fillMaxWidth().height(240.dp)
        )
      }
    }
  )
}
