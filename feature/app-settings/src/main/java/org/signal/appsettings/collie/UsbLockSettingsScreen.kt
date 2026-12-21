/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.signal.appsettings.AppSettingsLazyColumn
import org.signal.appsettings.R
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.horizontalGutters

enum class UsbLockMode(val mask: Int, @StringRes val title: Int, @StringRes val description: Int? = null) {
  POWER(1 shl 0, R.string.UsbLockSettings__power, R.string.UsbLockSettings__power_description),
  MTP(1 shl 1, R.string.UsbLockSettings__mtp),
  PTP(1 shl 2, R.string.UsbLockSettings__ptp),
  ADB(1 shl 3, R.string.UsbLockSettings__adb, R.string.UsbLockSettings__adb_description),
  TETHERING(1 shl 4, R.string.UsbLockSettings__tethering),
  ACCESSORY(1 shl 5, R.string.UsbLockSettings__accessory),
  HOST_NON_AUDIO(1 shl 6, R.string.UsbLockSettings__host_non_audio, R.string.UsbLockSettings__host_non_audio_description),
  HOST_AUDIO(1 shl 7, R.string.UsbLockSettings__host_audio, R.string.UsbLockSettings__host_audio_description)
}

object UsbLockSettingsTestTags {
  const val SCROLLER = "collie-usb-lock-scroller"

  fun option(mode: UsbLockMode): String = "collie-usb-lock-${mode.name.lowercase()}"
}

@Composable
fun UsbLockSettingsScreen(
  selectedModes: Int,
  passphraseConfigured: Boolean,
  onModeChanged: (UsbLockMode, Boolean) -> Unit,
  onBack: () -> Unit
) {
  Scaffolds.Settings(
    title = stringResource(R.string.UsbLockSettings__title),
    navigationContentDescription = stringResource(R.string.AppSettingsScreen__go_back),
    navigationIcon = SignalIcons.ArrowStart.imageVector,
    onNavigationClick = onBack,
    expandableTitle = true
  ) { padding ->
    AppSettingsLazyColumn(scaffoldPadding = padding, modifier = Modifier.testTag(UsbLockSettingsTestTags.SCROLLER)) {
      item { UsbLockDescription(stringResource(R.string.UsbLockSettings__description)) }
      if (!passphraseConfigured) {
        item { UsbLockDescription(stringResource(R.string.UsbLockSettings__requires_passphrase)) }
      }
      UsbLockMode.entries.forEach { mode ->
        item(key = mode.name) {
          val selected = selectedModes and mode.mask != 0
          val enabled = passphraseConfigured || selected
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .testTag(UsbLockSettingsTestTags.option(mode))
              .toggleable(value = selected, enabled = enabled, role = Role.Checkbox, onValueChange = { onModeChanged(mode, it) })
              .horizontalGutters()
              .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text(stringResource(mode.title), style = MaterialTheme.typography.bodyLarge)
              mode.description?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            Checkbox(checked = selected, enabled = enabled, onCheckedChange = null)
          }
        }
      }
    }
  }
}

@Composable
private fun UsbLockDescription(text: String) {
  Text(
    text = text,
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.horizontalGutters().padding(vertical = 8.dp)
  )
}
