/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.signal.appsettings.AppSettingsLazyColumn
import org.signal.appsettings.R
import org.signal.core.ui.compose.CollieCheckboxRow
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.horizontalGutters
import org.signal.core.ui.R as CoreUiR

enum class UsbLockMode(val mask: Int, @StringRes val title: Int, @StringRes val description: Int? = null) {
  POWER(1 shl 0, R.string.UsbLockSettings__power, R.string.UsbLockSettings__power_description),
  MTP(1 shl 1, R.string.UsbLockSettings__mtp),
  PTP(1 shl 2, R.string.UsbLockSettings__ptp),
  ADB(1 shl 3, R.string.UsbLockSettings__adb, R.string.UsbLockSettings__adb_description),
  TETHERING(1 shl 4, R.string.UsbLockSettings__tethering),
  ACCESSORY(1 shl 5, R.string.UsbLockSettings__accessory)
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
          CollieCheckboxRow(
            checked = selected,
            enabled = enabled,
            trailingCheckbox = true,
            horizontalSpacing = 16.dp,
            contentPadding = PaddingValues(horizontal = dimensionResource(CoreUiR.dimen.gutter), vertical = 12.dp),
            modifier = Modifier.testTag(UsbLockSettingsTestTags.option(mode)),
            onCheckedChange = { onModeChanged(mode, it) }
          ) {
            Text(stringResource(mode.title), style = MaterialTheme.typography.bodyLarge)
            mode.description?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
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
