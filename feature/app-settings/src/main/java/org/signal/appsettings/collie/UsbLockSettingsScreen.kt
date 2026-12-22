/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.PreviewWrapper
import androidx.compose.ui.unit.dp
import org.signal.appsettings.AppSettingsLazyColumn
import org.signal.appsettings.R
import org.signal.core.ui.compose.CollieCheckboxRow
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.SignalPreviewWrapper
import org.signal.core.ui.compose.horizontalGutters
import kotlin.math.roundToInt
import org.signal.core.ui.R as CoreUiR

/**
 * USB connection events that can trigger Collie's passphrase lock.
 *
 * Enum declaration order and bit assignments are part of the persisted bitmask (`collie.passphrase.usb_modes`)
 * and `DeviceSettings` serialization order; append new entries at the end without changing existing bits.
 */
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

internal val ALL_USB_LOCK_MODES_MASK: Int = UsbLockMode.entries.fold(0) { acc, mode -> acc or mode.mask }

private val USB_LOCK_DISPLAY_ORDER: List<UsbLockMode> = listOf(
  UsbLockMode.ADB,
  UsbLockMode.MTP,
  UsbLockMode.PTP,
  UsbLockMode.TETHERING,
  UsbLockMode.ACCESSORY,
  UsbLockMode.HOST_NON_AUDIO,
  UsbLockMode.POWER,
  UsbLockMode.HOST_AUDIO
)

enum class UsbLockPreset(
  val mask: Int,
  @StringRes val tickLabel: Int,
  @StringRes val title: Int,
  @StringRes val description: Int
) {
  OFF(
    mask = 0,
    tickLabel = R.string.UsbLockSettings__preset_off_tick,
    title = R.string.UsbLockSettings__preset_off,
    description = R.string.UsbLockSettings__preset_off_description
  ),
  DEBUG_ONLY(
    mask = UsbLockMode.ADB.mask,
    tickLabel = R.string.UsbLockSettings__preset_debug_tick,
    title = R.string.UsbLockSettings__preset_debug_only,
    description = R.string.UsbLockSettings__preset_debug_only_description
  ),
  COMPUTER_CONNECTIONS(
    mask = UsbLockMode.ADB.mask or
      UsbLockMode.MTP.mask or
      UsbLockMode.PTP.mask or
      UsbLockMode.TETHERING.mask,
    tickLabel = R.string.UsbLockSettings__preset_computer_tick,
    title = R.string.UsbLockSettings__preset_computer,
    description = R.string.UsbLockSettings__preset_computer_description
  ),
  DATA_CONNECTIONS(
    mask = UsbLockMode.ADB.mask or
      UsbLockMode.MTP.mask or
      UsbLockMode.PTP.mask or
      UsbLockMode.TETHERING.mask or
      UsbLockMode.ACCESSORY.mask or
      UsbLockMode.HOST_NON_AUDIO.mask,
    tickLabel = R.string.UsbLockSettings__preset_data_tick,
    title = R.string.UsbLockSettings__preset_data,
    description = R.string.UsbLockSettings__preset_data_description
  ),
  ALL(
    mask = ALL_USB_LOCK_MODES_MASK,
    tickLabel = R.string.UsbLockSettings__preset_all_tick,
    title = R.string.UsbLockSettings__preset_all,
    description = R.string.UsbLockSettings__preset_all_description
  );

  companion object {
    fun forMask(mask: Int): UsbLockPreset? = entries.firstOrNull { it.mask == mask }
  }
}

object UsbLockSettingsTestTags {
  const val SCROLLER = "collie-usb-lock-scroller"
  const val PASSPHRASE_CARD = "collie-usb-lock-passphrase-card"
  const val PASSPHRASE_CTA = "collie-usb-lock-passphrase-cta"
  const val PRESETS_CARD = "collie-usb-lock-presets-card"
  const val PRESET_SLIDER = "collie-usb-lock-preset-slider"
  const val PRESET_TITLE = "collie-usb-lock-preset-title"
  const val PRESET_DESCRIPTION = "collie-usb-lock-preset-description"
  const val PRESETS_ROW = "collie-usb-lock-presets"
  const val CUSTOM_BUTTON = "collie-usb-lock-custom"
  const val EVENTS_COUNT = "collie-usb-lock-events-count"

  fun preset(preset: UsbLockPreset): String = "collie-usb-lock-preset-${preset.name.lowercase()}"

  fun option(mode: UsbLockMode): String = "collie-usb-lock-${mode.name.lowercase()}"
}

@Composable
fun UsbLockSettingsScreen(
  selectedModes: Int,
  passphraseConfigured: Boolean,
  onModeChanged: (UsbLockMode, Boolean) -> Unit,
  onPresetSelected: (Int) -> Unit = {},
  savedCustomModes: Int? = null,
  onSetupPassphraseClick: () -> Unit = {},
  onBack: () -> Unit
) {
  val knownSelectedModes = selectedModes and ALL_USB_LOCK_MODES_MASK
  val matchedPreset = UsbLockPreset.forMask(selectedModes)
  val requiresPassphraseText = stringResource(R.string.UsbLockSettings__requires_passphrase)

  var rememberedCustomModes by rememberSaveable {
    mutableStateOf(selectedModes.takeIf { matchedPreset == null })
  }
  var customEditing by rememberSaveable { mutableStateOf(matchedPreset == null) }
  var dragStopIndex by remember { mutableStateOf<Int?>(null) }

  LaunchedEffect(selectedModes) {
    if (matchedPreset == null) {
      rememberedCustomModes = selectedModes
      customEditing = true
    } else if (dragStopIndex == null && !customEditing) {
      customEditing = false
    }
  }

  val effectiveSavedCustom = (savedCustomModes ?: rememberedCustomModes)
    ?.takeIf { UsbLockPreset.forMask(it) == null }

  val isCustomActive = dragStopIndex == null && (customEditing || matchedPreset == null)
  val activePreset = when {
    dragStopIndex != null -> UsbLockPreset.entries[dragStopIndex!!]
    isCustomActive -> null
    else -> matchedPreset
  }

  val selectedCount = UsbLockMode.entries.count { knownSelectedModes and it.mask != 0 }

  fun commitPreset(preset: UsbLockPreset) {
    dragStopIndex = null
    customEditing = false
    if (preset.mask != selectedModes) {
      onPresetSelected(preset.mask)
    }
  }

  Scaffolds.Settings(
    title = stringResource(R.string.UsbLockSettings__title),
    navigationContentDescription = stringResource(R.string.AppSettingsScreen__go_back),
    navigationIcon = SignalIcons.ArrowStart.imageVector,
    onNavigationClick = onBack,
    expandableTitle = true
  ) { padding ->
    AppSettingsLazyColumn(scaffoldPadding = padding, modifier = Modifier.testTag(UsbLockSettingsTestTags.SCROLLER)) {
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
        UsbLockPresetCard(
          activePreset = activePreset,
          isCustomActive = isCustomActive,
          selectedModes = selectedModes,
          passphraseConfigured = passphraseConfigured,
          requiresPassphraseText = requiresPassphraseText,
          onDragPreview = { stopIndex ->
            dragStopIndex = stopIndex
          },
          onDragFinished = { cancelled ->
            val stopIndex = dragStopIndex ?: return@UsbLockPresetCard
            if (cancelled) {
              dragStopIndex = null
            } else {
              commitPreset(UsbLockPreset.entries[stopIndex])
            }
          },
          onTickSelected = { preset ->
            commitPreset(preset)
          },
          onCustomClick = {
            if (!isCustomActive && passphraseConfigured) {
              dragStopIndex = null
              customEditing = true
              val recalled = effectiveSavedCustom
              if (recalled != null && recalled != selectedModes) {
                onPresetSelected(recalled)
              }
            }
          },
          modifier = Modifier
            .horizontalGutters()
            .padding(top = 8.dp, bottom = 12.dp)
        )
      }
      item(key = "events_heading") {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .horizontalGutters()
            .padding(top = 8.dp, bottom = 4.dp),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          Text(
            text = stringResource(R.string.UsbLockSettings__events_heading),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f).padding(end = 8.dp)
          )
          Text(
            text = stringResource(R.string.UsbLockSettings__events_count, selectedCount, UsbLockMode.entries.size),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag(UsbLockSettingsTestTags.EVENTS_COUNT)
          )
        }
      }
      USB_LOCK_DISPLAY_ORDER.forEach { mode ->
        item(key = mode.name) {
          val selected = knownSelectedModes and mode.mask != 0
          val enabled = passphraseConfigured || selected
          UsbLockModeRow(
            mode = mode,
            checked = selected,
            enabled = enabled,
            requiresPassphraseText = requiresPassphraseText,
            onCheckedChange = { checked ->
              val updated = if (checked) selectedModes or mode.mask else selectedModes and mode.mask.inv()
              val updatedPreset = UsbLockPreset.forMask(updated)
              dragStopIndex = null
              customEditing = updatedPreset == null
              if (updatedPreset == null) {
                rememberedCustomModes = updated
              } else if (UsbLockPreset.forMask(selectedModes) == null) {
                rememberedCustomModes = selectedModes
              }
              onModeChanged(mode, checked)
            }
          )
        }
      }
      item(key = "footer_note") {
        Text(
          text = stringResource(R.string.UsbLockSettings__footer_note),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier
            .horizontalGutters()
            .padding(top = 8.dp, bottom = 24.dp)
        )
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UsbLockPresetCard(
  activePreset: UsbLockPreset?,
  isCustomActive: Boolean,
  selectedModes: Int,
  passphraseConfigured: Boolean,
  requiresPassphraseText: String,
  onDragPreview: (Int) -> Unit,
  onDragFinished: (cancelled: Boolean) -> Unit,
  onTickSelected: (UsbLockPreset) -> Unit,
  onCustomClick: () -> Unit,
  modifier: Modifier = Modifier
) {
  val sliderDescription = stringResource(R.string.UsbLockSettings__preset_slider_description)
  val titleText = if (activePreset == null) {
    stringResource(R.string.UsbLockSettings__preset_custom)
  } else {
    stringResource(activePreset.title)
  }
  val descriptionText = if (activePreset == null) {
    stringResource(R.string.UsbLockSettings__preset_custom_description)
  } else {
    stringResource(activePreset.description)
  }

  val interactionSource = remember { SliderInteractionSource() }
  val sliderColors = if (isCustomActive) {
    val neutralTrack = MaterialTheme.colorScheme.surfaceContainerHighest
    val neutralTick = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    SliderDefaults.colors(
      thumbColor = MaterialTheme.colorScheme.primary,
      activeTrackColor = neutralTrack,
      inactiveTrackColor = neutralTrack,
      activeTickColor = neutralTick,
      inactiveTickColor = neutralTick,
      disabledActiveTrackColor = neutralTrack.copy(alpha = 0.5f),
      disabledInactiveTrackColor = neutralTrack.copy(alpha = 0.5f),
      disabledActiveTickColor = neutralTick.copy(alpha = 0.4f),
      disabledInactiveTickColor = neutralTick.copy(alpha = 0.4f)
    )
  } else {
    SliderDefaults.colors(
      thumbColor = MaterialTheme.colorScheme.primary,
      activeTrackColor = MaterialTheme.colorScheme.primary,
      inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
      activeTickColor = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.7f),
      inactiveTickColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    )
  }

  OutlinedCard(
    shape = RoundedCornerShape(20.dp),
    colors = CardDefaults.outlinedCardColors(
      containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
      contentColor = MaterialTheme.colorScheme.onSurface
    ),
    border = BorderStroke(width = 1.dp, color = MaterialTheme.colorScheme.outlineVariant),
    modifier = modifier
      .fillMaxWidth()
      .testTag(UsbLockSettingsTestTags.PRESETS_CARD)
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = stringResource(R.string.UsbLockSettings__protection_preset),
          style = MaterialTheme.typography.labelLarge,
          color = MaterialTheme.colorScheme.primary,
          modifier = Modifier.weight(1f).padding(end = 8.dp)
        )
        val customButtonModifier = Modifier
          .heightIn(min = 48.dp)
          .testTag(UsbLockSettingsTestTags.CUSTOM_BUTTON)
          .semantics {
            selected = isCustomActive
            if (!passphraseConfigured) {
              stateDescription = requiresPassphraseText
            }
          }
        if (isCustomActive) {
          FilledTonalButton(
            onClick = onCustomClick,
            enabled = passphraseConfigured,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            colors = ButtonDefaults.filledTonalButtonColors(
              containerColor = MaterialTheme.colorScheme.primaryContainer,
              contentColor = MaterialTheme.colorScheme.onPrimaryContainer
            ),
            modifier = customButtonModifier
          ) {
            Icon(
              painter = painterResource(R.drawable.collie_symbol_tune_20),
              contentDescription = null,
              modifier = Modifier.size(16.dp)
            )
            Text(
              text = stringResource(R.string.UsbLockSettings__preset_custom_button),
              style = MaterialTheme.typography.labelLarge,
              modifier = Modifier.padding(start = 6.dp)
            )
          }
        } else {
          OutlinedButton(
            onClick = onCustomClick,
            enabled = passphraseConfigured,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            border = BorderStroke(
              width = 1.dp,
              color = if (passphraseConfigured) {
                MaterialTheme.colorScheme.outline
              } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
              }
            ),
            modifier = customButtonModifier
          ) {
            Icon(
              painter = painterResource(R.drawable.collie_symbol_tune_20),
              contentDescription = null,
              modifier = Modifier.size(16.dp)
            )
            Text(
              text = stringResource(R.string.UsbLockSettings__preset_custom_button),
              style = MaterialTheme.typography.labelLarge,
              modifier = Modifier.padding(start = 6.dp)
            )
          }
        }
      }

      Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
          .fillMaxWidth()
          .padding(top = 8.dp, bottom = 4.dp)
          .semantics { liveRegion = LiveRegionMode.Polite }
      ) {
        Text(
          text = titleText,
          style = MaterialTheme.typography.titleLarge,
          color = MaterialTheme.colorScheme.onSurface,
          modifier = Modifier.testTag(UsbLockSettingsTestTags.PRESET_TITLE)
        )
        Text(
          text = descriptionText,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.testTag(UsbLockSettingsTestTags.PRESET_DESCRIPTION)
        )
      }

      Slider(
        value = (activePreset?.ordinal ?: 0).toFloat(),
        onValueChange = { rawValue ->
          val index = rawValue.roundToInt().coerceIn(0, UsbLockPreset.entries.lastIndex)
          onDragPreview(index)
        },
        onValueChangeFinished = {
          onDragFinished(interactionSource.consumeDragCancelled())
        },
        valueRange = 0f..UsbLockPreset.entries.lastIndex.toFloat(),
        steps = UsbLockPreset.entries.size - 2,
        enabled = passphraseConfigured,
        interactionSource = interactionSource,
        colors = sliderColors,
        thumb = {
          if (isCustomActive) {
            Box(modifier = Modifier.size(width = 4.dp, height = 32.dp))
          } else {
            SliderDefaults.Thumb(
              interactionSource = interactionSource,
              colors = sliderColors,
              enabled = passphraseConfigured
            )
          }
        },
        track = { sliderState ->
          SliderDefaults.Track(
            sliderState = sliderState,
            colors = sliderColors,
            enabled = passphraseConfigured,
            modifier = Modifier.height(12.dp)
          )
        },
        modifier = Modifier
          .fillMaxWidth()
          .testTag(UsbLockSettingsTestTags.PRESET_SLIDER)
          .semantics {
            contentDescription = sliderDescription
            stateDescription = if (passphraseConfigured) titleText else requiresPassphraseText
          }
      )

      Row(
        modifier = Modifier
          .fillMaxWidth()
          .testTag(UsbLockSettingsTestTags.PRESETS_ROW),
        horizontalArrangement = Arrangement.spacedBy(2.dp)
      ) {
        UsbLockPreset.entries.forEach { preset ->
          val isPresetSelected = !isCustomActive && activePreset == preset
          val tickEnabled = passphraseConfigured || (preset == UsbLockPreset.OFF && selectedModes != 0)
          val fullPresetName = stringResource(preset.title)
          Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
              .weight(1f)
              .heightIn(min = 48.dp)
              .clip(RoundedCornerShape(8.dp))
              .testTag(UsbLockSettingsTestTags.preset(preset))
              .semantics(mergeDescendants = true) {
                contentDescription = fullPresetName
                selected = isPresetSelected
                if (!tickEnabled) {
                  stateDescription = requiresPassphraseText
                }
              }
              .clickable(
                enabled = tickEnabled,
                role = Role.Button,
                onClick = { onTickSelected(preset) }
              )
              .padding(horizontal = 2.dp, vertical = 6.dp)
          ) {
            Text(
              text = stringResource(preset.tickLabel),
              style = MaterialTheme.typography.labelSmall,
              fontWeight = if (isPresetSelected) FontWeight.Bold else FontWeight.Normal,
              color = when {
                isPresetSelected -> MaterialTheme.colorScheme.primary
                tickEnabled -> MaterialTheme.colorScheme.onSurfaceVariant
                else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
              },
              textAlign = TextAlign.Center
            )
          }
        }
      }
    }
  }
}

/**
 * Records a cancelled drag while the interaction is being emitted. The slider calls `onValueChangeFinished` straight
 * after emitting, before a coroutine collecting [interactions] would resume.
 */
private class SliderInteractionSource(
  private val delegate: MutableInteractionSource = MutableInteractionSource()
) : MutableInteractionSource by delegate {
  private var dragCancelled = false

  override suspend fun emit(interaction: Interaction) {
    record(interaction)
    delegate.emit(interaction)
  }

  override fun tryEmit(interaction: Interaction): Boolean {
    record(interaction)
    return delegate.tryEmit(interaction)
  }

  fun consumeDragCancelled(): Boolean = dragCancelled.also { dragCancelled = false }

  private fun record(interaction: Interaction) {
    when (interaction) {
      is DragInteraction.Start -> dragCancelled = false
      is DragInteraction.Cancel -> dragCancelled = true
    }
  }
}

/**
 * Checkbox row using [CollieCheckboxRow] so trailing checkboxes preserve a 48dp minimum height,
 * 16dp horizontal spacing, and 2dp text spacing while exposing passphrase-required semantics.
 */
@Composable
private fun UsbLockModeRow(
  mode: UsbLockMode,
  checked: Boolean,
  enabled: Boolean,
  requiresPassphraseText: String,
  onCheckedChange: (Boolean) -> Unit
) {
  CollieCheckboxRow(
    checked = checked,
    onCheckedChange = onCheckedChange,
    enabled = enabled,
    trailingCheckbox = true,
    horizontalSpacing = 16.dp,
    contentSpacing = 2.dp,
    contentPadding = PaddingValues(horizontal = dimensionResource(CoreUiR.dimen.gutter), vertical = 12.dp),
    modifier = Modifier
      .testTag(UsbLockSettingsTestTags.option(mode))
      .semantics {
        if (!enabled) {
          stateDescription = requiresPassphraseText
        }
      }
  ) {
    Text(stringResource(mode.title), style = MaterialTheme.typography.bodyLarge)
    Text(
      text = stringResource(mode.description),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant
    )
  }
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
private fun UsbLockSettingsComputerPresetPreview() {
  UsbLockSettingsScreen(
    selectedModes = UsbLockPreset.COMPUTER_CONNECTIONS.mask,
    passphraseConfigured = true,
    onModeChanged = { _, _ -> },
    onBack = {}
  )
}

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun UsbLockSettingsCustomPreview() {
  UsbLockSettingsScreen(
    selectedModes = UsbLockPreset.COMPUTER_CONNECTIONS.mask or UsbLockMode.POWER.mask,
    passphraseConfigured = true,
    onModeChanged = { _, _ -> },
    onBack = {}
  )
}
