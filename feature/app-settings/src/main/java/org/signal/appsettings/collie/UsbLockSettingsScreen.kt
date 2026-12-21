/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.tooling.preview.PreviewWrapper
import androidx.compose.ui.unit.dp
import org.signal.appsettings.AppSettingsLazyColumn
import org.signal.appsettings.R
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.SignalPreviewWrapper
import org.signal.core.ui.compose.horizontalGutters

enum class UsbLockMode(val mask: Int, @StringRes val title: Int, @StringRes val description: Int) {
  POWER(1 shl 0, R.string.UsbLockSettings__power, R.string.UsbLockSettings__power_description),
  MTP(1 shl 1, R.string.UsbLockSettings__mtp, R.string.UsbLockSettings__mtp_description),
  PTP(1 shl 2, R.string.UsbLockSettings__ptp, R.string.UsbLockSettings__ptp_description),
  ADB(1 shl 3, R.string.UsbLockSettings__adb, R.string.UsbLockSettings__adb_description),
  TETHERING(1 shl 4, R.string.UsbLockSettings__tethering, R.string.UsbLockSettings__tethering_description),
  ACCESSORY(1 shl 5, R.string.UsbLockSettings__accessory, R.string.UsbLockSettings__accessory_description),
  HOST_NON_AUDIO(1 shl 6, R.string.UsbLockSettings__host_non_audio, R.string.UsbLockSettings__host_non_audio_description),
  HOST_AUDIO(1 shl 7, R.string.UsbLockSettings__host_audio, R.string.UsbLockSettings__host_audio_description)
}

private val ALL_USB_LOCK_MODES_MASK: Int = UsbLockMode.entries.fold(0) { acc, mode -> acc or mode.mask }

enum class UsbLockPreset(val mask: Int, @StringRes val label: Int) {
  OFF(
    mask = 0,
    label = R.string.UsbLockSettings__preset_off
  ),
  DEBUG_ONLY(
    mask = UsbLockMode.ADB.mask,
    label = R.string.UsbLockSettings__preset_debug_only
  ),
  DATA_AND_DEBUG(
    mask = UsbLockMode.MTP.mask or
      UsbLockMode.PTP.mask or
      UsbLockMode.ADB.mask or
      UsbLockMode.TETHERING.mask,
    label = R.string.UsbLockSettings__preset_data_and_debug
  ),
  STRICT(
    mask = ALL_USB_LOCK_MODES_MASK,
    label = R.string.UsbLockSettings__preset_strict
  )
}

object UsbLockSettingsTestTags {
  const val SCROLLER = "collie-usb-lock-scroller"
  const val PASSPHRASE_CARD = "collie-usb-lock-passphrase-card"
  const val PASSPHRASE_CTA = "collie-usb-lock-passphrase-cta"
  const val PRESETS_ROW = "collie-usb-lock-presets"

  fun preset(preset: UsbLockPreset): String = "collie-usb-lock-preset-${preset.name.lowercase()}"

  fun option(mode: UsbLockMode): String = "collie-usb-lock-${mode.name.lowercase()}"
}

@Composable
fun UsbLockSettingsScreen(
  selectedModes: Int,
  passphraseConfigured: Boolean,
  onModeChanged: (UsbLockMode, Boolean) -> Unit,
  onPresetSelected: (Int) -> Unit = {},
  onSetupPassphraseClick: () -> Unit = {},
  onBack: () -> Unit
) {
  val knownSelectedModes = selectedModes and ALL_USB_LOCK_MODES_MASK
  val requiresPassphraseText = stringResource(R.string.UsbLockSettings__requires_passphrase)

  Scaffolds.Settings(
    title = stringResource(R.string.UsbLockSettings__title),
    navigationContentDescription = stringResource(R.string.AppSettingsScreen__go_back),
    navigationIcon = SignalIcons.ArrowStart.imageVector,
    onNavigationClick = onBack,
    expandableTitle = true
  ) { padding ->
    AppSettingsLazyColumn(scaffoldPadding = padding, modifier = Modifier.testTag(UsbLockSettingsTestTags.SCROLLER)) {
      item(key = "description") { UsbLockDescription(stringResource(R.string.UsbLockSettings__description)) }
      if (!passphraseConfigured) {
        item(key = "passphrase_cta") {
          PassphraseRequiredCard(
            onSetupPassphraseClick = onSetupPassphraseClick,
            modifier = Modifier
              .horizontalGutters()
              .padding(top = 8.dp, bottom = 12.dp)
          )
        }
      }
      item(key = "presets") {
        UsbLockPresetsSection(
          knownSelectedModes = knownSelectedModes,
          passphraseConfigured = passphraseConfigured,
          requiresPassphraseText = requiresPassphraseText,
          onPresetSelected = onPresetSelected,
          modifier = Modifier
            .horizontalGutters()
            .padding(vertical = 8.dp)
        )
      }
      UsbLockMode.entries.forEach { mode ->
        item(key = mode.name) {
          val selected = selectedModes and mode.mask != 0
          val enabled = passphraseConfigured || selected
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(min = 48.dp)
              .testTag(UsbLockSettingsTestTags.option(mode))
              .semantics {
                if (!enabled) {
                  stateDescription = requiresPassphraseText
                }
              }
              .toggleable(value = selected, enabled = enabled, role = Role.Checkbox, onValueChange = { onModeChanged(mode, it) })
              .horizontalGutters()
              .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
              Text(stringResource(mode.title), style = MaterialTheme.typography.bodyLarge)
              Text(
                text = stringResource(mode.description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
              )
            }
            Checkbox(checked = selected, enabled = enabled, onCheckedChange = null)
          }
        }
      }
    }
  }
}

@Composable
private fun PassphraseRequiredCard(
  onSetupPassphraseClick: () -> Unit,
  modifier: Modifier = Modifier
) {
  OutlinedCard(
    shape = RoundedCornerShape(16.dp),
    colors = CardDefaults.outlinedCardColors(
      containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
      contentColor = MaterialTheme.colorScheme.onSurface
    ),
    border = BorderStroke(width = 1.dp, color = MaterialTheme.colorScheme.outlineVariant),
    modifier = modifier
      .fillMaxWidth()
      .testTag(UsbLockSettingsTestTags.PASSPHRASE_CARD)
  ) {
    Column(
      verticalArrangement = Arrangement.spacedBy(12.dp),
      modifier = Modifier.padding(16.dp)
    ) {
      Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top
      ) {
        Icon(
          imageVector = SignalIcons.Lock.imageVector,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier
            .padding(top = 2.dp)
            .size(24.dp)
        )
        Column(
          verticalArrangement = Arrangement.spacedBy(4.dp),
          modifier = Modifier.weight(1f)
        ) {
          Text(
            text = stringResource(R.string.UsbLockSettings__setup_passphrase_title),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
          )
          Text(
            text = stringResource(R.string.UsbLockSettings__requires_passphrase),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }
      FilledTonalButton(
        onClick = onSetupPassphraseClick,
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(min = 48.dp)
          .testTag(UsbLockSettingsTestTags.PASSPHRASE_CTA)
      ) {
        Text(text = stringResource(R.string.UsbLockSettings__setup_passphrase_cta))
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UsbLockPresetsSection(
  knownSelectedModes: Int,
  passphraseConfigured: Boolean,
  requiresPassphraseText: String,
  onPresetSelected: (Int) -> Unit,
  modifier: Modifier = Modifier
) {
  val matchedPreset = UsbLockPreset.entries.firstOrNull { it.mask == knownSelectedModes }
  Column(
    verticalArrangement = Arrangement.spacedBy(8.dp),
    modifier = modifier.fillMaxWidth()
  ) {
    Row(
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically,
      modifier = Modifier.fillMaxWidth()
    ) {
      Text(
        text = stringResource(R.string.UsbLockSettings__presets),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )
      if (matchedPreset == null) {
        Text(
          text = stringResource(R.string.UsbLockSettings__preset_custom),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.primary
        )
      }
    }
    FlowRow(
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
      modifier = Modifier
        .fillMaxWidth()
        .testTag(UsbLockSettingsTestTags.PRESETS_ROW)
    ) {
      UsbLockPreset.entries.forEach { preset ->
        val selected = knownSelectedModes == preset.mask
        val enabled = passphraseConfigured || (preset == UsbLockPreset.OFF && knownSelectedModes != 0)
        FilterChip(
          selected = selected,
          onClick = { onPresetSelected(preset.mask) },
          enabled = enabled,
          label = { Text(text = stringResource(preset.label)) },
          leadingIcon = if (selected) {
            {
              Icon(
                imageVector = SignalIcons.Check.imageVector,
                contentDescription = null,
                modifier = Modifier.size(FilterChipDefaults.IconSize)
              )
            }
          } else {
            null
          },
          colors = FilterChipDefaults.filterChipColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            labelColor = MaterialTheme.colorScheme.onSurface,
            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
            selectedLeadingIconColor = MaterialTheme.colorScheme.onSecondaryContainer
          ),
          border = FilterChipDefaults.filterChipBorder(
            enabled = enabled,
            selected = selected,
            borderColor = MaterialTheme.colorScheme.outlineVariant,
            selectedBorderColor = MaterialTheme.colorScheme.secondary,
            disabledBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            disabledSelectedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
          ),
          modifier = Modifier
            .testTag(UsbLockSettingsTestTags.preset(preset))
            .semantics {
              if (!enabled) {
                stateDescription = requiresPassphraseText
              }
            }
        )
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

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun UsbLockSettingsNoPassphrasePreview() {
  UsbLockSettingsScreen(
    selectedModes = 0,
    passphraseConfigured = false,
    onModeChanged = { _, _ -> },
    onBack = {}
  )
}

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun UsbLockSettingsDataDebugPreview() {
  UsbLockSettingsScreen(
    selectedModes = UsbLockPreset.DATA_AND_DEBUG.mask,
    passphraseConfigured = true,
    onModeChanged = { _, _ -> },
    onBack = {}
  )
}
